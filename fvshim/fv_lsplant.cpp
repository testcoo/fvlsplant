// fv_lsplant.cpp —— B 实验版（Rhino）：外置 runner dex（files/fv_hooker.dex，含 Rhino 1.7.15.1）
// + 外置脚本 files/fv_hook.js，均只在启动时读取一次，不内嵌、不兜底、不轮询。
// so 启动时只读一次外置 dex；缺失/非法则不做任何 hook（由 fv_shim.c 先判断存在性）。
//
// 流程（后台线程）：
//   1. shadowhook_init(UNIQUE)   需要同目录 libshadowhook_nothing.so 做 soinfo 校准
//   2. dl_iterate_phdr 定位 libart.so，解析 .dynsym 以及 .gnu_debugdata 内嵌的 .symtab
//   3. lsplant::Init(env, info) 并记录结果、hook 次数、符号解析命中/缺失
//
// Android 16 的 libart.so 被 strip 且通过 Play 系统更新后，GetMethodShorty 等内部符号
// 不再出现在 .dynsym 中，只保留在 .gnu_debugdata（xz 压缩的 mini debug ELF）里，
// 因此这里额外解压并解析它。
//
// 任何异常都只写日志，不影响 S0 的 25 个跳板转发。
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include "lsplant.hpp"
#include "shadowhook.h"
#include "xz.h"

extern "C" void fv_log(const char *fmt, ...);
extern "C" const char *fv_get_dir(void);

namespace {

bool InRange(size_t size, size_t offset, size_t need) {
    return offset <= size && need <= size - offset;
}

/* xz 解压 .gnu_debugdata（单流；输出缓冲动态增长） */
bool XzDecompress(const uint8_t *in, size_t in_size, std::vector<uint8_t> &out) {
    // xz-embedded 的 CRC 查表不会自动初始化，漏掉会导致 Stream Header 校验失败
    // （表现为 XZ_DATA_ERROR，in_pos=12）。
    static std::once_flag s_xz_once;
    std::call_once(s_xz_once, [] {
        xz_crc32_init();
        xz_crc64_init();
    });

    struct xz_dec *s = xz_dec_init(XZ_DYNALLOC, 1u << 26);
    if (s == nullptr) {
        fv_log("S1: xz_dec_init 失败");
        return false;
    }
    out.clear();
    out.reserve(4u << 20);

    struct xz_buf b {};
    b.in = in;
    b.in_size = in_size;
    b.in_pos = 0;
    bool ok = false;
    for (;;) {
        size_t base = out.size();
        size_t chunk = out.capacity() - base;
        if (chunk == 0) {
            if (out.capacity() >= (64u << 20)) {
                fv_log("S1: xz 输出超过 64MB，放弃");
                break;
            }
            out.reserve(out.capacity() * 2);
            chunk = out.capacity() - base;
        }
        // 关键：必须先 resize 把 size 推上去，xz 才写进 vector 的合法区域；
        // 否则先写后 resize 会被零初始化覆盖（导致解压结果全 0）。
        out.resize(base + chunk);
        b.out = out.data() + base;
        b.out_pos = 0;
        b.out_size = chunk;
        enum xz_ret r = xz_dec_run(s, &b);
        out.resize(base + b.out_pos);
        if (r == XZ_STREAM_END) {
            ok = true;
            break;
        }
        if (r == XZ_OK) continue;
        fv_log("S1: xz 解压失败 ret=%d (in %zu/%zu, out %zu)", static_cast<int>(r), b.in_pos,
               b.in_size, out.size());
        break;
    }
    xz_dec_end(s);
    return ok;
}

/* 解析磁盘上 libart.so 的符号：.symtab / .dynsym，以及 .gnu_debugdata 里的 mini .symtab */
class ArtSymbols {
public:
    ~ArtSymbols() {
        if (data_ != nullptr) {
            munmap(const_cast<uint8_t *>(data_), size_);
        }
    }

