//
// liblog 直读：绕开 logcat 子进程与文本格式化这一层，直接从 logd 拿二进制 log_msg。
//
// 这样做的前提是「本进程已经有 READ_LOGS 有效权限位」——root / Shizuku 通道下本进程
// 没有权限，直读必然失败，所以那条路继续用 su / Shizuku 拉起 logcat。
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

#define LOG_ID_MAIN 0
#define LOG_ID_RADIO 1
#define LOG_ID_EVENTS 2
#define LOG_ID_SYSTEM 3
#define LOG_ID_CRASH 4
#define LOG_ID_KERNEL 5

// 与 AOSP liblog 的 LOGGER_ENTRY_MAX_LEN 对齐再留余量：读缓冲必须能装下最大一条
#define MAX_ENTRY_BYTES 8320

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
//   1.6.100 起在 nsec 后面多给 4 字节 logged uid：
//   u8 prio | i32 pid | i32 tid | u32 sec | u32 nsec | i32 uid | u16 tagLen | tag | u16 msgLen | msg
//   为什么要 uid：自授权（只有本进程的 READ_LOGS 权限位）时 `ps` 只看得见自己，
//   pidSet 恒空，单应用模式按 pid 就永远筛不出目标行——真机实测 liblog 直读 2 秒扫了
//   104 万行、窗口却一条没有。uid 就在 logger_entry 头里（hdr>=24 时 offset 20），
//   拿到它就能直接按 uid 筛，不需要知道目标进程号。
// 字节序与 Android 上的 ARM 一致，Kotlin 侧按同样的顺序读。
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

JNIEXPORT jint JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeProbe(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return ensure_symbols() ? 1 : 0;
}

// ─────────────────────────────────────────────────────────────────────────────
// 句柄槽表
//
// 原来 handle 直接就是 android_logger_list_alloc 返回的裸指针，close 就是
// logger_list_free。这在「读线程还在 nativeReadBatch 里、控制线程调 stop() 去 close」
// 的时候是 use-after-free；而 readNative 退出时自己也会 close 一次同一个 handle，
// 那就是 double free。两个都会让 scudo 检出堆损坏并 abort —— 现场就是
// `Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE)`，进程整个没了，
// MCP 连接被掐断、App 重启、缓冲区清零。
//
// 现在 handle 是「槽号 + 1」，每条流占一个槽。槽里自带互斥锁：读、关都持锁，
// 谁先拿到谁做完，绝不可能读到已释放的 list。关两次是幂等的。
// ─────────────────────────────────────────────────────────────────────────────
#define LOGLENS_MAX_STREAMS 8

typedef struct {
    pthread_mutex_t mu;
    void *list;   // NULL = 这个槽空闲
} ll_slot;

static ll_slot g_slots[LOGLENS_MAX_STREAMS];
static pthread_once_t g_slots_once = PTHREAD_ONCE_INIT;

static void slots_init(void) {
    for (int i = 0; i < LOGLENS_MAX_STREAMS; i++) {
        pthread_mutex_init(&g_slots[i].mu, NULL);
        g_slots[i].list = NULL;
    }
}

// handle → 槽。返回 NULL 表示句柄非法。
static ll_slot *slot_of(jlong handle) {
    if (handle <= 0 || handle > LOGLENS_MAX_STREAMS) return NULL;
    pthread_once(&g_slots_once, slots_init);
    return &g_slots[(int) handle - 1];
}

JNIEXPORT jlong JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeOpen(JNIEnv *env, jclass clazz, jint mask, jint tail) {
    (void) env;
    (void) clazz;
    if (!ensure_symbols()) return 0;
    pthread_once(&g_slots_once, slots_init);

    for (int i = 0; i < LOGLENS_MAX_STREAMS; i++) {
        ll_slot *s = &g_slots[i];
        pthread_mutex_lock(&s->mu);
        if (s->list != NULL) { // 已被占用
            pthread_mutex_unlock(&s->mu);
            continue;
        }
        // mode 用非阻塞：读不到就返回 -EAGAIN，交回 Kotlin 侧自己 sleep，方便随时停下
        void *list = p_alloc(0x0008 /* ANDROID_LOG_NONBLOCK */, (unsigned int) tail, 0);
        if (list == NULL) {
            pthread_mutex_unlock(&s->mu);
            return 0;
        }
        int opened = 0;
        if (mask & (1 << LOG_ID_MAIN)) {
            if (p_open(list, LOG_ID_MAIN) != NULL) opened++;
        }
        // radio / kernel：上层（spawnNative）会把用户显式点选的这两个缓冲写进 mask。
        // 这里原来只认 main/system/crash，于是 mask 里那两位形同虚设——
        // 上层以为「已经打开」，读端一次都没开，read_buffers 还会照着 mask 报成「在读」。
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
        s->list = list;
        pthread_mutex_unlock(&s->mu);
        return (jlong) (i + 1);
    }
    return 0; // 槽满了：调用方只会有 1~2 条流，走到这里说明有句柄没关
}

