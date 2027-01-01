//
// liblog 直读：绕开 logcat 子进程与文本格式化这一层，直接从 logd 拿二进制 log_msg。
//
// 前提是「本进程自己有有效 READ_LOGS 权限位」——root / Shizuku 通道下本进程没有权限，
// 直读必然失败，所以那条路继续用 su / Shizuku 拉起 logcat。
//
// 符号一律用 dlopen + dlsym 取，不用 -llog 静态依赖：
//   1) NDK 头里没有这些 reader API（它们不在 android/log.h 里），只能自己声明；
//   2) 万一某个 ROM 的 liblog 没导出这些符号，静态依赖会让整个 .so 加载失败，
//      而 dlsym 失败的代价只是探测返回 0、上层回退到 logcat 子进程。
//
#include <jni.h>
#include <dlfcn.h>
#include <stdint.h>
#include <string.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>
#include <time.h>

#define LOG_ID_MAIN 0
#define LOG_ID_RADIO 1
#define LOG_ID_EVENTS 2
#define LOG_ID_SYSTEM 3
#define LOG_ID_CRASH 4
#define LOG_ID_KERNEL 5

// 与 AOSP liblog 的 LOGGER_ENTRY_MAX_LEN 对齐再留余量：读缓冲必须能装下最大一条
#define MAX_ENTRY_BYTES 8320
// 一条条目序列化后的上限（头部字段 + tag + msg）
#define MAX_WIRE_BYTES (MAX_ENTRY_BYTES + 256)

typedef void *(*fn_alloc)(int mode, unsigned int tail, pid_t pid);
typedef void *(*fn_open)(void *list, int id);
typedef int (*fn_read)(void *list, void *msg);
typedef void (*fn_free)(void *list);

static fn_alloc p_alloc;
static fn_open p_open;
static fn_read p_read;
static fn_free p_free;
static int g_state; // 0 未试过, 1 可用, -1 不可用

// hdr_size 直方图：只用于诊断「这台机器的 log_msg 头到底多长」。
// 各 ROM 的尾部字段不一样（euid / lid / 两者都有），不看清 hdr 就没法确定 uid 在哪个偏移。
static uint32_t g_hdr_hist[32];

static int ensure_symbols(void) {
    if (g_state != 0) return g_state > 0;
    // RTLD_NOLOAD 优先：liblog 基本已被链接进来，复用现成的，避免再打开一次
    void *h = dlopen("liblog.so", RTLD_NOW | RTLD_NOLOAD);
    if (h == NULL) h = dlopen("liblog.so", RTLD_NOW);
    if (h == NULL) {
        g_state = -1;
        return 0;
    }
    p_alloc = (fn_alloc) dlsym(h, "android_logger_list_alloc");
    p_open = (fn_open) dlsym(h, "android_logger_open");
    p_read = (fn_read) dlsym(h, "android_logger_list_read");
    p_free = (fn_free) dlsym(h, "android_logger_list_free");
    if (p_alloc == NULL || p_open == NULL || p_read == NULL || p_free == NULL) {
        g_state = -1;
        return 0;
    }
    g_state = 1;
    return 1;
}

// 一批的编码格式（小端，逐条）：
//   u8 prio | i32 pid | i32 tid | u32 sec | u32 nsec | i32 uid | u16 tagLen | tag | u16 msgLen | msg
// 为什么要 uid：自授权（只有本进程的 READ_LOGS 权限位）时 `ps` 只看得见自己，
// pidSet 恒空，单应用模式按 pid 就永远筛不出目标行。uid 在 logger_entry 头里：
//   hdr=20 v1（没有尾字段） / hdr=24 v3（offset 20 是 lid） / hdr=28 v4（20=lid, 24=uid）
// 真机（HONOR AAP-AN00 / Android 17）实测头长就是 28，uid 在 offset 24。
static inline void put_u16(uint8_t *p, uint16_t v) { memcpy(p, &v, 2); }
static inline void put_i32(uint8_t *p, int32_t v) { memcpy(p, &v, 4); }
static inline void put_u32(uint8_t *p, uint32_t v) { memcpy(p, &v, 4); }
static inline uint16_t get_u16(const uint8_t *p) {
    uint16_t v;
    memcpy(&v, p, 2);
    return v;
}
static inline int32_t get_i32(const uint8_t *p) {
    int32_t v;
    memcpy(&v, p, 4);
    return v;
}
static inline uint32_t get_u32(const uint8_t *p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return v;
}