    bool Open() {
        struct Search {
            uintptr_t bias = 0;
            std::string path;
        } search;
        dl_iterate_phdr(
            [](struct dl_phdr_info *info, size_t, void *data) -> int {
                if (info->dlpi_name == nullptr || info->dlpi_name[0] == '\0') return 0;
                std::string_view name(info->dlpi_name);
                auto pos = name.rfind('/');
                std::string_view base = pos == std::string_view::npos ? name : name.substr(pos + 1);
                if (base != "libart.so") return 0;
                auto *s = static_cast<Search *>(data);
                s->bias = info->dlpi_addr;
                s->path.assign(name);
                return 1;
            },
            &search);
        bias_ = search.bias;
        path_ = search.path.empty() ? std::string("/apex/com.android.art/lib64/libart.so") : search.path;
        fv_log("S1: libart 路径 %s bias=0x%zx", path_.c_str(), static_cast<size_t>(bias_));

        int fd = open(path_.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            fv_log("S1: 打开 libart 失败 %s errno=%d (%s)", path_.c_str(), errno, strerror(errno));
            return false;
        }
        struct stat st {};
        if (fstat(fd, &st) != 0 || st.st_size <= 0) {
            fv_log("S1: fstat libart 失败 errno=%d", errno);
            close(fd);
            return false;
        }
        size_ = static_cast<size_t>(st.st_size);
        void *mapped = mmap(nullptr, size_, PROT_READ, MAP_PRIVATE, fd, 0);
        close(fd);
        if (mapped == MAP_FAILED) {
            fv_log("S1: mmap libart 失败 errno=%d (%s)", errno, strerror(errno));
            size_ = 0;
            return false;
        }
        data_ = static_cast<const uint8_t *>(mapped);

        if (size_ < sizeof(Elf64_Ehdr)) {
            fv_log("S1: libart 文件过小");
            return false;
        }
        const auto *eh = reinterpret_cast<const Elf64_Ehdr *>(data_);
        if (memcmp(eh->e_ident, ELFMAG, SELFMAG) != 0 || eh->e_ident[EI_CLASS] != ELFCLASS64) {
            fv_log("S1: libart 不是 64 位 ELF");
            return false;
        }
        if (!InRange(size_, eh->e_shoff, static_cast<size_t>(eh->e_shnum) * sizeof(Elf64_Shdr)) ||
            eh->e_shstrndx >= eh->e_shnum) {
            fv_log("S1: libart section header 越界");
            return false;
        }
        const auto *sections = reinterpret_cast<const Elf64_Shdr *>(data_ + eh->e_shoff);
        const Elf64_Shdr &shstr = sections[eh->e_shstrndx];
        const char *shstrtab = nullptr;
        if (InRange(size_, shstr.sh_offset, shstr.sh_size)) {
            shstrtab = reinterpret_cast<const char *>(data_ + shstr.sh_offset);
        }
        const uint8_t *debugdata = nullptr;
        size_t debugdata_size = 0;
        for (int i = 0; i < eh->e_shnum; ++i) {
            const Elf64_Shdr &sh = sections[i];
            if (sh.sh_type == SHT_SYMTAB) symtab_count_ += sh.sh_size / sizeof(Elf64_Sym);
            if (sh.sh_type == SHT_DYNSYM) dynsym_count_ += sh.sh_size / sizeof(Elf64_Sym);
            if (shstrtab != nullptr && sh.sh_name < shstr.sh_size &&
                strcmp(shstrtab + sh.sh_name, ".gnu_debugdata") == 0 &&
                InRange(size_, sh.sh_offset, sh.sh_size)) {
                debugdata = data_ + sh.sh_offset;
                debugdata_size = sh.sh_size;
            }
        }
        fv_log("S1: libart size=%zu symtab=%zu dynsym=%zu debugdata=%zu", size_, symtab_count_,
               dynsym_count_, debugdata_size);

        if (debugdata != nullptr && debugdata_size > 0) {
            if (LoadMiniDebug(debugdata, debugdata_size)) {
                fv_log("S1: .gnu_debugdata 就绪: mini ELF %zu 字节, symtab=%zu",
                       debug_elf_.size(), mini_symtab_count_);
            } else {
                fv_log("S1: .gnu_debugdata 解析失败（继续用 dynsym）");
            }
        }
        return true;
    }

    void *Resolve(std::string_view name) {
        exact_q_.fetch_add(1, std::memory_order_relaxed);
        void *r = ResolveImpl(name, false);
        if (r != nullptr) {
            exact_hit_.fetch_add(1, std::memory_order_relaxed);
        } else {
            RecordMiss(name, false);
        }
        return r;
    }

    void *ResolvePrefix(std::string_view prefix) {
        prefix_q_.fetch_add(1, std::memory_order_relaxed);
        void *r = ResolveImpl(prefix, true);
        if (r != nullptr) {
            prefix_hit_.fetch_add(1, std::memory_order_relaxed);
        } else {
            RecordMiss(prefix, true);
        }
        return r;
    }

