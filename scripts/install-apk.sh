#!/system/bin/sh
# Install PicoPhoneMirror.apk on PICO Space Pro via Shizuku (rish) or guide 1-tap install
set -eu

export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
DIST_APK="$PROJECT_DIR/dist/PicoPhoneMirror.apk"
DOWNLOAD_DIR="/storage/emulated/0/Download"
DOWNLOAD_APK="$DOWNLOAD_DIR/PicoPhoneMirror.apk"
PACKAGE_NAME="com.picomirror.app"
MAIN_ACTIVITY="com.picomirror.app/com.picomirror.ui.MainActivity"

BUILD_FIRST=0
LAUNCH_AFTER=0
APK_PATH=""

usage() {
  cat <<EOF
Usage: $(basename "$0") [options] [apk_path]

Installs PicoPhoneMirror.apk on PICO Space Pro using Shizuku (rish) if available,
or copies it to /storage/emulated/0/Download/PicoPhoneMirror.apk with 1-tap install steps.

Options:
      --build      Run scripts/build-apk.sh before installing
      --launch     Launch PicoPhone Mirror immediately after rish install
  -h, --help       Show this help message
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --build)
      BUILD_FIRST=1
      shift
      ;;
    --launch)
      LAUNCH_AFTER=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "[install-apk] Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
    *)
      APK_PATH="$1"
      shift
      ;;
  esac
done

if [ "$BUILD_FIRST" -eq 1 ]; then
  "$SCRIPT_DIR/build-apk.sh"
fi

if [ -z "$APK_PATH" ]; then
  if [ -f "$DIST_APK" ]; then
    APK_PATH="$DIST_APK"
  elif [ -f "$DOWNLOAD_APK" ]; then
    APK_PATH="$DOWNLOAD_APK"
  else
    echo "[install-apk] Error: APK not found at $DIST_APK. Run ./scripts/build-apk.sh first." >&2
    exit 1
  fi
fi

if [ ! -f "$APK_PATH" ]; then
  echo "[install-apk] Error: APK file not found: $APK_PATH" >&2
  exit 1
fi

# Always mirror to /storage/emulated/0/Download so both shell (uid 2000) and PICO File Manager can read it
INSTALL_SOURCE="$APK_PATH"
if [ "$APK_PATH" != "$DOWNLOAD_APK" ] && [ -d "$DOWNLOAD_DIR" ] && [ -w "$DOWNLOAD_DIR" ]; then
  cp -f "$APK_PATH" "$DOWNLOAD_APK"
  INSTALL_SOURCE="$DOWNLOAD_APK"
  echo "[install-apk] Synced APK to $DOWNLOAD_APK"
fi

# Attempt silent install via Shizuku (rish) with </dev/null so ShizukuShellLoader never blocks on piped stdin
RISH_OK=0
if command -v rish >/dev/null 2>&1; then
  echo "[install-apk] Checking Shizuku (rish) availability..."
  if command -v timeout >/dev/null 2>&1; then
    if timeout 6 rish -c "id" </dev/null >/dev/null 2>&1; then
      RISH_OK=1
    fi
  else
    if rish -c "id" </dev/null >/dev/null 2>&1; then
      RISH_OK=1
    fi
  fi
fi

if [ "$RISH_OK" -eq 1 ]; then
  echo "[install-apk] Shizuku active! Installing $INSTALL_SOURCE via /data/local/tmp & pm install -r..."
  rish -c "cp \"$INSTALL_SOURCE\" /data/local/tmp/PicoPhoneMirror.apk && pm install -r /data/local/tmp/PicoPhoneMirror.apk && rm -f /data/local/tmp/PicoPhoneMirror.apk" </dev/null
  echo "[install-apk] Installed $PACKAGE_NAME successfully!"
  if [ "$LAUNCH_AFTER" -eq 1 ]; then
    echo "[install-apk] Launching $MAIN_ACTIVITY..."
    rish -c "am start -n \"$MAIN_ACTIVITY\"" </dev/null || true
  fi
  exit 0
fi

# Fallback: clean 1-tap manual install instructions for PICO Space Pro
echo ""
echo "============================================================"
echo "  Shizuku (rish) 当前未运行 — 请在 PICO Space Pro 一键安装："
echo "============================================================"
echo "  1. 打开 PICO 的「文件管理」(File Manager)"
echo "  2. 进入「下载」(Download) 目录"
echo "  3. 点击安装：PicoPhoneMirror.apk"
echo "     路径：$DOWNLOAD_APK"
echo ""
echo "  提示：如后续希望命令行静默安装，开启 Shizuku 服务后重新运行本脚本即可。"
echo "============================================================"
