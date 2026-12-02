#!/usr/bin/env bash
# ============================================================================
#  获取 native 依赖（libDocRectification.so / libaiboost.so / libc++_shared.so
#  与 tflite 检测模型）。
#
#  这些二进制来自 OPPO OSee 的专有资源，本仓库不直接分发它们。
#  两种获取路径：
#
#    1. --from-release   从本项目的 GitHub Release 下载（推荐，版本对齐）
#    2. --from-apk PATH  从本地 OSee APK 现场提取（离线可用）
#
#  用法：
#    ./fetch_native.sh --from-release [--release v1.0.0]
#    ./fetch_native.sh --from-apk /path/to/com.coloros.ocrscanner.apk
# ============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
APP_DIR="$REPO_ROOT/app"

# Release 资产包名（本项目 Release 中上传的归档）
RELEASE_ASSET="docscan-native-v1.0.0.zip"
DEFAULT_TAG="v1.0.0"

# 待提取的文件
NATIVE_LIBS=(
  "lib/arm64-v8a/libDocRectification.so"
  "lib/arm64-v8a/libaiboost.so"
  "lib/arm64-v8a/libc++_shared.so"
)
MODEL_FILE="assets/v10_vamm_sig_norm_0408_8143-SIM_float.tflite"

usage() {
  cat <<EOF
用法：
  $(basename "$0") --from-release [--release TAG]
  $(basename "$0") --from-apk PATH_TO_OSEE_APK

选项：
  --from-release        从 GitHub Release 下载 native 依赖
  --release TAG         Release 标签，默认 $DEFAULT_TAG
  --from-apk PATH       从本地 OSee APK 提取
  -h, --help            显示本帮助
EOF
}

MODE=""
APK_PATH=""
RELEASE_TAG="$DEFAULT_TAG"

while [ $# -gt 0 ]; do
  case "$1" in
    --from-release) MODE="release"; shift ;;
    --from-apk)     MODE="apk"; APK_PATH="${2:-}"; shift 2 ;;
    --release)      RELEASE_TAG="${2:-}"; shift 2 ;;
    -h|--help)      usage; exit 0 ;;
    *) echo "未知参数：$1" >&2; usage; exit 1 ;;
  esac
done

if [ -z "$MODE" ]; then
  echo "错误：必须指定 --from-release 或 --from-apk" >&2
  usage
  exit 1
fi

# --------------------------------------------------------------- 公共函数
# 全局临时目录，退出时清理
TMP_DIR=""
cleanup() {
  if [ -n "$TMP_DIR" ] && [ -d "$TMP_DIR" ]; then
    rm -rf "$TMP_DIR"
  fi
}
trap cleanup EXIT

# Git Bash 下 Python 需要原生 Windows 路径
to_win_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -w "$1"
  else
    printf '%s' "$1"
  fi
}

install_from_dir() {
  local src="$1"
  echo "==> 安装 native 依赖"
  mkdir -p "$APP_DIR/lib/arm64-v8a" "$APP_DIR/assets"
  for f in "${NATIVE_LIBS[@]}"; do
    local base="$(basename "$f")"
    if [ ! -f "$src/$f" ]; then
      echo "错误：源目录缺少 $f" >&2
      exit 1
    fi
    cp "$src/$f" "$APP_DIR/$f"
    echo "    $f  ($(stat -c%s "$src/$f" 2>/dev/null || stat -f%z "$src/$f") bytes)"
  done
  if [ ! -f "$src/$MODEL_FILE" ]; then
    echo "错误：源目录缺少 $MODEL_FILE" >&2
    exit 1
  fi
  cp "$src/$MODEL_FILE" "$APP_DIR/$MODEL_FILE"
  echo "    $MODEL_FILE  ($(stat -c%s "$src/$MODEL_FILE" 2>/dev/null || stat -f%z "$src/$MODEL_FILE") bytes)"
  echo ""
  echo "完成。native 依赖已就位：$APP_DIR"
}

# --------------------------------------------------------------- Release 路径
fetch_from_release() {
  local remote repo_slug url
  remote="$(git -C "$REPO_ROOT" config --get remote.origin.url 2>/dev/null || true)"
  # 归一化：https://github.com/owner/repo(.git) 或 git@github.com:owner/repo(.git)
  repo_slug="$(printf '%s' "$remote" | sed -E 's#\.git$##; s#^https?://github\.com/##; s#^git@github\.com:##')"
  if [ -z "$repo_slug" ] || [ "$repo_slug" = "$remote" ]; then
    echo "错误：无法从 git remote 推断仓库地址，请先设置 origin 或手动下载：" >&2
    echo "  https://github.com/<owner>/<repo>/releases/download/$RELEASE_TAG/$RELEASE_ASSET" >&2
    exit 1
  fi
  url="https://github.com/$repo_slug/releases/download/$RELEASE_TAG/$RELEASE_ASSET"
  echo "==> 从 Release 下载"
  echo "    $url"
  TMP_DIR="$(mktemp -d)"
  local tmp="$TMP_DIR"
  if command -v curl >/dev/null 2>&1; then
    curl -fL --silent --show-error -o "$tmp/$RELEASE_ASSET" "$url"
  elif command -v wget >/dev/null 2>&1; then
    wget -q -O "$tmp/$RELEASE_ASSET" "$url"
  else
    echo "错误：需要 curl 或 wget" >&2
    exit 1
  fi
  echo "    已下载 $RELEASE_ASSET ($(wc -c < "$tmp/$RELEASE_ASSET") 字节)"
  echo "==> 解压"
  python3 - "$tmp/$RELEASE_ASSET" "$tmp/x" <<'PYEOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    z.extractall(sys.argv[2])
PYEOF
  install_from_dir "$tmp/x"
}

# ----------------------------------------------------------------- APK 路径
fetch_from_apk() {
  if [ ! -f "$APK_PATH" ]; then
    echo "错误：APK 不存在：$APK_PATH" >&2
    exit 1
  fi
  echo "==> 从 APK 提取：$APK_PATH"
  TMP_DIR="$(mktemp -d)"
  local tmp="$TMP_DIR"
  python3 - "$(to_win_path "$APK_PATH")" "$tmp/x" <<'PYEOF'
import sys, zipfile
apk, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk) as z:
    names = z.namelist()
    # native 库：arm64-v8a 优先
    for want in ('lib/arm64-v8a/libDocRectification.so',
                 'lib/arm64-v8a/libaiboost.so',
                 'lib/arm64-v8a/libc++_shared.so'):
        if want in names:
            z.extract(want, out)
            print('extracted', want)
        else:
            print('MISSING in apk:', want)
    # 模型：按名字匹配
    model = 'v10_vamm_sig_norm_0408_8143-SIM_float.tflite'
    hit = [n for n in names if n.endswith(model)]
    if hit:
        z.extract(hit[0], out)
        # 统一重命名到期望路径
        import os, shutil
        os.makedirs(os.path.join(out, 'assets'), exist_ok=True)
        shutil.move(os.path.join(out, hit[0]),
                    os.path.join(out, 'assets', model))
        print('extracted model from', hit[0])
    else:
        print('MISSING in apk: model', model)
PYEOF
  install_from_dir "$tmp/x"
}

case "$MODE" in
  release) fetch_from_release ;;
  apk)     fetch_from_apk ;;
esac
