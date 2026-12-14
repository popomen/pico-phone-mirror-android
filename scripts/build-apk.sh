#!/system/bin/sh
# Reproducible on-device Android APK build script for PicoPhone Mirror (com.picomirror.app)
# Toolchain: aapt2 -> javac (-source 17 -target 17) -> d8 (--min-api 29) -> zipalign -> apksigner
set -eu

export JAVA_HOME="/data/user/0/com.agy/files/usr/lib/jvm/java-21-openjdk"
export PATH="$JAVA_HOME/bin:/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

# Load optional local gitignored overrides (.env.local)
if [ -f "$PROJECT_DIR/.env.local" ]; then
  # shellcheck disable=SC1091
  . "$PROJECT_DIR/.env.local"
fi

ANDROID_JAR="${ANDROID_JAR:-/data/user/0/com.agy/files/usr/share/android-sdk/platforms/android-36/android.jar}"
APP_DIR="$PROJECT_DIR/app/src/main"
MANIFEST="$APP_DIR/AndroidManifest.xml"
RES_DIR="$APP_DIR/res"
ASSETS_DIR="$APP_DIR/assets"
JAVA_SRC_DIR="$APP_DIR/java"

BUILD_DIR="$PROJECT_DIR/build"
TMP_DIR="$BUILD_DIR/tmp"
DIST_DIR="$PROJECT_DIR/dist"
KEYSTORE_DIR="$PROJECT_DIR/keystore"
KEYSTORE_PATH="$KEYSTORE_DIR/picomirror.jks"
KEY_ALIAS="${KEY_ALIAS:-picomirror}"
KEY_PASS="${KEY_PASS:-}"
KEY_DNAME="${KEY_DNAME:-CN=PicoPhone Mirror, OU=Android, O=PicoMirror}"

OUTPUT_APK="$DIST_DIR/PicoPhoneMirror.apk"
DOWNLOAD_DIR="/storage/emulated/0/Download"
DOWNLOAD_APK="$DOWNLOAD_DIR/PicoPhoneMirror.apk"

CLEAN=0
COPY_TO_DOWNLOAD=1

usage() {
  cat <<EOF
Usage: $(basename "$0") [options]

Builds, aligns, signs, and verifies dist/PicoPhoneMirror.apk on-device (~4s).

Options:
      --clean      Remove build/ before compiling
      --no-copy    Do not copy APK to /storage/emulated/0/Download/
  -h, --help       Show this help message
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --clean)
      CLEAN=1
      shift
      ;;
    --no-copy)
      COPY_TO_DOWNLOAD=0
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "[build-apk] Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

START_TS="$(date +%s)"

if [ "$CLEAN" -eq 1 ]; then
  rm -rf "$BUILD_DIR"
fi

mkdir -p "$BUILD_DIR/res" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/apk" "$TMP_DIR" "$DIST_DIR" "$KEYSTORE_DIR"
export TMPDIR="$TMP_DIR"
export JDK_JAVA_OPTIONS="-Duser.home=$HOME -Djava.io.tmpdir=$TMP_DIR"

# Verify prerequisites
for tool in aapt2 javac jar d8 zipalign apksigner keytool python3; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "[build-apk] Error: required tool '$tool' not found in PATH ($PATH)" >&2
    exit 1
  fi
done

if [ ! -f "$ANDROID_JAR" ]; then
  echo "[build-apk] Error: ANDROID_JAR not found at $ANDROID_JAR" >&2
  exit 1
fi

if [ ! -f "$MANIFEST" ]; then
  echo "[build-apk] Error: AndroidManifest.xml not found at $MANIFEST" >&2
  exit 1
fi

if [ ! -f "$ASSETS_DIR/scrcpy-server.jar" ]; then
  echo "[build-apk] Error: bundled scrcpy-server.jar missing at $ASSETS_DIR/scrcpy-server.jar" >&2
  exit 1
fi

if [ -z "$KEY_PASS" ]; then
  echo "[build-apk] Error: KEY_PASS is not set. Copy .env.example to .env.local or export KEY_PASS." >&2
  exit 1
fi

# Clean incremental directories to avoid stale classes/resources
rm -rf "$BUILD_DIR/res" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/apk"
mkdir -p "$BUILD_DIR/res" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/apk"

echo "[build-apk] 1/7 Compiling Android resources (aapt2 compile)..."
aapt2 compile --dir "$RES_DIR" -o "$BUILD_DIR/res/resources.zip"

echo "[build-apk] 2/7 Linking resources & assets (aapt2 link)..."
aapt2 link \
  -I "$ANDROID_JAR" \
  --manifest "$MANIFEST" \
  -A "$ASSETS_DIR" \
  -0 .jar \
  --java "$BUILD_DIR/gen" \
  --min-sdk-version 29 \
  --target-sdk-version 35 \
  --auto-add-overlay \
  -o "$BUILD_DIR/apk/unaligned.apk" \
  "$BUILD_DIR/res/resources.zip"