/**
 * 读一批。返回：
 *   > 0  写入 out 的字节数
 *     0  这轮暂时没有数据（EAGAIN）
 *  < 0  致命错误（-1 = 读取失败/句柄已关，-2 = 缓冲太小/编码越界）
 */
JNIEXPORT jint JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeReadBatch(
        JNIEnv *env, jclass clazz, jlong handle, jobject outBuf, jint capacity, jint maxEntries) {
    (void) clazz;
    ll_slot *s = slot_of(handle);
    if (s == NULL) return -1;

    uint8_t *out = (uint8_t *) (*env)->GetDirectBufferAddress(env, outBuf);
    if (out == NULL) return -2;

    // 栈上，不共享：两条流互不干扰
    uint8_t entry[MAX_ENTRY_BYTES + 64];

    pthread_mutex_lock(&s->mu);
    if (s->list == NULL) { // 已被 stop() 关掉，别碰
        pthread_mutex_unlock(&s->mu);
        return -1;
    }
    void *list = s->list;

    int written = 0;
    int count = 0;

    while (count < maxEntries) {
        int got = p_read(list, entry);
        if (got == -EAGAIN || got == -4 /* -EINTR 兜一层 */) {
            break;
        }
        if (got <= 0) {
            if (written > 0) break;
            pthread_mutex_unlock(&s->mu);
            return (got == 0) ? 0 : -1;
        }

        uint16_t len = get_u16(entry);
        uint16_t hdr = get_u16(entry + 2);
        if (hdr == 0) hdr = 20;
        if (hdr != 20 && hdr != 24 && hdr != 28) {
            if (written > 0) break;
            pthread_mutex_unlock(&s->mu);
            return -2;
        }
        g_hdr_hist[hdr < 32 ? hdr : 31]++;
        // 头字段按 AOSP log_msg 的真实布局读：pid/tid 都是 int32，后面依次 sec/nsec，
        // 尾部字段随 hdr_size 变：
        //   hdr=20  v1：len,hdr,pid,tid,sec,nsec                      —— 没有 euid
        //   hdr=24  v2:…,euid   /  v3:…,lid                          —— offset 20 一个 u32 含义二选一
        //   hdr=28  v4:…,lid,uid                                      —— uid 在 offset 24
        // 1.6.100 当时把 offset 20 一律当 uid，真机上就是取到了 lid（0~5）或者读偏了，
        // 所以按 uid 筛永远筛不到目标应用——这一点必须先由 hdr 直方图证实再定判据。
        int32_t pid = get_i32(entry + 4);
        int32_t tid = get_i32(entry + 8);
        uint32_t sec = get_u32(entry + 12);
        uint32_t nsec = get_u32(entry + 16);
        uint32_t trail20 = (hdr >= 24) ? get_u32(entry + 20) : 0xFFFFFFFFu;
        int32_t uid;
        if (hdr >= 28) {
            uid = (int32_t) get_u32(entry + 24);           // v4：uid 明确在 24
        } else if (hdr == 24) {
            // v2 的 euid 与 v3 的 lid 共用 offset 20。lid 是缓冲编号（0~5），
            // 而 euid 至少是某个真实 uid（>=1000，或 system 的 1000）。用值域区分。
            uid = (trail20 <= 7u) ? -1 : (int32_t) trail20;
        } else {
            uid = -1;
        }

        if ((int) hdr + (int) len > got) {
            if (written > 0) break;
            pthread_mutex_unlock(&s->mu);
            return -2;
        }
        const uint8_t *msg = entry + hdr;
        if (len < 2) continue;
        uint8_t prio = msg[0];
        const uint8_t *tagStart = msg + 1;
        int tagLen = 0;
        while (tagLen < (int) len - 1 && tagStart[tagLen] != 0) tagLen++;
        int msgOff = 1 + tagLen + 1;
        if (msgOff > (int) len) continue;
        int msgLen = (int) len - msgOff;

        int need = 1 + 4 + 4 + 4 + 4 + 4 + 2 + tagLen + 2 + msgLen;
        if (written + need > capacity) {
            if (written > 0) break;
            pthread_mutex_unlock(&s->mu);
            return -2;
        }

        uint8_t *w = out + written;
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

        written += need;
        count++;
    }
    pthread_mutex_unlock(&s->mu);
    return (jint) written;
}

JNIEXPORT void JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeClose(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    ll_slot *s = slot_of(handle);
    if (s == NULL) return;
    if (p_free == NULL) return;
    // 和 nativeReadBatch 抢同一把锁：读线程还在读时，这里会等它这一批读完再 free。
    // 关两次是幂等的（第二次 list 已经是 NULL）。
    pthread_mutex_lock(&s->mu);
    if (s->list != NULL) {
        p_free(s->list);
        s->list = NULL;
    }
    pthread_mutex_unlock(&s->mu);
}
