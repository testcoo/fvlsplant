#!/usr/bin/env bash
# 编译 S1 版 liburldb.so + libshadowhook_nothing.so（arm64-v8a, Android 8+）
#   S0 25 个 JNI 跳板转发 + LSPlant master(静态) + ShadowHook main(静态)，
#   后台只做 lsplant::Init，不执行任何 Hook。
#   ShadowHook 初始化需要同目录的 libshadowhook_nothing.so（soinfo 布局扫描）。
#
# 需要环境变量：
#   NDK          NDK 根目录（如 /usr/local/lib/android/sdk/ndk/30.0.16248370）
#   cmake/ninja  在 PATH 中（CMake >= 3.28，推荐 4.0.3）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/dist"
WORK="$ROOT/build/s1"
BUILD_DIR="$WORK/build"
mkdir -p "$OUT" "$WORK"

: "${NDK:?需要设置 NDK 环境变量}"
command -v cmake >/dev/null || { echo "FATAL: 找不到 cmake"; exit 2; }
command -v ninja >/dev/null || { echo "FATAL: 找不到 ninja"; exit 2; }
command -v git >/dev/null || { echo "FATAL: 找不到 git"; exit 2; }
command -v curl >/dev/null || { echo "FATAL: 找不到 curl"; exit 2; }

TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$TC/llvm-strip" ] || { echo "FATAL: 找不到 NDK 工具链: $TC"; exit 2; }

echo "== 工具版本 =="
cmake --version | head -n 1
ninja --version
"$TC/clang++" --version | head -n 1
python3 --version

LSPLANT_SHA="afa900775f9d3a39970b0d6b7c7d4202ded61042"
SHADOWHOOK_SHA="5a3721710b088435369fd79a2bb8f5b32df82dcd"
XZEMBED_SHA="52f2742ffcc8e19ad8fed94c03b8b16337b28bd0"
LIBCXX_VERSION="30.0.16248370"
LIBCXX_URL="https://repo1.maven.org/maven2/org/lsposed/libcxx/libcxx-full/${LIBCXX_VERSION}/libcxx-full-${LIBCXX_VERSION}.aar"

echo "== 1. 获取 LSPlant 源码 ($LSPLANT_SHA) =="
rm -rf "$WORK/LSPlant"
git clone -q https://github.com/LSPosed/LSPlant.git "$WORK/LSPlant"
git -C "$WORK/LSPlant" checkout -q "$LSPLANT_SHA"
git -C "$WORK/LSPlant" submodule update --init --recursive -q
echo "  LSPlant:     $(git -C "$WORK/LSPlant" rev-parse --short HEAD)"
echo "  DexBuilder:  $(git -C "$WORK/LSPlant/lsplant/src/main/jni/external/dex_builder" rev-parse --short HEAD)"
ls "$WORK/LSPlant/lsplant/src/main/jni/external/dex_builder/external/parallel_hashmap" | head -n 3

echo "== 2. 获取 ShadowHook 源码 ($SHADOWHOOK_SHA) =="
rm -rf "$WORK/android-inline-hook"
git init -q "$WORK/android-inline-hook"
git -C "$WORK/android-inline-hook" remote add origin https://github.com/bytedance/android-inline-hook.git
git -C "$WORK/android-inline-hook" fetch -q --depth 1 origin "$SHADOWHOOK_SHA"
git -C "$WORK/android-inline-hook" checkout -q FETCH_HEAD
echo "  ShadowHook:  $(git -C "$WORK/android-inline-hook" rev-parse --short HEAD)"

echo "== 2.5 patch ShadowHook（日志接入 fvso.log；nothing lib 改同目录绝对路径）=="
python3 "$ROOT/ci/patch_shadowhook.py" "$WORK/android-inline-hook"

echo "== 2.6 获取 xz-embedded 源码 ($XZEMBED_SHA)（解压 libart .gnu_debugdata）=="
rm -rf "$WORK/xz-embedded"
git init -q "$WORK/xz-embedded"
git -C "$WORK/xz-embedded" remote add origin https://github.com/tukaani-project/xz-embedded.git
git -C "$WORK/xz-embedded" fetch -q --depth 1 origin "$XZEMBED_SHA"
git -C "$WORK/xz-embedded" checkout -q FETCH_HEAD
echo "  xz-embedded: $(git -C "$WORK/xz-embedded" rev-parse --short HEAD)"

echo "== 2.7 生成 hooker dex（javac + d8）=="
R8_VERSION="9.6.2"
R8_JAR="$WORK/r8-${R8_VERSION}.jar"
command -v javac >/dev/null || { echo "FATAL: 找不到 javac"; exit 2; }
javac -version
rm -rf "$WORK/java" "$WORK/gen"
mkdir -p "$WORK/java/classes" "$WORK/java/dex" "$WORK/gen"
javac --release 8 -encoding UTF-8 -d "$WORK/java/classes" "$ROOT/hooks/fv/Hooker.java"
if [ ! -f "$R8_JAR" ]; then
    curl -fsSL "https://maven.google.com/com/android/tools/r8/${R8_VERSION}/r8-${R8_VERSION}.jar" -o "$R8_JAR"