echo "[build-apk] 3/7 Compiling Java 17 sources (javac)..."
find "$JAVA_SRC_DIR" "$BUILD_DIR/gen" -type f -name '*.java' | sort > "$BUILD_DIR/sources.txt"
SRC_COUNT="$(wc -l < "$BUILD_DIR/sources.txt" | tr -d ' ')"
if [ "$SRC_COUNT" -eq 0 ]; then
  echo "[build-apk] Error: no .java source files found under $JAVA_SRC_DIR" >&2
  exit 1
fi
echo "[build-apk]     Compiling $SRC_COUNT Java files..."
javac \
  -encoding UTF-8 \
  -source 17 \
  -target 17 \
  -Xlint:deprecation,-options \
  -cp "$ANDROID_JAR" \
  -d "$BUILD_DIR/classes" \
  @"$BUILD_DIR/sources.txt"

echo "[build-apk] 4/7 Converting bytecode to DEX (d8 --min-api 29)..."
jar cf "$BUILD_DIR/classes.jar" -C "$BUILD_DIR/classes" .
d8 \
  --min-api 29 \
  --lib "$ANDROID_JAR" \
  --output "$BUILD_DIR/dex" \
  "$BUILD_DIR/classes.jar"

echo "[build-apk] 5/7 Packaging classes.dex into APK..."
python3 - "$BUILD_DIR/apk/unaligned.apk" "$BUILD_DIR/dex" <<'PYEOF'
import glob
import os
import sys
import zipfile

apk_path, dex_dir = sys.argv[1], sys.argv[2]
dex_files = sorted(glob.glob(os.path.join(dex_dir, "classes*.dex")))
if not dex_files:
    sys.stderr.write("[build-apk] Error: no classes*.dex produced by d8\n")
    sys.exit(1)

with zipfile.ZipFile(apk_path, "a", compression=zipfile.ZIP_DEFLATED) as zf:
    for dex in dex_files:
        zf.write(dex, arcname=os.path.basename(dex))

with zipfile.ZipFile(apk_path, "r") as zf:
    names = set(zf.namelist())
    for required in ("AndroidManifest.xml", "classes.dex", "assets/scrcpy-server.jar"):
        if required not in names:
            sys.stderr.write(f"[build-apk] Error: missing {required} in packaged APK\n")
            sys.exit(1)
    jar_info = zf.getinfo("assets/scrcpy-server.jar")
    print(f"[build-apk]     Verified APK entries: {len(names)} files (scrcpy-server.jar={jar_info.file_size}B, compress_type={jar_info.compress_type})")
PYEOF

echo "[build-apk] 6/7 Aligning APK (zipalign -p 4)..."
zipalign -f -p 4 "$BUILD_DIR/apk/unaligned.apk" "$BUILD_DIR/apk/aligned.apk"

# Generate persistent debug/release signing keystore if not present
if [ ! -f "$KEYSTORE_PATH" ]; then
  echo "[build-apk]     Generating persistent signing keystore at $KEYSTORE_PATH..."
  keytool -genkeypair -v \
    -keystore "$KEYSTORE_PATH" \
    -storetype PKCS12 \
    -alias "$KEY_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass "$KEY_PASS" \
    -keypass "$KEY_PASS" \
    -dname "$KEY_DNAME" >/dev/null 2>&1
fi

echo "[build-apk] 7/7 Signing & verifying APK (apksigner)..."
apksigner sign \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --ks "$KEYSTORE_PATH" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$KEY_PASS" \
  --key-pass "pass:$KEY_PASS" \
  --out "$OUTPUT_APK" \
  "$BUILD_DIR/apk/aligned.apk"

apksigner verify --verbose "$OUTPUT_APK"

if [ "$COPY_TO_DOWNLOAD" -eq 1 ]; then
  if [ -d "$DOWNLOAD_DIR" ] && [ -w "$DOWNLOAD_DIR" ]; then
    cp -f "$OUTPUT_APK" "$DOWNLOAD_APK"
    echo "[build-apk] Copied APK -> $DOWNLOAD_APK"
  else
    echo "[build-apk] Note: $DOWNLOAD_DIR not directly writable; APK saved at $OUTPUT_APK"
  fi
fi

END_TS="$(date +%s)"
ELAPSED=$((END_TS - START_TS))
APK_SIZE="$(wc -c < "$OUTPUT_APK" | tr -d ' ')"

echo ""
echo "============================================================"
echo "  PicoPhoneMirror.apk built & verified in ${ELAPSED}s"
echo "  Output:   $OUTPUT_APK (${APK_SIZE} bytes)"
if [ "$COPY_TO_DOWNLOAD" -eq 1 ] && [ -f "$DOWNLOAD_APK" ]; then
  echo "  Download: $DOWNLOAD_APK"
fi
echo "============================================================"
