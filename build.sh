#!/usr/bin/env bash
# ============================================================================
#  DocScan —— 文档检测与透视矫正应用构建脚本
#
#  流程：aapt2 compile/link -> javac -> d8 -> 打包 -> zipalign -> apksigner
#
#  依赖：
#    - Android SDK（需含 build-tools 与 platform android-34 或更高）
#    - JDK 17
#    - Python 3（用于打包，Git Bash / WSL 环境常无 zip 命令）
#
#  环境变量（均可覆盖，默认自动探测）：
#    ANDROID_SDK_ROOT / ANDROID_HOME   Android SDK 根目录
#    JAVA_HOME                         JDK 根目录
#    BUILD_TOOLS_VER                   build-tools 版本，默认自动取最新
#    ANDROID_PLATFORM                  platform 目录名，默认自动取最高版本
#    KEYSTORE                          签名密钥库路径
#    KEYSTORE_PASS                     密钥库口令
#    KEY_ALIAS                        密钥别名
#
#  用法：
#    ./build.sh                      # 使用默认签名配置
#    KEYSTORE=my.jks KEYSTORE_PASS=xxx KEY_ALIAS=yyy ./build.sh
# ============================================================================
set -euo pipefail

# 保证中文提示在 Windows 控制台（默认 GBK）下正常显示
export PYTHONIOENCODING=utf-8
export LC_ALL="${LC_ALL:-C.UTF-8}"

# ---------------------------------------------------------------- 路径解析
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$SCRIPT_DIR/app"
BUILD_DIR="$APP_DIR/build"

# Android SDK
if [ -z "${ANDROID_SDK_ROOT:-}" ]; then
  ANDROID_SDK_ROOT="${ANDROID_HOME:-}"
fi
if [ -z "$ANDROID_SDK_ROOT" ]; then
  echo "错误：未指定 ANDROID_SDK_ROOT / ANDROID_HOME" >&2
  exit 1
fi
# 归一化路径：去掉尾部斜杠与重复分隔符（Windows 风格路径里常见 D:// 与 //）
SDK="$(printf '%s' "$ANDROID_SDK_ROOT" | sed -E 's#[/\\]+$##; s#([A-Za-z]:)//+#\1/#g; s#//+#/#g')"

# build-tools 版本：取已安装的最高版本
if [ -z "${BUILD_TOOLS_VER:-}" ]; then
  BUILD_TOOLS_VER="$(ls -1 "$SDK/build-tools" 2>/dev/null | sort -V | tail -1)"
fi
if [ -z "$BUILD_TOOLS_VER" ] || [ ! -d "$SDK/build-tools/$BUILD_TOOLS_VER" ]; then
  echo "错误：未找到 build-tools，请安装到 $SDK/build-tools" >&2
  exit 1
fi
BT="$SDK/build-tools/$BUILD_TOOLS_VER"

# android.jar：取已安装的最高 platform。
# 注意：部分 SDK 镜像的 platform 目录存在嵌套层级
# （例如 platforms/android-36/android-36/android.jar），故需要向下查找。
if [ -z "${ANDROID_PLATFORM:-}" ]; then
  ANDROID_PLATFORM="$(ls -1 "$SDK/platforms" 2>/dev/null | sort -V | tail -1)"
fi
if [ -z "$ANDROID_PLATFORM" ] || [ ! -d "$SDK/platforms/$ANDROID_PLATFORM" ]; then
  echo "错误：未找到 platform，请安装到 $SDK/platforms" >&2
  exit 1
fi
PLATFORM_DIR="$SDK/platforms/$ANDROID_PLATFORM"
ANDROID_JAR=""
if [ -f "$PLATFORM_DIR/android.jar" ]; then
  ANDROID_JAR="$PLATFORM_DIR/android.jar"
else
  ANDROID_JAR="$(find "$PLATFORM_DIR" -maxdepth 3 -name 'android.jar' | head -1)"
fi
if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
  echo "错误：在 $PLATFORM_DIR 下未找到 android.jar" >&2
  exit 1
fi

# JDK
if [ -z "${JAVA_HOME:-}" ]; then
  echo "错误：未指定 JAVA_HOME" >&2
  exit 1
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

echo "==> 配置"
echo "    SDK        : $SDK"
echo "    build-tools: $BUILD_TOOLS_VER"
echo "    platform   : $ANDROID_PLATFORM"
echo "    JDK        : $JAVA_HOME"