    void LogStats() const {
        fv_log("S1: 符号解析 exact %u/%u, prefix %u/%u | debugdata 命中 %u",
               exact_hit_.load(), exact_q_.load(), prefix_hit_.load(), prefix_q_.load(),
               debug_hit_.load());
        std::lock_guard<std::mutex> lk(miss_mu_);
        for (const auto &m : missed_) {
            fv_log("S1: 未解析符号[%s] %s", m.second ? "prefix" : "exact", m.first.c_str());
        }
        if (missed_.size() < miss_total_) {
            fv_log("S1: 另有 %zu 个缺失符号未列出", miss_total_ - missed_.size());
        }
    }

private:
    bool LoadMiniDebug(const uint8_t *xz_data, size_t xz_size) {
        std::vector<uint8_t> elf;
        if (!XzDecompress(xz_data, xz_size, elf)) return false;
        {
            char hex[96];
            size_t n = elf.size() < 24 ? elf.size() : 24;
            size_t p = 0;
            for (size_t i = 0; i < n && p + 4 < sizeof(hex); ++i) {
                p += static_cast<size_t>(snprintf(hex + p, sizeof(hex) - p, "%02x ", elf[i]));
            }
            hex[p] = '\0';
            fv_log("S1: xz 解压输出 %zu 字节, 头: %s", elf.size(), hex);
        }
        if (elf.size() < sizeof(Elf64_Ehdr)) {
            fv_log("S1: mini ELF 过小 (%zu)", elf.size());
            return false;
        }
        const auto *eh = reinterpret_cast<const Elf64_Ehdr *>(elf.data());
        if (memcmp(eh->e_ident, ELFMAG, SELFMAG) != 0) {
            fv_log("S1: mini ELF 魔数非法 (%02x %02x %02x %02x)", eh->e_ident[0],
                   eh->e_ident[1], eh->e_ident[2], eh->e_ident[3]);
            return false;
        }
        if (eh->e_ident[EI_CLASS] != ELFCLASS64) {
            fv_log("S1: mini ELF class=%u (期望 2)", static_cast<unsigned>(eh->e_ident[EI_CLASS]));
            return false;
        }
        if (!InRange(elf.size(), eh->e_shoff,
                     static_cast<size_t>(eh->e_shnum) * sizeof(Elf64_Shdr))) {
            fv_log("S1: mini ELF section header 越界");
            return false;
        }
        const auto *sections = reinterpret_cast<const Elf64_Shdr *>(elf.data() + eh->e_shoff);
        size_t syms = 0;
        for (int i = 0; i < eh->e_shnum; ++i) {
            if (sections[i].sh_type == SHT_SYMTAB) syms += sections[i].sh_size / sizeof(Elf64_Sym);
        }
        if (syms == 0) {
            fv_log("S1: mini ELF 无 symtab");
            return false;
        }
        mini_symtab_count_ = syms;
        debug_elf_ = std::move(elf);
        return true;
    }

    void RecordMiss(std::string_view name, bool prefix) {
        std::lock_guard<std::mutex> lk(miss_mu_);
        ++miss_total_;
        if (missed_.size() < 32) {
            missed_.emplace_back(std::string(name), prefix);
        }
    }

    static void *ResolveInElf(const uint8_t *elf, size_t elf_size, std::string_view needle,
                              bool prefix, uintptr_t bias) {
        if (elf == nullptr || elf_size < sizeof(Elf64_Ehdr) || bias == 0) return nullptr;
        const auto *eh = reinterpret_cast<const Elf64_Ehdr *>(elf);
        if (memcmp(eh->e_ident, ELFMAG, SELFMAG) != 0 || eh->e_ident[EI_CLASS] != ELFCLASS64) {
            return nullptr;
        }
        if (!InRange(elf_size, eh->e_shoff,
                     static_cast<size_t>(eh->e_shnum) * sizeof(Elf64_Shdr))) {
            return nullptr;
        }
        const auto *sections = reinterpret_cast<const Elf64_Shdr *>(elf + eh->e_shoff);

        for (int pass = 0; pass < 2; ++pass) {
            const uint32_t wanted = pass == 0 ? SHT_SYMTAB : SHT_DYNSYM;
            for (int i = 0; i < eh->e_shnum; ++i) {
                const Elf64_Shdr &sh = sections[i];
                if (sh.sh_type != wanted || sh.sh_entsize != sizeof(Elf64_Sym)) continue;
                if (!InRange(elf_size, sh.sh_offset, sh.sh_size) || sh.sh_link >= eh->e_shnum)
                    continue;
                const Elf64_Shdr &str_sh = sections[sh.sh_link];
                if (!InRange(elf_size, str_sh.sh_offset, str_sh.sh_size)) continue;

                const auto *syms = reinterpret_cast<const Elf64_Sym *>(elf + sh.sh_offset);
                const char *strtab = reinterpret_cast<const char *>(elf + str_sh.sh_offset);
                const size_t str_size = str_sh.sh_size;
                const size_t count = sh.sh_size / sizeof(Elf64_Sym);

                for (size_t j = 0; j < count; ++j) {
                    const Elf64_Sym &sym = syms[j];
                    if (sym.st_shndx == SHN_UNDEF || sym.st_value == 0 || sym.st_name >= str_size)
                        continue;
                    const unsigned type = ELF64_ST_TYPE(sym.st_info);
                    if (type == STT_SECTION || type == STT_FILE) continue;
                    const char *sym_name = strtab + sym.st_name;
                    const size_t max_len = str_size - sym.st_name;
                    if (memchr(sym_name, '\0', max_len) == nullptr) continue;
                    bool match;
                    if (prefix) {
                        match = strncmp(sym_name, needle.data(), needle.size()) == 0;
                    } else {
                        match = strlen(sym_name) == needle.size() &&
                                memcmp(sym_name, needle.data(), needle.size()) == 0;
                    }
                    if (match) {
                        return reinterpret_cast<void *>(bias + sym.st_value);
                    }
                }
            }
        }
        return nullptr;
    }