fi
java -cp "$R8_JAR" com.android.tools.r8.D8 --min-api 26 --output "$WORK/java/dex" "$WORK/java/classes/fv/Hooker.class"
ls -l "$WORK/java/dex"
python3 "$ROOT/ci/embed_dex.py" "$WORK/java/dex/classes.dex" "$WORK/gen/fv_dex_gen.h"
head -n 3 "$WORK/gen/fv_dex_gen.h"

echo "== 3. 准备 libcxx prefab ($LIBCXX_VERSION) =="
rm -rf "$WORK/libcxx-root" "$WORK/prefab-cmake"
mkdir -p "$WORK/libcxx-root" "$WORK/prefab-cmake"
if [ ! -f "$WORK/libcxx-${LIBCXX_VERSION}.aar" ]; then
    curl -fsSL "$LIBCXX_URL" -o "$WORK/libcxx-${LIBCXX_VERSION}.aar"
fi
unzip -q "$WORK/libcxx-${LIBCXX_VERSION}.aar" "prefab/*" -d "$WORK/libcxx-root"
CXX_PREFAB_DIR="$WORK/libcxx-root/prefab"
ls "$CXX_PREFAB_DIR/modules/cxx/libs/android.arm64-v8a/"

cat > "$WORK/prefab-cmake/cxxConfig.cmake" <<'EOF'
if(NOT TARGET cxx::cxx)
    add_library(cxx::cxx STATIC IMPORTED GLOBAL)
    set_target_properties(cxx::cxx PROPERTIES
        IMPORTED_LOCATION "${CXX_PREFAB_DIR}/modules/cxx/libs/android.${ANDROID_ABI}/libcxx.a"
        INTERFACE_INCLUDE_DIRECTORIES "${CXX_PREFAB_DIR}/modules/cxx/include")
    include("${CXX_PREFAB_DIR}/modules/cxx/include/prefab/cmake-config.cmake")
endif()
EOF

echo "== 4. CMake 配置 =="
rm -rf "$BUILD_DIR"
cmake -S "$ROOT/ci" -B "$BUILD_DIR" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-26 \
    -DANDROID_STL=none \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_CXX_SCAN_FOR_MODULES=ON \
    -DCXX_PREFAB_DIR="$CXX_PREFAB_DIR" \
    -DLS_PLANT_SRC="$WORK/LSPlant" \
    -DSHADOWHOOK_SRC="$WORK/android-inline-hook" \
    -DXZ_EMBEDDED_SRC="$WORK/xz-embedded" \
    -DFV_GEN_DIR="$WORK/gen" \
    -Dcxx_DIR="$WORK/prefab-cmake"

echo "== 5. 编译 urldb + shadowhook_nothing =="
cmake --build "$BUILD_DIR" --target urldb shadowhook_nothing -j"$(nproc)"

SO="$BUILD_DIR/liburldb.so"
NOTHING="$BUILD_DIR/libshadowhook_nothing.so"
[ -f "$SO" ] || { echo "FATAL: 未生成 $SO"; find "$BUILD_DIR" -name '*.so' | head; exit 3; }
[ -f "$NOTHING" ] || { echo "FATAL: 未生成 $NOTHING"; find "$BUILD_DIR" -name '*.so' | head; exit 3; }
cp -f "$SO" "$OUT/liburldb.so"
cp -f "$NOTHING" "$OUT/libshadowhook_nothing.so"
"$TC/llvm-strip" --strip-unneeded "$OUT/liburldb.so"

echo "== 6. 产物 =="
ls -l "$OUT/liburldb.so" "$OUT/libshadowhook_nothing.so"
sha256sum "$OUT/liburldb.so" "$OUT/libshadowhook_nothing.so"
echo "--- nothing 动态段 ---"
"$TC/llvm-readelf" -d "$OUT/libshadowhook_nothing.so" | grep -E 'NEEDED|SONAME|FLAGS' || true

echo "== 动态段 =="
"$TC/llvm-readelf" -d "$OUT/liburldb.so" | grep -E 'NEEDED|SONAME|FLAGS' || true

echo "== 动态导出统计 =="
EXPORTS="$("$TC/llvm-nm" -D --defined-only "$OUT/liburldb.so")"
echo "$EXPORTS" | sort
N_JAVA="$(echo "$EXPORTS" | grep -c ' [TW] Java_com_fooview_android_keywords_KeywordList_' || true)"
N_ONLOAD="$(echo "$EXPORTS" | grep -c ' [TW] JNI_OnLoad$' || true)"
echo "Java_* 导出: $N_JAVA (期望 25) | JNI_OnLoad: $N_ONLOAD (期望 1)"
[ "$N_JAVA" = "25" ] || { echo "FATAL: JNI 导出数不是 25"; exit 3; }
[ "$N_ONLOAD" = "1" ] || { echo "FATAL: JNI_OnLoad 未导出"; exit 3; }

echo "== 跳板反汇编抽查 =="
"$TC/llvm-objdump" -d --no-show-raw-insn "$OUT/liburldb.so" | grep -A4 -E '<Java_com_fooview_android_keywords_KeywordList_(attachUrlId|getLibVersion)>:' || true

echo "== 文件类型 =="
file "$OUT/liburldb.so" 2>/dev/null || true
echo "BUILD OK"