# ------------------------------------------------- Windows / Git Bash 兼容层
# d8.bat / apksigner.bat 是 Windows 批处理，需要原生 Windows 路径；
# 同时 Git Bash 会把 /d/... 转成 \d\... 导致工具找不到文件。
IS_WINDOWS=0
if [ -n "${OS:-}" ] && [ "$OS" = "Windows_NT" ]; then IS_WINDOWS=1; fi
if command -v cygpath >/dev/null 2>&1 && [ "$IS_WINDOWS" = "1" ]; then
  IS_WINDOWS=1
fi

to_native_path() {
  if [ "$IS_WINDOWS" = "1" ] && command -v cygpath >/dev/null 2>&1; then
    cygpath -w "$1"
  else
    printf '%s' "$1"
  fi
}

# Windows 批处理需要 Windows 形式的 JAVA_HOME
if [ "$IS_WINDOWS" = "1" ]; then
  export MSYS_NO_PATHCONV=1
  export MSYS2_ARG_CONV_EXCL="*"
  WIN_JAVA_HOME="$(to_native_path "$JAVA_HOME")"
else
  WIN_JAVA_HOME="$JAVA_HOME"
fi

# ---------------------------------------------------------------- 签名配置
KEYSTORE="${KEYSTORE:-$SCRIPT_DIR/keystore/docscan.jks}"
KEYSTORE_PASS="${KEYSTORE_PASS:-}"
KEY_ALIAS="${KEY_ALIAS:-}"
KEY_PASS="${KEY_PASS:-$KEYSTORE_PASS}"

# ------------------------------------------------------------------ 预检查
echo ""
echo "==> [0/6] 预检查"

# 构建工具可执行文件：Linux/macOS 无后缀，Windows 为 .exe / .bat。
# 部分 SDK 布局在 build-tools/<ver>/ 下还有一层子目录，故递归查找。
find_tool() {
  local base="$1" name="$2"
  local cand
  for cand in "$BT/$base" "$BT/$base.exe" "$BT/$base.bat"; do
    if [ -f "$cand" ]; then printf '%s' "$cand"; return 0; fi
  done
  local found
  found="$(find "$BT" -maxdepth 3 \( -name "$base" -o -name "$base.exe" -o -name "$base.bat" \) -type f 2>/dev/null | head -1)"
  if [ -n "$found" ]; then printf '%s' "$found"; return 0; fi
  echo "错误：在 $BT 中未找到 $name" >&2
  exit 1
}
AAPT2="$(find_tool aapt2 aapt2)"
D8="$(find_tool d8 d8)"
ZIPALIGN="$(find_tool zipalign zipalign)"
APKSIGNER="$(find_tool apksigner apksigner)"

MISSING=0
for so in libDocRectification.so libaiboost.so libc++_shared.so; do
  if [ ! -f "$APP_DIR/lib/arm64-v8a/$so" ]; then
    echo "    缺少 native 库: lib/arm64-v8a/$so" >&2
    MISSING=1
  fi
done
if [ ! -f "$APP_DIR/assets/v10_vamm_sig_norm_0408_8143-SIM_float.tflite" ]; then
  echo "    缺少模型: assets/v10_vamm_sig_norm_0408_8143-SIM_float.tflite" >&2
  MISSING=1
fi
if [ "$MISSING" = "1" ]; then
  echo "" >&2
  echo "请先运行 ./scripts/fetch_native.sh 获取 native 依赖：" >&2
  echo "  ./scripts/fetch_native.sh --from-release" >&2
  echo "  ./scripts/fetch_native.sh --from-apk /path/to/OSee.apk" >&2
  exit 1
fi
if [ ! -f "$KEYSTORE" ]; then
  echo "    未找到签名密钥: $KEYSTORE" >&2
  echo "    可用 keytool 生成：" >&2
  echo "      keytool -genkeypair -v -keystore $KEYSTORE \\" >&2
  echo "        -alias ${KEY_ALIAS:-docscan} -keyalg RSA -keysize 2048 -validity 10000" >&2
  exit 1
fi
echo "    native 依赖与签名密钥就绪"

# ------------------------------------------------------------------ 构建
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/compiled_res" "$BUILD_DIR/classes" "$BUILD_DIR/dex" \
         "$BUILD_DIR/gen" "$BUILD_DIR/out"

echo ""
echo "==> [1/6] aapt2 compile"
"$AAPT2" compile --dir "$(to_native_path "$APP_DIR/res")" -o "$(to_native_path "$BUILD_DIR/compiled_res/resources.zip")"

echo "==> [2/6] aapt2 link"
# 说明：tflite 模型不是 Android 资源，不能经 aapt2 -R 传入（需 APKA 魔数），
# 改为在打包阶段直接写入 assets/ 目录。
"$AAPT2" link \
  -o "$(to_native_path "$BUILD_DIR/out/base.apk")" \
  -I "$(to_native_path "$ANDROID_JAR")" \
  --manifest "$(to_native_path "$APP_DIR/AndroidManifest.xml")" \
  --java "$(to_native_path "$BUILD_DIR/gen")" \
  --auto-add-overlay \
  "$(to_native_path "$BUILD_DIR/compiled_res/resources.zip")"