    void *ResolveImpl(std::string_view needle, bool prefix) const {
        void *r = ResolveInElf(data_, size_, needle, prefix, bias_);
        if (r != nullptr) return r;
        if (!debug_elf_.empty()) {
            r = ResolveInElf(debug_elf_.data(), debug_elf_.size(), needle, prefix, bias_);
            if (r != nullptr) {
                debug_hit_.fetch_add(1, std::memory_order_relaxed);
                fv_log("S1: [debugdata 命中] %.*s -> %p", static_cast<int>(needle.size()),
                       needle.data(), r);
            }
        }
        return r;
    }

    const uint8_t *data_ = nullptr;
    size_t size_ = 0;
    uintptr_t bias_ = 0;
    std::string path_;
    size_t symtab_count_ = 0;
    size_t dynsym_count_ = 0;
    std::vector<uint8_t> debug_elf_;
    size_t mini_symtab_count_ = 0;
    std::atomic<uint32_t> exact_q_{0}, exact_hit_{0}, prefix_q_{0}, prefix_hit_{0};
    mutable std::atomic<uint32_t> debug_hit_{0};
    mutable std::mutex miss_mu_;
    std::vector<std::pair<std::string, bool>> missed_;
    size_t miss_total_ = 0;
};

std::mutex g_hook_mu;
std::unordered_map<void *, void *> g_hook_stubs;  // 原函数地址 -> shadowhook stub
std::atomic<int> g_hook_ok{0};
std::atomic<int> g_hook_fail{0};
std::atomic<int> g_unhook_ok{0};
std::atomic<int> g_unhook_fail{0};

struct InitArgs {
    JavaVM *vm;
};

/* ---------------- S2：Java Hook e0.b.d(f0.e, int, int) ---------------- */

jobject g_s2_hooker_obj = nullptr;
jobject g_s2_backup = nullptr;

void S2LogException(JNIEnv *env, const char *where) {
    if (!env->ExceptionCheck()) return;
    jthrowable t = env->ExceptionOccurred();
    env->ExceptionClear();
    if (t == nullptr) return;
    jclass tc = env->FindClass("java/lang/Throwable");
    jmethodID ts = tc != nullptr ? env->GetMethodID(tc, "toString", "()Ljava/lang/String;") : nullptr;
    const char *cs = nullptr;
    jstring js = nullptr;
    if (ts != nullptr) {
        js = static_cast<jstring>(env->CallObjectMethod(t, ts));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            js = nullptr;
        }
    }
    if (js != nullptr) {
        cs = env->GetStringUTFChars(js, nullptr);
    }
    fv_log("S2: JNI 异常 @%s: %s", where, cs != nullptr ? cs : "(无描述)");
    if (cs != nullptr) env->ReleaseStringUTFChars(js, cs);
    if (js != nullptr) env->DeleteLocalRef(js);
    env->DeleteLocalRef(t);
}

/* fv.Hooker 的 private static native void log(String) 实现 */
void S2HookerLog(JNIEnv *env, jclass, jstring jmsg) {
    if (jmsg == nullptr) return;
    const char *msg = env->GetStringUTFChars(jmsg, nullptr);
    if (msg != nullptr) {
        fv_log("S2: %s", msg);
        env->ReleaseStringUTFChars(jmsg, msg);
    }
}

/* fv.Hooker 的 private static native String scriptPath() 实现：<dir>/fv_hook.js */
jstring S2HookerScriptPath(JNIEnv *env, jclass) {
    char path[700];
    snprintf(path, sizeof(path), "%s/fv_hook.js", fv_get_dir());
    return env->NewStringUTF(path);
}

/* JNI_OnLoad 所在线程的 context ClassLoader（兜底用，不做轮询） */
jobject g_ctx_loader = nullptr;

