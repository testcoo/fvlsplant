/*
 * fv_shim.c —— S0 最小验证版（纯转发 + 日志，不含任何 hook）
 *
 * 职责：
 *   1. 顶替 files/liburldb.so 被 FV 加载时，JNI_OnLoad 先 dlopen 同目录的 liburldb_orig.so；
 *   2. 解析原库 25 个 Java_com_fooview_android_keywords_KeywordList_* 地址填入 fv_orig[]；
 *   3. fv_tramp.S 里的 25 个 naked 跳板直接跳到 fv_orig[i]；
 *   4. 调用原库的 JNI_OnLoad，并把全过程写到 同目录/fvso.log（同时打 logcat，tag=fvso）。
 *
 * 不链接任何第三方库；仅依赖 libc / libdl / liblog。
 */
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "fv_symtab.h"

#define FV_TAG "fvso"
#define FV_STAGE "S1"
#define FV_BUILD "B4"

/* 与 fv_tramp.S 中的 adrp/add 目标同名；隐藏可见性，不进动态符号表 */
__attribute__((visibility("hidden"))) void *fv_orig[FV_SYM_COUNT];

static char g_dir[512];
static char g_log_path[600];
static int g_log_ready;
static int g_in_load;

/* 非 static：供 fv_lsplant.cpp（C++）调用；默认隐藏可见性，不进导出表 */
void fv_log(const char *fmt, ...) {
    char msg[768];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);

    __android_log_print(ANDROID_LOG_INFO, FV_TAG, "%s", msg);

    if (!g_log_ready) return;

    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    struct tm tmv;
    localtime_r(&ts.tv_sec, &tmv);

    char line[1024];
    int n = snprintf(line, sizeof(line),
                     "[fvso %04d-%02d-%02d %02d:%02d:%02d.%03ld] %s\n",
                     tmv.tm_year + 1900, tmv.tm_mon + 1, tmv.tm_mday,
                     tmv.tm_hour, tmv.tm_min, tmv.tm_sec, (long)(ts.tv_nsec / 1000000),
                     msg);
    if (n <= 0) return;
    if ((size_t)n >= sizeof(line)) n = (int)sizeof(line) - 1;

    int fd = open(g_log_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (fd >= 0) {
        ssize_t w = write(fd, line, (size_t)n);
        (void)w;
        close(fd);
    }
}

/* 用 dladdr 自身路径推出 liburldb.so 所在目录，避免写死 /data/user/0 */
static void fv_resolve_dir(void) {
    Dl_info info;
    memset(&info, 0, sizeof(info));
    if (dladdr((void *)&JNI_OnLoad, &info) != 0 && info.dli_fname != NULL) {
        snprintf(g_dir, sizeof(g_dir), "%s", info.dli_fname);
        char *slash = strrchr(g_dir, '/');
        if (slash != NULL) {
            *slash = '\0';
        } else {
            g_dir[0] = '\0';
        }
    } else {
        snprintf(g_dir, sizeof(g_dir), "%s", "/data/user/0/com.fooview.android.fooview/files");
    }
    if (g_dir[0] != '\0') {
        snprintf(g_log_path, sizeof(g_log_path), "%s/fvso.log", g_dir);
        g_log_ready = 1;
    }
}

typedef jint (*fv_jni_onload_fn)(JavaVM *, void *);

/* fv_lsplant.cpp 用：so 所在目录（外置 dex 同目录） */
const char *fv_get_dir(void) { return g_dir; }

/* fv_lsplant.cpp：后台线程初始化 LSPlant + 载入外置 dex + 执行脚本 onLoad 安装 hook */
extern void fv_lsplant_start(JavaVM *vm);

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    if (g_in_load) {
        return JNI_VERSION_1_6;
    }
    g_in_load = 1;

    fv_resolve_dir();
    fv_log("==== FV shim %s (build %s) 载入 | pid=%d | dir=%s", FV_STAGE, FV_BUILD,
           (int)getpid(), g_dir);
    fv_log("JNI env: vm=%p log=%s", (void *)vm, g_log_ready ? g_log_path : "(日志路径未知)");

    char orig_path[600];
    snprintf(orig_path, sizeof(orig_path), "%s/liburldb_orig.so", g_dir);

    struct stat st;
    if (stat(orig_path, &st) == 0) {
        fv_log("原库存在: %s | size=%ld bytes", orig_path, (long)st.st_size);
    } else {
        fv_log("原库 stat 失败: %s | errno=%d (%s)", orig_path, errno, strerror(errno));
    }

    void *handle = dlopen(orig_path, RTLD_NOW);
    if (handle == NULL) {
        const char *e = dlerror();
        fv_log("FATAL dlopen 原库失败: %s", e ? e : "(null)");
        g_in_load = 0;
        return JNI_ERR;
    }
    fv_log("dlopen 原库 ok: handle=%p", handle);

    int ok = 0;
    int first_missing = -1;
    for (int i = 0; i < FV_SYM_COUNT; ++i) {
        void *addr = dlsym(handle, fv_sym_names[i]);
        fv_orig[i] = addr;
        if (addr != NULL) {
            ++ok;
        } else {
            if (first_missing < 0) first_missing = i;
            fv_log("  缺符号[%02d]: %s", i, fv_sym_names[i]);
        }
    }
    fv_log("符号解析: %d/%d 成功%s", ok, FV_SYM_COUNT,
           first_missing >= 0 ? " (有缺失!)" : "");
    for (int i = 0; i < FV_SYM_COUNT; ++i) {
        if (fv_orig[i] != NULL) {
            fv_log("  [%02d] %-70s -> %p", i, fv_sym_names[i], fv_orig[i]);
        }
    }

    fv_jni_onload_fn orig_onload = (fv_jni_onload_fn)dlsym(handle, "JNI_OnLoad");
    if (orig_onload != NULL) {
        jint r = orig_onload(vm, reserved);
        fv_log("原库 JNI_OnLoad -> 0x%x (期望 0x10006 = JNI_VERSION_1_6)", (unsigned)r);
    } else {
        fv_log("原库未导出 JNI_OnLoad（跳过）");
    }

    if (ok == 0) {
        fv_log("FATAL 原库没有任何可用符号，放弃接管");
        g_in_load = 0;
        return JNI_ERR;
    }

    fv_log("S0 转发就绪: 25 个跳板已指向原库");

    /* L2 通用版（Rhino 1.7.15.1 + ES6）：只认外置 dex（files/fv_hooker.dex）。没有就什么都不做，不轮询。 */
    char dex_path[600];
    snprintf(dex_path, sizeof(dex_path), "%s/fv_hooker.dex", g_dir);
    struct stat dexst;
    if (stat(dex_path, &dexst) == 0 && dexst.st_size > 0) {
        fv_log("外置 dex 存在: %s | size=%ld 字节 -> 启动 LSPlant + Hook", dex_path,
               (long)dexst.st_size);
        fv_lsplant_start(vm);
    } else {
        fv_log("未发现外置 dex（%s）：跳过 LSPlant 初始化与 hook，仅保留原库转发", dex_path);
    }
    g_in_load = 0;
    return JNI_VERSION_1_6;
}
