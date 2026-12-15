// fv_lsplant.cpp —— S1：静态链接 LSPlant(master) + ShadowHook，仅验证 Init，不做任何 Hook。
//
// 流程（后台线程）：
//   1. shadowhook_init(UNIQUE)
//   2. dl_iterate_phdr 定位 libart.so，读文件解析 .symtab/.dynsym 作为符号解析器
//   3. lsplant::Init(env, info) 并记录结果、hook 次数、符号解析命中/缺失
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
#include <cstring>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include "lsplant.hpp"
#include "shadowhook.h"

extern "C" void fv_log(const char *fmt, ...);

namespace {

bool InRange(size_t size, size_t offset, size_t need) {
    return offset <= size && need <= size - offset;
}

/* 解析磁盘上 libart.so 的符号（.symtab 优先，其次 .dynsym） */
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
        if (!InRange(size_, eh->e_shoff, static_cast<size_t>(eh->e_shnum) * sizeof(Elf64_Shdr))) {
            fv_log("S1: libart section header 越界");
            return false;
        }
        const auto *sections = reinterpret_cast<const Elf64_Shdr *>(data_ + eh->e_shoff);
        for (int i = 0; i < eh->e_shnum; ++i) {
            if (sections[i].sh_type == SHT_SYMTAB) symtab_count_ += sections[i].sh_size / sizeof(Elf64_Sym);
            if (sections[i].sh_type == SHT_DYNSYM) dynsym_count_ += sections[i].sh_size / sizeof(Elf64_Sym);
        }
        fv_log("S1: libart size=%zu symtab=%zu dynsym=%zu", size_, symtab_count_, dynsym_count_);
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
        fv_log("S1: 符号解析 exact %u/%u, prefix %u/%u",
               exact_hit_.load(), exact_q_.load(), prefix_hit_.load(), prefix_q_.load());
        std::lock_guard<std::mutex> lk(miss_mu_);
        for (const auto &m : missed_) {
            fv_log("S1: 未解析符号[%s] %s", m.second ? "prefix" : "exact", m.first.c_str());
        }
        if (missed_.size() < miss_total_) {
            fv_log("S1: 另有 %zu 个缺失符号未列出", miss_total_ - missed_.size());
        }
    }

private:
    void RecordMiss(std::string_view name, bool prefix) {
        std::lock_guard<std::mutex> lk(miss_mu_);
        ++miss_total_;
        if (missed_.size() < 32) {
            missed_.emplace_back(std::string(name), prefix);
        }
    }

    void *ResolveImpl(std::string_view needle, bool prefix) const {
        if (data_ == nullptr || size_ == 0 || bias_ == 0) return nullptr;
        const auto *eh = reinterpret_cast<const Elf64_Ehdr *>(data_);
        const auto *sections = reinterpret_cast<const Elf64_Shdr *>(data_ + eh->e_shoff);

        for (int pass = 0; pass < 2; ++pass) {
            const uint32_t wanted = pass == 0 ? SHT_SYMTAB : SHT_DYNSYM;
            for (int i = 0; i < eh->e_shnum; ++i) {
                const Elf64_Shdr &sh = sections[i];
                if (sh.sh_type != wanted || sh.sh_entsize != sizeof(Elf64_Sym)) continue;
                if (!InRange(size_, sh.sh_offset, sh.sh_size) || sh.sh_link >= eh->e_shnum) continue;
                const Elf64_Shdr &str_sh = sections[sh.sh_link];
                if (!InRange(size_, str_sh.sh_offset, str_sh.sh_size)) continue;

                const auto *syms = reinterpret_cast<const Elf64_Sym *>(data_ + sh.sh_offset);
                const char *strtab = reinterpret_cast<const char *>(data_ + str_sh.sh_offset);
                const size_t str_size = str_sh.sh_size;
                const size_t count = sh.sh_size / sizeof(Elf64_Sym);

                for (size_t j = 0; j < count; ++j) {
                    const Elf64_Sym &sym = syms[j];
                    if (sym.st_shndx == SHN_UNDEF || sym.st_value == 0 || sym.st_name >= str_size) continue;
                    const unsigned type = ELF64_ST_TYPE(sym.st_info);
                    if (type == STT_SECTION || type == STT_FILE) continue;
                    const char *sym_name = strtab + sym.st_name;
                    bool match;
                    if (prefix) {
                        match = strncmp(sym_name, needle.data(), needle.size()) == 0;
                    } else {
                        match = strlen(sym_name) == needle.size() &&
                                memcmp(sym_name, needle.data(), needle.size()) == 0;
                    }
                    if (match) {
                        return reinterpret_cast<void *>(bias_ + sym.st_value);
                    }
                }
            }
        }
        return nullptr;
    }

    const uint8_t *data_ = nullptr;
    size_t size_ = 0;
    uintptr_t bias_ = 0;
    std::string path_;
    size_t symtab_count_ = 0;
    size_t dynsym_count_ = 0;
    std::atomic<uint32_t> exact_q_{0}, exact_hit_{0}, prefix_q_{0}, prefix_hit_{0};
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

    int sh_rc = shadowhook_init(SHADOWHOOK_MODE_UNIQUE, false);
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
    fv_log("S1: %s", ok ? "就绪（本版不执行 Hook）" : "初始化失败（见上方日志）");

    vm->DetachCurrentThread();
    return nullptr;
}

}  // namespace

extern "C" void fv_lsplant_start(JavaVM *vm) {
    auto *args = new InitArgs{vm};
    pthread_t tid;
    if (pthread_create(&tid, nullptr, InitThread, args) == 0) {
        pthread_detach(tid);
    } else {
        fv_log("S1: pthread_create 失败");
        delete args;
    }
}
