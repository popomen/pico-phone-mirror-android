#!/bin/sh
# Register or remove an agy-daemon watchdog job to keep PicoPhone Mirror alive on PICO Space Pro
set -eu

export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

JOB_NAME="pico-phone-mirror-watchdog"
PORT="${PORT:-8787}"
INTERVAL="5m"
ACTION="install"
START_NOW=1

usage() {
  cat <<EOF
Usage: $(basename "$0") [options]

Registers an agy-daemon periodic watchdog that checks http://127.0.0.1:<port>/api/health
and automatically restarts PicoPhone Mirror if it is not running.

Options:
      --remove           Remove the watchdog job from agy-daemon
      --status           Show agy-daemon status and registered watchdog job
  -p, --port <port>      Server port to monitor (default: 8787 or \$PORT)
  -i, --interval <dur>   Watchdog check interval (default: 5m, e.g. 2m, 5m, 10m)
      --no-start         Register watchdog without starting the server immediately
  -h, --help             Show this help message
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --remove|--uninstall)
      ACTION="remove"
      shift
      ;;
    --status)
      ACTION="status"
      shift
      ;;
    -p|--port)
      PORT="$2"
      shift 2
      ;;
    -i|--interval)
      INTERVAL="$2"
      shift 2
      ;;
    --no-start)
      START_NOW=0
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

if ! command -v agy-daemon >/dev/null 2>&1; then
  echo "[pico-phone-mirror] Error: agy-daemon not found in PATH ($PATH)" >&2
  exit 1
fi

case "$ACTION" in
  status)
    echo "=== agy-daemon status ==="
    agy-daemon status || true
    echo ""
    echo "=== Scheduled jobs ==="
    agy-daemon list || true
    exit 0
    ;;
  remove)
    echo "[pico-phone-mirror] Removing watchdog job '$JOB_NAME'..."
    agy-daemon remove "$JOB_NAME" || true
    echo "[pico-phone-mirror] Done."
    exit 0
    ;;
  install)
    # Ensure background daemon is running
    agy-daemon start >/dev/null 2>&1 || true

    # Replace any existing job with the same name to stay idempotent
    agy-daemon remove "$JOB_NAME" >/dev/null 2>&1 || true

    WATCHDOG_CMD="export PATH=\"/data/user/0/com.agy/files/usr/bin:\$PATH\" HOME=\"/data/user/0/com.agy/files\"; curl -fsS --max-time 2 http://127.0.0.1:${PORT}/api/health >/dev/null 2>&1 || \"${PROJECT_DIR}/scripts/start.sh\" --port ${PORT}"

    echo "[pico-phone-mirror] Registering watchdog '$JOB_NAME' (every ${INTERVAL}, port ${PORT})..."
    agy-daemon add \
      --name "$JOB_NAME" \
      --interval "$INTERVAL" \
      --command "$WATCHDOG_CMD"

    if [ "$START_NOW" -eq 1 ]; then
      "$SCRIPT_DIR/start.sh" --port "$PORT"
    fi

    echo "[pico-phone-mirror] Watchdog installed. Use '$(basename "$0") --remove' to uninstall."
    ;;
esac