echo "==> [3/6] javac"
# 显式传入 R.java；Git Bash 会破坏 -sourcepath 的分号分隔符，故不用 -sourcepath
R_JAVA="$(find "$BUILD_DIR/gen" -name 'R.java' | head -1)"
if [ -z "$R_JAVA" ]; then
  echo "错误：未找到 aapt2 生成的 R.java" >&2
  exit 1
fi
javac -encoding UTF-8 \
  -source 17 -target 17 \
  -classpath "$(to_native_path "$ANDROID_JAR")" \
  -d "$(to_native_path "$BUILD_DIR/classes")" \
  "$(to_native_path "$APP_DIR/src/com/coloros/docrectification/DocRectifier.java")" \
  "$(to_native_path "$APP_DIR/src/com/coloros/docrectification/QuadBox.java")" \
  "$(to_native_path "$APP_DIR/src/com/docscan/app/ScanEngine.java")" \
  "$(to_native_path "$APP_DIR/src/com/docscan/app/ImageStore.java")" \
  "$(to_native_path "$APP_DIR/src/com/docscan/app/MainActivity.java")" \
  "$(to_native_path "$R_JAVA")"

echo "==> [4/6] d8"
find "$BUILD_DIR/classes" -name "*.class" | while IFS= read -r f; do
  to_native_path "$f"
done > "$BUILD_DIR/classes.txt"
JAVA_HOME="$WIN_JAVA_HOME" "$D8" --lib "$(to_native_path "$ANDROID_JAR")" \
  --min-api 24 --output "$(to_native_path "$BUILD_DIR/dex")" \
  @"$(to_native_path "$BUILD_DIR/classes.txt")"

echo "==> [5/6] package"
cd "$BUILD_DIR/out"
# 先把 aapt2 产出的资源包解开，作为打包底板
python3 - "$(to_native_path "$BUILD_DIR/out/base.apk")" "$(to_native_path "$BUILD_DIR/out")" <<'PYEOF'
import os, sys, zipfile
src, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src) as z:
    z.extractall(out)
print('extracted base.apk ->', out)
PYEOF
cp "$BUILD_DIR/dex/classes.dex" .
# native 库与模型资产直接写入 APK
mkdir -p lib/arm64-v8a assets
cp "$APP_DIR/lib/arm64-v8a/"*.so lib/arm64-v8a/
cp "$APP_DIR/assets/"* assets/
# 使用 Python 打包（Git Bash 环境无 zip 命令），并保证 .so 以 stored 方式存储
python3 - "$(to_native_path "$BUILD_DIR/out")" <<'PYEOF'
import os, sys, zipfile
out = sys.argv[1]
apk = os.path.join(out, 'unsigned.apk')
if os.path.exists(apk):
    os.remove(apk)
with zipfile.ZipFile(apk, 'w', zipfile.ZIP_DEFLATED) as z:
    for root, dirs, files in os.walk('.'):
        for name in sorted(files):
            full = os.path.join(root, name)
            rel = os.path.relpath(full, '.').replace(os.sep, '/')
            if rel in ('base.apk', 'unsigned.apk', 'aligned.apk', 'DocScan.apk'):
                continue
            # .so 与 resources.arsc 必须 stored：
            #   - .so 需保证解压时对齐正确
            #   - targetSdk>=30 要求 resources.arsc 以未压缩方式存储
            stored = rel.endswith('.so') or rel == 'resources.arsc'
            method = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
            z.write(full, rel, compress_type=method)
print('packed ->', apk)
PYEOF
cd "$SCRIPT_DIR"

echo "==> [6/6] sign"
"$ZIPALIGN" -f -p 4 \
  "$(to_native_path "$BUILD_DIR/out/unsigned.apk")" \
  "$(to_native_path "$BUILD_DIR/out/aligned.apk")"

JAVA_HOME="$WIN_JAVA_HOME" "$APKSIGNER" sign \
  --ks "$(to_native_path "$KEYSTORE")" \
  --ks-pass "pass:$KEYSTORE_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --out "$(to_native_path "$BUILD_DIR/out/DocScan.apk")" \
  "$(to_native_path "$BUILD_DIR/out/aligned.apk")"

echo ""
echo "构建完成：$BUILD_DIR/out/DocScan.apk"
ls -la "$BUILD_DIR/out/DocScan.apk"
