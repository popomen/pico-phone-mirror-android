#!/system/bin/sh
# Compile and run pure-JVM unit tests (and optional live Android device integration test)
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

APP_JAVA_DIR="$PROJECT_DIR/app/src/main/java"
TESTS_DIR="$PROJECT_DIR/tests"
BUILD_TEST_DIR="$PROJECT_DIR/build/test-classes"
TMP_DIR="$PROJECT_DIR/build/tmp"

RUN_LIVE=0
LIVE_HOST="${PICO_LIVE_HOST:-}"
LIVE_PORT="${PICO_LIVE_PORT:-5555}"
LIVE_KEY_DIR="${PICO_LIVE_KEY_DIR:-$HOME/.android}"

while [ $# -gt 0 ]; do
  case "$1" in
    --live)
      RUN_LIVE=1
      shift
      ;;
    --host)
      LIVE_HOST="$2"
      shift 2
      ;;
    --port)
      LIVE_PORT="$2"
      shift 2
      ;;
    --key-dir)
      LIVE_KEY_DIR="$2"
      shift 2
      ;;
    -h|--help)
      cat <<EOF
Usage: $(basename "$0") [--live] [--host <ip>] [--port <port>] [--key-dir <dir>]

Compiles pure-Java adb/ and scrcpy/ classes + tests/*.java on OpenJDK (zero Android SDK needed)
and runs UnitTests (plus LiveMotorolaTest when --live is passed).
EOF
      exit 0
      ;;
    *)
      echo "[run-tests] Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

mkdir -p "$BUILD_TEST_DIR" "$TMP_DIR"
rm -rf "$BUILD_TEST_DIR"/*
export TMPDIR="$TMP_DIR"
export JDK_JAVA_OPTIONS="-Duser.home=$HOME -Djava.io.tmpdir=$TMP_DIR"

# Collect all pure-Java adb/ (excluding Android-only MdnsDiscovery.java, WifiDirectNetwork.java & UsbAdbTransport.java), scrcpy/, and tests/
find "$APP_JAVA_DIR/com/picomirror/adb" "$APP_JAVA_DIR/com/picomirror/scrcpy" "$TESTS_DIR" \
  -type f -name '*.java' ! -name 'MdnsDiscovery.java' ! -name 'WifiDirectNetwork.java' ! -name 'UsbAdbTransport.java' | sort > "$PROJECT_DIR/build/test-sources.txt"

echo "[run-tests] Compiling pure-Java sources + tests..."
javac -encoding UTF-8 -source 17 -target 17 -Xlint:-options -d "$BUILD_TEST_DIR" @"$PROJECT_DIR/build/test-sources.txt"

echo "[run-tests] Running UnitTests..."
java -cp "$BUILD_TEST_DIR" UnitTests

if [ "$RUN_LIVE" -eq 1 ]; then
  if [ -z "$LIVE_HOST" ]; then
    echo "[run-tests] Error: LIVE_HOST is not set. Pass --host <ip> or set PICO_LIVE_HOST in .env.local." >&2
    exit 1
  fi
  echo ""
  echo "[run-tests] Running LiveMotorolaTest against ${LIVE_HOST}:${LIVE_PORT} (keyDir=${LIVE_KEY_DIR})..."
  java -cp "$BUILD_TEST_DIR" LiveMotorolaTest \
    "$LIVE_HOST" \
    "$LIVE_PORT" \
    "$LIVE_KEY_DIR" \
    "$PROJECT_DIR/app/src/main/assets/scrcpy-server.jar"
fi