/* 单次尝试拿 app ClassLoader：ActivityThread.currentApplication()，失败退回捕获的 context loader */
jobject GetAppClassLoaderOnce(JNIEnv *env) {
    jclass at = env->FindClass("android/app/ActivityThread");
    if (!env->ExceptionCheck() && at != nullptr) {
        jmethodID curMid = env->GetStaticMethodID(at, "currentActivityThread",
                                                  "()Landroid/app/ActivityThread;");
        jmethodID appMid = env->GetMethodID(at, "getApplication", "()Landroid/app/Application;");
        jclass ctx = env->FindClass("android/content/Context");
        jmethodID clMid = ctx != nullptr ? env->GetMethodID(ctx, "getClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
        if (!env->ExceptionCheck() && curMid != nullptr && appMid != nullptr && clMid != nullptr) {
            jobject atObj = env->CallStaticObjectMethod(at, curMid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                atObj = nullptr;
            }
            jobject app = atObj != nullptr ? env->CallObjectMethod(atObj, appMid) : nullptr;
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                app = nullptr;
            }
            jobject cl = app != nullptr ? env->CallObjectMethod(app, clMid) : nullptr;
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                cl = nullptr;
            }
            if (app != nullptr) env->DeleteLocalRef(app);
            if (atObj != nullptr) env->DeleteLocalRef(atObj);
            if (cl != nullptr) {
                fv_log("S2: 从 ActivityThread 拿到 app ClassLoader");
                return cl;
            }
        } else {
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    } else {
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    if (g_ctx_loader != nullptr) {
        fv_log("S2: ActivityThread 未就绪，退回 JNI_OnLoad 线程的 context ClassLoader");
        return env->NewLocalRef(g_ctx_loader);
    }
    fv_log("S2: 单次尝试未拿到 app ClassLoader（不轮询，放弃 hook）");
    return nullptr;
}

/* 读外置 dex（只读一次）：校验 de/x 头并返回 malloc 的缓冲（失败返回 nullptr） */
void *ReadExternalDex(size_t *out_size) {
    char path[700];
    snprintf(path, sizeof(path), "%s/fv_hooker.dex", fv_get_dir());
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        fv_log("S2: 打开外置 dex 失败: %s | errno=%d (%s)", path, errno, strerror(errno));
        return nullptr;
    }
    struct stat st {};
    if (fstat(fd, &st) != 0 || st.st_size < 112) {
        fv_log("S2: 外置 dex 文件过小或 stat 失败: %s | size=%ld", path, (long)st.st_size);
        close(fd);
        return nullptr;
    }
    size_t size = static_cast<size_t>(st.st_size);
    if (size > (16u << 20)) {
        fv_log("S2: 外置 dex 过大（%zu 字节 > 16MB），放弃", size);
        close(fd);
        return nullptr;
    }
    void *buf = std::malloc(size);
    if (buf == nullptr) {
        fv_log("S2: malloc %zu 字节失败", size);
        close(fd);
        return nullptr;
    }
    size_t got = 0;
    while (got < size) {
        ssize_t r = read(fd, static_cast<uint8_t *>(buf) + got, size - got);
        if (r > 0) {
            got += static_cast<size_t>(r);
        } else if (r < 0 && errno == EINTR) {
            continue;
        } else {
            break;
        }
    }
    close(fd);
    if (got != size) {
        fv_log("S2: 读外置 dex 不完整（%zu/%zu）", got, size);
        std::free(buf);
        return nullptr;
    }

    const auto *h = static_cast<const uint8_t *>(buf);
    uint32_t file_size = uint32_t(h[32]) | (uint32_t(h[33]) << 8) | (uint32_t(h[34]) << 16) |
                         (uint32_t(h[35]) << 24);
    uint32_t header_size = uint32_t(h[36]) | (uint32_t(h[37]) << 8) | (uint32_t(h[38]) << 16) |
                           (uint32_t(h[39]) << 24);
    uint32_t endian_tag = uint32_t(h[40]) | (uint32_t(h[41]) << 8) | (uint32_t(h[42]) << 16) |
                          (uint32_t(h[43]) << 24);
    if (std::memcmp(h, "dex\n", 4) != 0) {
        fv_log("S2: 外置 dex 魔数非法（非 dex 文件）");
        std::free(buf);
        return nullptr;
    }
    if (file_size != size || header_size < 0x70 || header_size > size) {
        fv_log("S2: 外置 dex 头字段不一致（file_size=%u, header_size=%u, actual=%zu）", file_size,
               header_size, size);
        std::free(buf);
        return nullptr;
    }
    if (endian_tag != 0x12345678u) {
        fv_log("S2: 外置 dex endian_tag 非法: 0x%x", endian_tag);
        std::free(buf);
        return nullptr;
    }
    fv_log("S2: 外置 dex: %s | %zu 字节 | dex 版本 %c%c%c 校验通过", path, size,
           (char)h[4], (char)h[5], (char)h[6]);
    *out_size = size;
    return buf;
}

jclass LoadNamedClass(JNIEnv *env, jobject loader, jmethodID loadClassMid, const char *name) {
    jstring jn = env->NewStringUTF(name);
    if (jn == nullptr) return nullptr;
    jobject c = env->CallObjectMethod(loader, loadClassMid, jn);
    env->DeleteLocalRef(jn);
    if (env->ExceptionCheck()) {
        S2LogException(env, name);
        return nullptr;
    }
    if (c == nullptr) {
        fv_log("S2: loadClass(\"%s\") 返回 null", name);
        return nullptr;
    }
    fv_log("S2: 已加载类 %s -> %p", name, c);
    return static_cast<jclass>(c);
}