JNIEXPORT jint JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeProbe(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return ensure_symbols() ? 1 : 0;
}

// 返回形如 "20=0 24=118342 28=0"，让状态里能直接看到真实头长
JNIEXPORT jstring JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeHdrHist(JNIEnv *env, jclass clazz) {
    (void) clazz;
    char buf[256];
    int off = 0;
    off += snprintf(buf + off, sizeof(buf) - off, "hdr ");
    for (int i = 0; i < 32 && off < (int) sizeof(buf) - 32; i++) {
        if (g_hdr_hist[i] == 0) continue;
        off += snprintf(buf + off, sizeof(buf) - off, "%d=%u ", i, g_hdr_hist[i]);
    }
    return (*env)->NewStringUTF(env, buf);
}

// ─────────────────────────────────────────────────────────────────────────────
// 槽表：生产者线程 + 环形缓冲
//
// 1.6.100/1.6.101 的写法是「Kotlin 读线程直接调 nativeReadBatch，在槽锁内循环
// p_read」。真机上暴露了两个致命后果：
//   ① 即便给 logger_list 传了 NONBLOCK，这条读路径在「缓冲已追平、这一刻没有新
//      条目」时仍会进阻塞读 —— Kotlin 读线程卡在 JNI 里，Diag.scanned 恒为 -1、
//      窗口不再涨，看起来像「通道静默」；
//   ② 那个线程一直占着槽锁，下一次 open 扫描空闲槽时被同一把锁挡住，
//      start_capture / stop 直接挂住（实测 MCP 请求 60 秒超时）。
//
// 现在把「读」交给每个槽自己的生产者线程：它独占 logger_list，读到什么就序列化
// 成同样的线格式塞进环形缓冲；Kotlin 侧只做「取走缓冲里已就绪的字节」，一次
// trylock，拿不到就立刻返回 0。关流只置位 stop，绝不 join 阻塞控制线程。
// list 只由生产者线程释放，任何其他线程都不碰它，也就不存在 use-after-free。
// ─────────────────────────────────────────────────────────────────────────────
#define LOGLENS_MAX_STREAMS 8
#define RING_BYTES (512 * 1024)

typedef struct {
    pthread_mutex_t mu;
    pthread_cond_t cv;
    void *list;          // 非 NULL = 这个槽被占用（只有生产者线程会动它）
    pthread_t th;
    int thread_on;
    volatile int stop;
    uint8_t *ring;
    size_t head;         // 写位置
    size_t used;         // 已写入未读走的字节数
    unsigned long dropped;
} ll_slot;

static ll_slot g_slots[LOGLENS_MAX_STREAMS];
static pthread_once_t g_slots_once = PTHREAD_ONCE_INIT;

static void slots_init(void) {
    for (int i = 0; i < LOGLENS_MAX_STREAMS; i++) {
        pthread_mutex_init(&g_slots[i].mu, NULL);
        pthread_cond_init(&g_slots[i].cv, NULL);
        g_slots[i].list = NULL;
        g_slots[i].thread_on = 0;
        g_slots[i].stop = 0;
        g_slots[i].ring = NULL;
        g_slots[i].head = 0;
        g_slots[i].used = 0;
        g_slots[i].dropped = 0;
    }
}

// handle → 槽。返回 NULL 表示句柄非法。
static ll_slot *slot_of(jlong handle) {
    if (handle <= 0 || handle > LOGLENS_MAX_STREAMS) return NULL;
    pthread_once(&g_slots_once, slots_init);
    return &g_slots[(int) handle - 1];
}

// 往环里塞一段字节；环满就丢并计数（宁可丢，也不能反压住 logd 的读）
static void ring_push(ll_slot *s, const uint8_t *data, size_t n) {
    pthread_mutex_lock(&s->mu);
    if (s->ring == NULL || RING_BYTES - s->used < n) {
        s->dropped++;
        pthread_mutex_unlock(&s->mu);
        return;
    }
    size_t first = RING_BYTES - s->head;
    if (first > n) first = n;
    memcpy(s->ring + s->head, data, first);
    if (n > first) memcpy(s->ring, data + first, n - first);
    s->head = (s->head + n) % RING_BYTES;
    s->used += n;
    pthread_mutex_unlock(&s->mu);
}

