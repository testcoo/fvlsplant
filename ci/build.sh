#!/usr/bin/env bash
# 编译 S0 版 liburldb.so（arm64-v8a, Android 8+）
# 需要环境变量 NDK 指向 NDK 根目录（如 /usr/local/lib/android/sdk/ndk/30.0.16248370）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/dist"
mkdir -p "$OUT"

: "${NDK:?需要设置 NDK 环境变量}"

TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$TC/aarch64-linux-android26-clang" ] || { echo "找不到 NDK clang: $TC"; exit 2; }

CC="$TC/aarch64-linux-android26-clang"
STRIP="$TC/llvm-strip"
NM="$TC/llvm-nm"
READELF="$TC/llvm-readelf"

echo "== 编译器 =="
"$CC" --version | head -n 1

echo "== 编译 =="
"$CC" -shared -fPIC -O2 -Wall -Wextra \
    -fvisibility=hidden -fno-asynchronous-unwind-tables -fno-unwind-tables \
    -Wl,--gc-sections \
    -Wl,-z,max-page-size=16384 -Wl,-z,relro -Wl,-z,now \
    -Wl,--version-script="$ROOT/fvshim/exports.map" \
    -o "$OUT/liburldb.so" \
    "$ROOT/fvshim/fv_shim.c" "$ROOT/fvshim/fv_tramp.S" \
    -llog -ldl

"$STRIP" --strip-unneeded "$OUT/liburldb.so"

echo "== 产物 =="
ls -l "$OUT/liburldb.so"
sha256sum "$OUT/liburldb.so"

echo "== 动态段 =="
"$READELF" -d "$OUT/liburldb.so" | grep -E 'NEEDED|SONAME|FLAGS' || true

echo "== JNI 导出统计 =="
N_JAVA=$("$NM" -D --defined-only "$OUT/liburldb.so" | grep -c ' T Java_com_fooview_android_keywords_KeywordList_' || true)
echo "Java_* 导出: $N_JAVA (期望 25)"
[ "$N_JAVA" = "25" ] || { echo "FATAL: JNI 导出数不是 25"; "$NM" -D --defined-only "$OUT/liburldb.so"; exit 3; }

echo "== 全部动态导出 =="
"$NM" -D --defined-only "$OUT/liburldb.so" | sort

echo "== 跳板反汇编抽查（前 2 个函数）=="
"$TC/llvm-objdump" -d --no-show-raw-insn "$OUT/liburldb.so" | grep -A4 -E '<Java_com_fooview_android_keywords_KeywordList_(attachUrlId|getLibVersion)>:' || true

echo "== 文件类型 =="
file "$OUT/liburldb.so" 2>/dev/null || true
echo "BUILD OK"