void DumpDeclaredMethods(JNIEnv *env, jclass cls, const char *clsName) {
    jclass classCls = env->FindClass("java/lang/Class");
    jclass objCls = env->FindClass("java/lang/Object");
    jmethodID gdmArr = env->GetMethodID(classCls, "getDeclaredMethods",
                                        "()[Ljava/lang/reflect/Method;");
    jmethodID toStr = env->GetMethodID(objCls, "toString", "()Ljava/lang/String;");
    if (env->ExceptionCheck() || gdmArr == nullptr || toStr == nullptr) {
        S2LogException(env, "DumpDeclaredMethods 准备");
        return;
    }
    jobjectArray arr = static_cast<jobjectArray>(env->CallObjectMethod(cls, gdmArr));
    if (env->ExceptionCheck() || arr == nullptr) {
        S2LogException(env, "getDeclaredMethods");
        return;
    }
    jsize n = env->GetArrayLength(arr);
    fv_log("S2: %s 声明方法共 %d 个（最多列 64 个）", clsName, static_cast<int>(n));
    for (jsize i = 0; i < n && i < 64; ++i) {
        jobject m = env->GetObjectArrayElement(arr, i);
        if (m == nullptr) continue;
        jstring s = static_cast<jstring>(env->CallObjectMethod(m, toStr));
        if (!env->ExceptionCheck() && s != nullptr) {
            const char *cs = env->GetStringUTFChars(s, nullptr);
            if (cs != nullptr) {
                fv_log("S2:   %s", cs);
                env->ReleaseStringUTFChars(s, cs);
            }
        } else {
            S2LogException(env, "method.toString");
        }
        if (s != nullptr) env->DeleteLocalRef(s);
        env->DeleteLocalRef(m);
    }
}

