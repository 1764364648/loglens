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

#define LOG_ID_MAIN 0
#define LOG_ID_SYSTEM 3
#define LOG_ID_CRASH 4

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
//   u8 prio | i32 pid | i32 tid | u32 sec | u32 nsec | u16 tagLen | tag | u16 msgLen | msg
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

JNIEXPORT jint JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeProbe(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return ensure_symbols() ? 1 : 0;
}

JNIEXPORT jlong JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeOpen(JNIEnv *env, jclass clazz, jint mask, jint tail) {
    (void) env;
    (void) clazz;
    if (!ensure_symbols()) return 0;
    // mode 用非阻塞：读不到就返回 -EAGAIN，交回 Kotlin 侧自己 sleep，方便随时停下
    void *list = p_alloc(0x0008 /* ANDROID_LOG_NONBLOCK */, (unsigned int) tail, 0);
    if (list == NULL) return 0;
    int opened = 0;
    if (mask & (1 << LOG_ID_MAIN)) {
        if (p_open(list, LOG_ID_MAIN) != NULL) opened++;
    }
    if (mask & (1 << LOG_ID_SYSTEM)) {
        if (p_open(list, LOG_ID_SYSTEM) != NULL) opened++;
    }
    if (mask & (1 << LOG_ID_CRASH)) {
        if (p_open(list, LOG_ID_CRASH) != NULL) opened++;
    }
    if (opened == 0) {
        p_free(list);
        return 0;
    }
    return (jlong) (intptr_t) list;
}

/**
 * 读一批。返回：
 *   > 0  写入 out 的字节数
 *     0  这轮暂时没有数据（EAGAIN）
 *  < 0  致命错误（-1 = 读取失败，-2 = 缓冲太小/编码越界）
 */
JNIEXPORT jint JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeReadBatch(
        JNIEnv *env, jclass clazz, jlong handle, jobject outBuf, jint capacity, jint maxEntries) {
    (void) clazz;
    if (handle == 0) return -1;
    void *list = (void *) (intptr_t) handle;

    uint8_t *out = (uint8_t *) (*env)->GetDirectBufferAddress(env, outBuf);
    if (out == NULL) return -2;

    uint8_t entry[MAX_ENTRY_BYTES + 64]; // 栈上，别用 static：两条流会互相踩
    int written = 0;
    int count = 0;

    while (count < maxEntries) {
        int got = p_read(list, entry);
        if (got == -EAGAIN || got == -4 /* -EINTR 兜一层 */) {
            break; // 没有更多就先返回已读的
        }
        if (got <= 0) {
            if (written > 0) break;                       // 已读到的照常交付
            return (got == 0) ? 0 : -1;                   // 0 = EOF
        }

        uint16_t len = get_u16(entry);
        uint16_t hdr = get_u16(entry + 2);
        if (hdr == 0) hdr = 20;                            // v1 的 __pad 恒为 0
        if (hdr != 20 && hdr != 24 && hdr != 28) {
            if (written > 0) break;
            return -2;
        }
        int32_t pid = get_i32(entry + 4);
        int32_t tid = (int32_t) get_u32(entry + 8);
        uint32_t sec = get_u32(entry + 12);
        uint32_t nsec = get_u32(entry + 16);

        if ((int) hdr + (int) len > got) {
            if (written > 0) break;
            return -2;
        }
        const uint8_t *msg = entry + hdr;
        // main/system/crash 的 msg 布局：优先级字符 + tag + '\0' + 正文
        if (len < 2) continue;
        uint8_t prio = msg[0];
        const uint8_t *tagStart = msg + 1;
        int tagLen = 0;
        while (tagLen < (int) len - 1 && tagStart[tagLen] != 0) tagLen++;
        int msgOff = 1 + tagLen + 1;
        if (msgOff > (int) len) continue;
        int msgLen = (int) len - msgOff;

        int need = 1 + 4 + 4 + 4 + 4 + 2 + tagLen + 2 + msgLen;
        if (written + need > capacity) {
            if (written > 0) break;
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
    return (jint) written;
}

JNIEXPORT void JNICALL
Java_dev_loglens_logcat_LiblogReader_nativeClose(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    if (handle == 0 || p_free == NULL) return;
    p_free((void *) (intptr_t) handle);
}