// 把一条 log_msg 解析成线格式写进 out，返回写出的字节数；0 表示这条跳过
static size_t serialize_entry(const uint8_t *entry, int got, uint8_t *out, size_t cap) {
    uint16_t len = get_u16(entry);
    uint16_t hdr = get_u16(entry + 2);
    if (hdr == 0) hdr = 20;
    if (hdr != 20 && hdr != 24 && hdr != 28) return 0;
    if ((int) hdr + (int) len > got) return 0;

    // 头字段按 AOSP log_msg 的真实布局读：pid/tid 都是 int32，后面依次 sec/nsec，
    // 尾部字段随 hdr_size 变：hdr=20 没有尾字段；hdr=24 的 offset 20 是 lid（v3）
    // 或 euid（v2）；hdr=28 是 20=lid、24=uid（v4）。
    int32_t pid = get_i32(entry + 4);
    int32_t tid = get_i32(entry + 8);
    uint32_t sec = get_u32(entry + 12);
    uint32_t nsec = get_u32(entry + 16);
    uint32_t trail20 = (hdr >= 24) ? get_u32(entry + 20) : 0xFFFFFFFFu;
    int32_t uid;
    if (hdr >= 28) {
        uid = (int32_t) get_u32(entry + 24);
    } else if (hdr == 24) {
        // v3 的 lid 是缓冲编号（0~5），v2 的 euid 至少是真实 uid。用值域区分。
        uid = (trail20 <= 7u) ? -1 : (int32_t) trail20;
    } else {
        uid = -1;
    }

    const uint8_t *msg = entry + hdr;
    if (len < 2) return 0;
    uint8_t prio = msg[0];
    const uint8_t *tagStart = msg + 1;
    int tagLen = 0;
    while (tagLen < (int) len - 1 && tagStart[tagLen] != 0) tagLen++;
    int msgOff = 1 + tagLen + 1;
    if (msgOff > (int) len) return 0;
    int msgLen = (int) len - msgOff;

    size_t need = 1 + 4 + 4 + 4 + 4 + 4 + 2 + (size_t) tagLen + 2 + (size_t) msgLen;
    if (need > cap) return 0;

    uint8_t *w = out;
    *w++ = prio;
    put_i32(w, pid);
    w += 4;
    put_i32(w, tid);
    w += 4;
    put_u32(w, sec);
    w += 4;
    put_u32(w, nsec);
    w += 4;
    put_i32(w, uid);
    w += 4;
    put_u16(w, (uint16_t) tagLen);
    w += 2;
    if (tagLen > 0) memcpy(w, tagStart, tagLen);
    w += tagLen;
    put_u16(w, (uint16_t) msgLen);
    w += 2;
    if (msgLen > 0) memcpy(w, msg + msgOff, msgLen);
    w += msgLen;

    g_hdr_hist[hdr < 32 ? hdr : 31]++;
    return need;
}

static void *reader_main(void *arg) {
    ll_slot *s = (ll_slot *) arg;
    uint8_t *entry = (uint8_t *) malloc(MAX_ENTRY_BYTES + 64);
    uint8_t *wire = (uint8_t *) malloc(MAX_WIRE_BYTES);
    if (entry == NULL || wire == NULL) {
        free(entry);
        free(wire);
        pthread_mutex_lock(&s->mu);
        if (s->list != NULL) p_free(s->list);
        s->list = NULL;
        s->thread_on = 0;
        pthread_mutex_unlock(&s->mu);
        return NULL;
    }
    while (!s->stop) {
        int got = p_read(s->list, entry);
        if (got == -EAGAIN) { // 暂时没有新条目
            usleep(4000);
            continue;
        }
        if (got == -4 /* -EINTR 兜一层 */) continue;
        if (got <= 0) {
            // 读失败或流结束：让 Kotlin 侧看到「这条流不再出数」，自己收尾
            usleep(4000);
            if (s->stop) break;
            continue;
        }
        size_t n = serialize_entry(entry, got, wire, MAX_WIRE_BYTES);
        if (n > 0) ring_push(s, wire, n);
    }
    // 只有生产者线程释放 list：别的线程从不碰它
    if (s->list != NULL) p_free(s->list);
    free(entry);
    free(wire);
    pthread_mutex_lock(&s->mu);
    s->list = NULL;
    s->thread_on = 0;
    pthread_cond_broadcast(&s->cv);
    pthread_mutex_unlock(&s->mu);
    return NULL;
}

