#!/bin/sh
# Start PicoPhone Mirror server cleanly on PICO Space Pro (Android 16 aarch64)
set -eu

export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
DATA_DIR="$PROJECT_DIR/data"
TMP_DIR="$DATA_DIR/tmp"
PID_FILE="$DATA_DIR/server.pid"
LOG_FILE="$DATA_DIR/server.log"

PORT="${PORT:-8787}"
FOREGROUND=0
NOTIFY="${PICO_NOTIFY:-0}"

usage() {
  cat <<EOF
Usage: $(basename "$0") [options]

Options:
  -f, --foreground   Run server in foreground (do not daemonize)
  -p, --port <port>  Port to listen on (default: 8787 or \$PORT)
      --notify       Post Android notification via agy-notify on startup
      --no-notify    Disable startup notification
  -h, --help         Show this help message
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    -f|--foreground)
      FOREGROUND=1
      shift
      ;;
    -p|--port)
      if [ $# -lt 2 ]; then
        echo "[pico-phone-mirror] Error: --port requires a value" >&2
        exit 1
      fi
      PORT="$2"
      shift 2
      ;;
    --notify)
      NOTIFY=1
      shift
      ;;
    --no-notify)
      NOTIFY=0
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "[pico-phone-mirror] Unknown option: $1" >&2
      usage >&2
      exit 1
      ;;
  esac
done

mkdir -p "$DATA_DIR" "$TMP_DIR"
export TMPDIR="$TMP_DIR"
export PORT

HEALTH_URL="http://127.0.0.1:${PORT}/api/health"
APP_URL="http://127.0.0.1:${PORT}"

check_health() {
  if command -v curl >/dev/null 2>&1; then
    curl -fsS --max-time 2 "$HEALTH_URL" >/dev/null 2>&1
    return $?
  fi
  node -e "fetch('${HEALTH_URL}',{signal:AbortSignal.timeout(2000)}).then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" >/dev/null 2>&1
}

if ! command -v node >/dev/null 2>&1; then
  echo "[pico-phone-mirror] Error: node not found in PATH ($PATH)" >&2
  exit 1
fi

if [ ! -f "$PROJECT_DIR/server/index.js" ]; then
  echo "[pico-phone-mirror] Error: $PROJECT_DIR/server/index.js not found" >&2
  exit 1
fi

# Check if already running via PID file
if [ -f "$PID_FILE" ]; then
  OLD_PID="$(cat "$PID_FILE" 2>/dev/null || true)"
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    if check_health; then
      echo "[pico-phone-mirror] Already running (PID $OLD_PID) at $APP_URL"
      exit 0
    fi
    echo "[pico-phone-mirror] Warning: PID $OLD_PID exists but health check failed; stopping stale process..." >&2
    kill "$OLD_PID" 2>/dev/null || true
    sleep 1
  fi
  rm -f "$PID_FILE"
fi

# Initialize ADB daemon non-fatally so device discovery is ready immediately
if command -v adb >/dev/null 2>&1; then
  adb start-server >/dev/null 2>&1 || true
fi

if [ "$FOREGROUND" -eq 1 ]; then
  echo "[pico-phone-mirror] Starting in foreground on $APP_URL ..."
  cd "$PROJECT_DIR"
  exec node "$PROJECT_DIR/server/index.js"
fi

# Launch in background
cd "$PROJECT_DIR"
printf '\n=== PicoPhone Mirror starting at %s (PORT=%s) ===\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$PORT" >> "$LOG_FILE"
nohup node "$PROJECT_DIR/server/index.js" >> "$LOG_FILE" 2>&1 </dev/null &
SERVER_PID=$!
echo "$SERVER_PID" > "$PID_FILE"

# Wait for health endpoint (up to 8 seconds)
ATTEMPTS=0
MAX_ATTEMPTS=32
while [ "$ATTEMPTS" -lt "$MAX_ATTEMPTS" ]; do
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then
    echo "[pico-phone-mirror] Error: server process exited prematurely (PID $SERVER_PID)." >&2
    rm -f "$PID_FILE"
    if [ -f "$LOG_FILE" ]; then
      echo "--- Last 20 lines of $LOG_FILE ---" >&2
      tail -n 20 "$LOG_FILE" >&2 || true
    fi
    exit 1
  fi

  if check_health; then
    echo "[pico-phone-mirror] Started successfully (PID $SERVER_PID)"
    echo "[pico-phone-mirror] URL: $APP_URL"
    echo "[pico-phone-mirror] Log: $LOG_FILE"
    if [ "$NOTIFY" = "1" ] && command -v agy-notify >/dev/null 2>&1; then
      agy-notify post \
        -t "PicoPhone 手机镜像" \
        -m "服务已就绪: ${APP_URL}" \
        --tag "pico-phone-mirror" >/dev/null 2>&1 || true
    fi
    exit 0
  fi

  ATTEMPTS=$((ATTEMPTS + 1))
  sleep 0.25 2>/dev/null || sleep 1
done

echo "[pico-phone-mirror] Error: timed out waiting for $HEALTH_URL (PID $SERVER_PID)" >&2
if [ -f "$LOG_FILE" ]; then
  echo "--- Last 20 lines of $LOG_FILE ---" >&2
  tail -n 20 "$LOG_FILE" >&2 || true
fi
exit 1
