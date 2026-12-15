#!/usr/bin/env bash
# L2 通用版（Rhino 1.9.3 + ES6）：编译 liburldb.so + libshadowhook_nothing.so（arm64-v8a, Android 8+）
#   25 个 JNI 跳板转发 + LSPlant master(静态) + ShadowHook main(静态)；
#   不再内嵌 dex，运行时只读外置 files/fv_hooker.dex（Rhino 1.9.3 + fv.Hooker）
#   与外置脚本 files/fv_hook.js（均启动时读取一次；缺失则跳过全部 hook 初始化）。
#   脚本在 onLoad(api) 里用 api.hook(类, 方法, 描述符, handler) 声明要 hook 的目标。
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

echo "== 2.7 生成外置 runner dex（Rhino 1.9.3 + fv.Hooker；不内嵌，仅作为可选产物发布）=="
RHINO_VERSION="1.9.3"
RHINO_JAR="$WORK/rhino-${RHINO_VERSION}.jar"
R8_VERSION="9.6.2"
R8_JAR="$WORK/r8-${R8_VERSION}.jar"
command -v javac >/dev/null || { echo "FATAL: 找不到 javac"; exit 2; }
javac -version
[ -f "$RHINO_JAR" ] || curl -fsSL "https://repo1.maven.org/maven2/org/mozilla/rhino/${RHINO_VERSION}/rhino-${RHINO_VERSION}.jar" -o "$RHINO_JAR"
[ -f "$R8_JAR" ] || curl -fsSL "https://maven.google.com/com/android/tools/r8/${R8_VERSION}/r8-${R8_VERSION}.jar" -o "$R8_JAR"
rm -rf "$WORK/java"
mkdir -p "$WORK/java/classes" "$WORK/java/dex"
# D8 不会打包 jar 里的 .properties；生成同名的 ListResourceBundle 类（内置中英文错误消息），
# 否则 Rhino 报错时会抛 MissingResourceException 把真实错误信息盖掉。
python3 "$ROOT/ci/gen_rhino_messages.py" "$RHINO_JAR" "$WORK/java/gen-src"
mapfile -t GEN_JAVA < <(find "$WORK/java/gen-src" -name '*.java' -print | sort)
echo "  Rhino 消息资源类: ${#GEN_JAVA[@]} 个"
javac --release 8 -encoding UTF-8 -d "$WORK/java/classes" "${GEN_JAVA[@]}"
javac --release 8 -encoding UTF-8 -cp "$RHINO_JAR:$WORK/java/classes" -d "$WORK/java/classes" "$ROOT/hooks/fv/Hooker.java"
SDK_HINT=""
if [ -n "${ANDROID_HOME:-}" ]; then
    SDK_HINT="$ANDROID_HOME"
elif [ -n "${ANDROID_SDK_ROOT:-}" ]; then
    SDK_HINT="$ANDROID_SDK_ROOT"
else
    SDK_HINT="$(cd "$NDK/../.." && pwd)"
fi
ANDROID_JAR="$(ls "$SDK_HINT"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
D8_ARGS=(--min-api 26 --output "$WORK/java/dex")
if [ -n "$ANDROID_JAR" ]; then
    D8_ARGS+=(--lib "$ANDROID_JAR")
    echo "  D8 --lib: $ANDROID_JAR"
else
    echo "  未找到 android.jar，D8 不带 --lib"
fi
mapfile -t CLASS_FILES < <(find "$WORK/java/classes" -name '*.class' -print | sort)
echo "  javac 产物类数: ${#CLASS_FILES[@]}"
java -cp "$R8_JAR" com.android.tools.r8.D8 "${D8_ARGS[@]}" "$RHINO_JAR" "${CLASS_FILES[@]}"
ls -l "$WORK/java/dex"
if [ -f "$WORK/java/dex/classes2.dex" ]; then
    echo "FATAL: Rhino dex 超过单 dex 方法数上限，出现 classes2.dex"
    exit 3
fi
cp "$WORK/java/dex/classes.dex" "$OUT/fv_hooker.dex"
cp "$ROOT/hooks/fv_hook.js" "$OUT/fv_hook.js"
ls -l "$OUT/fv_hooker.dex" "$OUT/fv_hook.js"
FV_DEX="$OUT/fv_hooker.dex" python3 - <<'PY_DEX'
import os, sys
d = open(os.environ["FV_DEX"], "rb").read()
if d[:4] != b"dex\n":
    print("FATAL: fv_hooker.dex 魔数非法"); sys.exit(3)
size = int.from_bytes(d[32:36], "little")
if size != len(d):
    print("FATAL: fv_hooker.dex file_size 不一致", size, len(d)); sys.exit(3)
print("  runner dex:", len(d), "字节, 版本", d[4:7].decode())
PY_DEX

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