JNIEXPORT jlong JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeOpen(JNIEnv *env, jclass clazz, jint mask, jint tail) {
    (void) env;
    (void) clazz;
    if (!ensure_symbols()) return 0;
    pthread_once(&g_slots_once, slots_init);

    for (int i = 0; i < LOGLENS_MAX_STREAMS; i++) {
        ll_slot *s = &g_slots[i];
        // trylock：绝不为抢槽而阻塞控制线程（上版本就是在这里挂住 MCP 请求的）
        if (pthread_mutex_trylock(&s->mu) != 0) continue;
        if (s->list != NULL || s->thread_on) {
            pthread_mutex_unlock(&s->mu);
            continue;
        }
        // mode 用非阻塞；即便某个 ROM 忽略它、读进阻塞，也只会卡住生产者线程，
        // 不会卡住 Kotlin 的读线程和控制线程。
        void *list = p_alloc(0x0008 /* ANDROID_LOG_NONBLOCK */, (unsigned int) tail, 0);
        if (list == NULL) {
            pthread_mutex_unlock(&s->mu);
            return 0;
        }
        int opened = 0;
        if (mask & (1 << LOG_ID_MAIN)) {
            if (p_open(list, LOG_ID_MAIN) != NULL) opened++;
        }
        if (mask & (1 << LOG_ID_RADIO)) {
            if (p_open(list, LOG_ID_RADIO) != NULL) opened++;
        }
        if (mask & (1 << LOG_ID_KERNEL)) {
            if (p_open(list, LOG_ID_KERNEL) != NULL) opened++;
        }
        if (mask & (1 << LOG_ID_SYSTEM)) {
            if (p_open(list, LOG_ID_SYSTEM) != NULL) opened++;
        }
        if (mask & (1 << LOG_ID_CRASH)) {
            if (p_open(list, LOG_ID_CRASH) != NULL) opened++;
        }
        if (opened == 0) {
            p_free(list);
            pthread_mutex_unlock(&s->mu);
            return 0;
        }
        if (s->ring == NULL) s->ring = (uint8_t *) malloc(RING_BYTES);
        if (s->ring == NULL) {
            p_free(list);
            pthread_mutex_unlock(&s->mu);
            return 0;
        }
        s->list = list;
        s->stop = 0;
        s->head = 0;
        s->used = 0;
        s->dropped = 0;
        s->thread_on = 1;
        if (pthread_create(&s->th, NULL, reader_main, s) != 0) {
            s->thread_on = 0;
            s->list = NULL;
            p_free(list);
            pthread_mutex_unlock(&s->mu);
            return 0;
        }
        pthread_mutex_unlock(&s->mu);
        return (jlong) (i + 1);
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeReadBatch(
        JNIEnv *env, jclass clazz, jlong handle, jobject outBuf, jint capacity, jint maxEntries) {
    (void) clazz;
    (void) maxEntries;
    ll_slot *s = slot_of(handle);
    if (s == NULL) return -1;

    uint8_t *out = (uint8_t *) (*env)->GetDirectBufferAddress(env, outBuf);
    if (out == NULL) return -2;

    // 只取走环里已经就绪的字节：不阻塞、不等待、不做任何读操作
    if (pthread_mutex_trylock(&s->mu) != 0) return 0;
    if (s->ring == NULL || s->used == 0) {
        pthread_mutex_unlock(&s->mu);
        return 0;
    }
    size_t n = s->used;
    if (n > (size_t) capacity) n = (size_t) capacity;
    size_t tail = (s->head + RING_BYTES - s->used) % RING_BYTES;
    size_t first = RING_BYTES - tail;
    if (first > n) first = n;
    memcpy(out, s->ring + tail, first);
    if (n > first) memcpy(out + first, s->ring, n - first);
    s->used -= n;
    pthread_mutex_unlock(&s->mu);
    return (jint) n;
}

JNIEXPORT void JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeClose(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    ll_slot *s = slot_of(handle);
    if (s == NULL) return;
    // 置位即可：list 由生产者线程自己释放。等 200ms 让它自己收尾，等不到就直接 detach，
    // 绝不让控制线程（MCP 请求线程）卡在这里。
    s->stop = 1;
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_nsec += 200L * 1000 * 1000;
    if (ts.tv_nsec >= 1000000000L) {
        ts.tv_sec += 1;
        ts.tv_nsec -= 1000000000L;
    }
    pthread_mutex_lock(&s->mu);
    while (s->thread_on) {
        if (pthread_cond_timedwait(&s->cv, &s->mu, &ts) != 0) break;
    }
    int still_on = s->thread_on;
    pthread_mutex_unlock(&s->mu);
    // 没等到收尾就把线程放开，别让它把槽永久占住；list 会在它退出时自己释放。
    if (still_on) pthread_detach(s->th);
}