bool InstallFixHook(JNIEnv *env) {
    jobject loader = GetAppClassLoaderOnce(env);
    if (loader == nullptr) return false;

    jclass classCls = env->FindClass("java/lang/Class");
    jclass methodCls = env->FindClass("java/lang/reflect/Method");
    jclass clCls = env->FindClass("java/lang/ClassLoader");
    if (env->ExceptionCheck() || classCls == nullptr || methodCls == nullptr || clCls == nullptr) {
        S2LogException(env, "FindClass 基础类");
        return false;
    }
    jmethodID loadClassMid = env->GetMethodID(clCls, "loadClass",
                                              "(Ljava/lang/String;)Ljava/lang/Class;");
    jmethodID gdmMid = env->GetMethodID(classCls, "getDeclaredMethod",
                                        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;");
    jmethodID setAccMid = env->GetMethodID(methodCls, "setAccessible", "(Z)V");
    if (env->ExceptionCheck() || loadClassMid == nullptr || gdmMid == nullptr ||
        setAccMid == nullptr) {
        S2LogException(env, "GetMethodID Class/Method");
        return false;
    }

    jclass e0b = LoadNamedClass(env, loader, loadClassMid, "e0.b");
    jclass f0e = LoadNamedClass(env, loader, loadClassMid, "f0.e");
    jclass f0c = LoadNamedClass(env, loader, loadClassMid, "f0.c");
    if (e0b == nullptr || f0e == nullptr || f0c == nullptr) {
        fv_log("S2: 目标类加载失败，无法 hook");
        return false;
    }

    jclass intCls = env->FindClass("java/lang/Integer");
    jfieldID typeFid = env->GetStaticFieldID(intCls, "TYPE", "Ljava/lang/Class;");
    jobject intType = typeFid != nullptr ? env->GetStaticObjectField(intCls, typeFid) : nullptr;
    if (env->ExceptionCheck() || intType == nullptr) {
        S2LogException(env, "Integer.TYPE");
        return false;
    }

    jobjectArray ptypes = env->NewObjectArray(3, classCls, nullptr);
    env->SetObjectArrayElement(ptypes, 0, f0e);
    env->SetObjectArrayElement(ptypes, 1, intType);
    env->SetObjectArrayElement(ptypes, 2, intType);

    jstring dName = env->NewStringUTF("d");
    jobject target = env->CallObjectMethod(e0b, gdmMid, dName, ptypes);
    env->DeleteLocalRef(dName);
    if (env->ExceptionCheck() || target == nullptr) {
        S2LogException(env, "getDeclaredMethod e0.b.d(f0.e,int,int)");
        DumpDeclaredMethods(env, e0b, "e0.b");
        return false;
    }
    fv_log("S2: 找到目标方法 e0.b.d(f0.e,int,int) -> %p", target);

    env->CallVoidMethod(target, setAccMid, JNI_TRUE);
    if (env->ExceptionCheck()) {
        S2LogException(env, "target.setAccessible");
        return false;
    }

    // 内嵌 dex -> InMemoryDexClassLoader（parent 用 app ClassLoader）
    jclass inmemCls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    if (env->ExceptionCheck() || inmemCls == nullptr) {
        S2LogException(env, "FindClass InMemoryDexClassLoader");
        return false;
    }
    jmethodID inmemCtor = env->GetMethodID(inmemCls, "<init>",
                                           "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    if (env->ExceptionCheck() || inmemCtor == nullptr) {
        S2LogException(env, "InMemoryDexClassLoader.<init>");
        return false;
    }

    size_t dexSize = 0;
    void *dexCopy = ReadExternalDex(&dexSize);
    if (dexCopy == nullptr) {
        fv_log("S2: 外置 dex 不可用，放弃 hook");
        return false;
    }
    jobject bb = env->NewDirectByteBuffer(dexCopy, static_cast<jlong>(dexSize));
    if (env->ExceptionCheck() || bb == nullptr) {
        S2LogException(env, "NewDirectByteBuffer");
        std::free(dexCopy);
        return false;
    }
    jobject dexLoader = env->NewObject(inmemCls, inmemCtor, bb, loader);
    if (env->ExceptionCheck() || dexLoader == nullptr) {
        S2LogException(env, "new InMemoryDexClassLoader");
        return false;
    }
    fv_log("S2: 外置 dex（%zu 字节）载入器就绪 -> %p", dexSize, dexLoader);

    jclass hookerCls = LoadNamedClass(env, dexLoader, loadClassMid, "fv.Hooker");
    if (hookerCls == nullptr) return false;

    JNINativeMethod nms[2]{};
    nms[0].name = const_cast<char *>("log");
    nms[0].signature = const_cast<char *>("(Ljava/lang/String;)V");
    nms[0].fnPtr = reinterpret_cast<void *>(&S2HookerLog);
    nms[1].name = const_cast<char *>("scriptPath");
    nms[1].signature = const_cast<char *>("()Ljava/lang/String;");
    nms[1].fnPtr = reinterpret_cast<void *>(&S2HookerScriptPath);
    if (env->RegisterNatives(hookerCls, nms, 2) != 0) {
        S2LogException(env, "RegisterNatives fv.Hooker.log/scriptPath");
        return false;
    }

    jmethodID hCtor = env->GetMethodID(hookerCls, "<init>", "(Ljava/lang/Class;)V");
    jmethodID cbMid =
        env->GetMethodID(hookerCls, "callback", "([Ljava/lang/Object;)Ljava/lang/Object;");
    jmethodID setBackupMid =
        env->GetMethodID(hookerCls, "setBackup", "(Ljava/lang/reflect/Method;)V");
    jmethodID prepareMid = env->GetMethodID(hookerCls, "prepare", "()Z");
    if (env->ExceptionCheck() || hCtor == nullptr || cbMid == nullptr || setBackupMid == nullptr ||
        prepareMid == nullptr) {
        S2LogException(env, "fv.Hooker 方法查找");
        return false;
    }

    jobject hookerObj = env->NewObject(hookerCls, hCtor, f0c);
    if (env->ExceptionCheck() || hookerObj == nullptr) {
        S2LogException(env, "new fv.Hooker");
        return false;
    }
    jobject cbMethod = env->ToReflectedMethod(hookerCls, cbMid, JNI_FALSE);
    if (env->ExceptionCheck() || cbMethod == nullptr) {
        S2LogException(env, "ToReflectedMethod callback");
        return false;
    }

    // 一次性读取并编译 files/fv_hook.js；脚本不可用时连 hook 都不安装。
    jboolean prepared = env->CallBooleanMethod(hookerObj, prepareMid);
    if (env->ExceptionCheck() || prepared != JNI_TRUE) {
        if (env->ExceptionCheck()) S2LogException(env, "fv.Hooker.prepare");
        fv_log("S2: 脚本未就绪，放弃安装 hook");
        return false;
    }

    fv_log("S2: 调用 lsplant::Hook(e0.b.d, hooker, callback) ...");
    jobject backup = lsplant::Hook(env, target, hookerObj, cbMethod);
    if (env->ExceptionCheck()) S2LogException(env, "lsplant::Hook");
    if (backup == nullptr) {
        fv_log("S2: lsplant::Hook 失败（返回 null）");
        return false;
    }

    env->CallVoidMethod(hookerObj, setBackupMid, backup);
    if (env->ExceptionCheck()) {
        S2LogException(env, "hooker.setBackup");
        return false;
    }

    g_s2_hooker_obj = env->NewGlobalRef(hookerObj);
    g_s2_backup = env->NewGlobalRef(backup);
    fv_log("S2: hook 安装成功！e0.b.d backup=%p", backup);
    return true;
}


void *InitThread(void *arg) {
    auto *args = static_cast<InitArgs *>(arg);
    JavaVM *vm = args->vm;
    delete args;

    JNIEnv *env = nullptr;
    if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
        fv_log("S1: AttachCurrentThread 失败");
        return nullptr;
    }
    fv_log("S1: 后台线程启动 pid=%d", static_cast<int>(getpid()));

    int sh_rc = shadowhook_init(SHADOWHOOK_MODE_UNIQUE, true);
    int sh_err = shadowhook_get_init_errno();
    fv_log("S1: shadowhook %s init -> %d (errno=%d %s)", shadowhook_get_version(), sh_rc,
           sh_err, shadowhook_to_errmsg(sh_err));
    if (sh_rc != 0) {
        fv_log("S1: shadowhook 初始化失败，终止");
        vm->DetachCurrentThread();
        return nullptr;
    }

    // 故意不释放：Lambda 里捕获的是该指针，需在整个进程生命周期有效。
    auto *art = new ArtSymbols();
    if (!art->Open()) {
        fv_log("S1: libart 符号表不可用，终止");
        vm->DetachCurrentThread();
        return nullptr;
    }

    lsplant::InitInfo info{
        .inline_hooker =
            [](void *target, void *hooker) -> void * {
                void *backup = nullptr;
                void *stub = shadowhook_hook_sym_addr(target, hooker, &backup);
                if (stub == nullptr) {
                    int e = shadowhook_get_errno();
                    fv_log("S1: hook %p 失败 errno=%d (%s)", target, e, shadowhook_to_errmsg(e));
                    g_hook_fail.fetch_add(1, std::memory_order_relaxed);
                    return nullptr;
                }
                {
                    std::lock_guard<std::mutex> lk(g_hook_mu);
                    g_hook_stubs[target] = stub;
                }
                g_hook_ok.fetch_add(1, std::memory_order_relaxed);
                return backup;
            },
        .inline_unhooker =
            [](void *func) -> bool {
                void *stub = nullptr;
                {
                    std::lock_guard<std::mutex> lk(g_hook_mu);
                    auto it = g_hook_stubs.find(func);
                    if (it == g_hook_stubs.end()) {
                        fv_log("S1: unhook 未知目标 %p", func);
                        g_unhook_fail.fetch_add(1, std::memory_order_relaxed);
                        return false;
                    }
                    stub = it->second;
                    g_hook_stubs.erase(it);
                }
                int r = shadowhook_unhook(stub);
                if (r != 0) {
                    fv_log("S1: shadowhook_unhook(%p) 失败 errno=%d (%s)", stub, r,
                           shadowhook_to_errmsg(r));
                    g_unhook_fail.fetch_add(1, std::memory_order_relaxed);
                    return false;
                }
                g_unhook_ok.fetch_add(1, std::memory_order_relaxed);
                return true;
            },
        .art_symbol_resolver =
            [art](std::string_view name) -> void * { return art->Resolve(name); },
        .art_symbol_prefix_resolver =
            [art](std::string_view prefix) -> void * { return art->ResolvePrefix(prefix); },
        .generated_class_name = "FVHook_",
        .generated_source_name = "FV",
    };

    bool ok = lsplant::Init(env, info);
    fv_log("S1: lsplant::Init -> %s", ok ? "成功" : "失败");
    fv_log("S1: hook 成功=%d 失败=%d | unhook 成功=%d 失败=%d",
           g_hook_ok.load(), g_hook_fail.load(), g_unhook_ok.load(), g_unhook_fail.load());
    art->LogStats();
    bool hooked = false;
    if (ok) {
        hooked = InstallFixHook(env);
    }
    fv_log("S2: 最终结果 -> %s",
           !ok ? "lsplant::Init 失败"
               : (hooked ? "e0.b.d hook 已安装" : "Init 成功但 hook 未装上（见上方 S2 日志）"));

    vm->DetachCurrentThread();
    return nullptr;
}

}  // namespace

