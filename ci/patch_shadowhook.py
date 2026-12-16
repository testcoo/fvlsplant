#!/usr/bin/env python3
"""对 CI 里 clone 下来的 ShadowHook 源码做两处最小 patch。

1. common/sh_log.h：ShadowHook 的 WARN/ERROR 日志转接到 fv_log（写进 files/fvso.log），
   INFO/DEBUG 级底层调试日志（linker:/task:/elf:/island:/a64/switch 等）在编译期直接丢弃，
   不再产生任何运行时开销（占旧日志约 66%）。
2. sh_linker.c：ShadowHook 初始化时会 dlopen("libshadowhook_nothing.so")，
   而 files/ 不在 Android linker 的搜索路径里；改成按本库所在目录拼绝对路径。
"""
import pathlib
import re
import sys

cpp = pathlib.Path(sys.argv[1]) / "shadowhook" / "src" / "main" / "cpp"
log_h = cpp / "common" / "sh_log.h"
linker_c = cpp / "sh_linker.c"

t = log_h.read_text(encoding="utf-8")
if "fv_log" not in t:
    t = t.replace(
        '#define SH_LOG_TAG "shadowhook_tag"',
        '#define SH_LOG_TAG "shadowhook_tag"\nextern void fv_log(const char *fmt, ...);',
    )
    # 编译期丢弃 INFO/DEBUG 调试日志（宏体内变成 (void)0，不产生运行时输出）
    t, dropped = re.subn(
        r"__android_log_print\(\s*ANDROID_LOG_(?:INFO|DEBUG)\s*,\s*SH_LOG_TAG\s*,[^;]*\);",
        "(void)0;",
        t,
    )
    # 只保留 WARN/ERROR 级别并转接到 fv_log
    t, n = re.subn(
        r"__android_log_print\(\s*ANDROID_LOG_(?:WARN|ERROR|FATAL|ASSERT)\s*,\s*SH_LOG_TAG\s*,",
        "fv_log(",
        t,
    )
    print(f"patch sh_log.h: dropped {dropped} INFO/DEBUG call(s), {n} WARN/ERROR call(s) -> fv_log")
    log_h.write_text(t, encoding="utf-8", newline="\n")

t = linker_c.read_text(encoding="utf-8")
old = "void *handle = dlopen(SH_LINKER_SHADOWHOOK_NOTHING_BASE_NAME, RTLD_NOW);"
if "fv_nothing_target" not in t:
    assert old in t, "sh_linker.c: dlopen nothing line not found"
    new = r'''char fv_nothing_path[512];
  Dl_info fv_self_info;
  const char *fv_nothing_target = SH_LINKER_SHADOWHOOK_NOTHING_BASE_NAME;
  if (dladdr((void *)sh_linker_init, &fv_self_info) != 0 && fv_self_info.dli_fname != NULL) {
    const char *fv_slash = strrchr(fv_self_info.dli_fname, '/');
    if (fv_slash != NULL) {
      size_t fv_dir_len = (size_t)(fv_slash - fv_self_info.dli_fname);
      if (fv_dir_len + 1 + strlen(SH_LINKER_SHADOWHOOK_NOTHING_BASE_NAME) + 1 <=
          sizeof(fv_nothing_path)) {
        memcpy(fv_nothing_path, fv_self_info.dli_fname, fv_dir_len);
        fv_nothing_path[fv_dir_len] = '/';
        strcpy(fv_nothing_path + fv_dir_len + 1, SH_LINKER_SHADOWHOOK_NOTHING_BASE_NAME);
        fv_nothing_target = fv_nothing_path;
      }
    }
  }
  SH_LOG_INFO("linker: dlopen nothing lib: %s", fv_nothing_target);
  void *handle = dlopen(fv_nothing_target, RTLD_NOW);'''
    t = t.replace(old, new)
    print("patch sh_linker.c: nothing lib path -> sibling of liburldb.so")
    linker_c.write_text(t, encoding="utf-8", newline="\n")
