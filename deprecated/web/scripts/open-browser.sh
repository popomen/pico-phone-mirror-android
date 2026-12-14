#!/bin/sh
# Ensure PicoPhone Mirror is running and open it in PICO Browser via xdg-open
set -eu

export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PORT="${PORT:-8787}"
DEMO_MODE=0

while [ $# -gt 0 ]; do
  case "$1" in
    -p|--port)
      PORT="$2"
      shift 2
      ;;
    --demo)
      DEMO_MODE=1
      shift
      ;;
    -h|--help)
      echo "Usage: $(basename "$0") [-p|--port <port>] [--demo]"
      exit 0
      ;;
    *)
      echo "[pico-phone-mirror] Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

HEALTH_URL="http://127.0.0.1:${PORT}/api/health"
OPEN_URL="http://127.0.0.1:${PORT}"
if [ "$DEMO_MODE" -eq 1 ]; then
  OPEN_URL="${OPEN_URL}/?mode=demo"
fi

is_healthy() {
  if command -v curl >/dev/null 2>&1; then
    curl -fsS --max-time 2 "$HEALTH_URL" >/dev/null 2>&1
    return $?
  fi
  node -e "fetch('${HEALTH_URL}',{signal:AbortSignal.timeout(2000)}).then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))" >/dev/null 2>&1
}

if ! is_healthy; then
  "$SCRIPT_DIR/start.sh" --port "$PORT"
fi

if ! command -v xdg-open >/dev/null 2>&1; then
  echo "[pico-phone-mirror] xdg-open not found; open manually in PICO Browser: $OPEN_URL" >&2
  exit 1
fi

echo "[pico-phone-mirror] Opening $OPEN_URL in PICO Browser..."
xdg-open "$OPEN_URL"