extern "C" void fv_lsplant_start(JavaVM *vm) {
    // so 载入线程（通常是主线程）的 context ClassLoader：只捕获一次，不轮询。
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK && env != nullptr) {
        jclass threadCls = env->FindClass("java/lang/Thread");
        if (!env->ExceptionCheck() && threadCls != nullptr) {
            jmethodID curMid = env->GetStaticMethodID(threadCls, "currentThread", "()Ljava/lang/Thread;");
            jmethodID ctxMid = env->GetMethodID(threadCls, "getContextClassLoader",
                                                "()Ljava/lang/ClassLoader;");
            if (!env->ExceptionCheck() && curMid != nullptr && ctxMid != nullptr) {
                jobject t = env->CallStaticObjectMethod(threadCls, curMid);
                if (!env->ExceptionCheck() && t != nullptr) {
                    jobject cl = env->CallObjectMethod(t, ctxMid);
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        cl = nullptr;
                    }
                    if (cl != nullptr) {
                        g_ctx_loader = env->NewGlobalRef(cl);
                        env->DeleteLocalRef(cl);
                    }
                    env->DeleteLocalRef(t);
                } else if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
            } else if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        } else if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }
    auto *args = new InitArgs{vm};
    pthread_t tid;
    if (pthread_create(&tid, nullptr, InitThread, args) == 0) {
        pthread_detach(tid);
    } else {
        fv_log("S1: pthread_create 失败");
        delete args;
    }
}
