#!/bin/sh
# Stop PicoPhone Mirror server cleanly using its PID file
set -eu

export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
PID_FILE="$PROJECT_DIR/data/server.pid"

if [ ! -f "$PID_FILE" ]; then
  echo "[pico-phone-mirror] Not running (no PID file at $PID_FILE)."
  exit 0
fi

PID="$(cat "$PID_FILE" 2>/dev/null || true)"
if [ -z "$PID" ]; then
  rm -f "$PID_FILE"
  echo "[pico-phone-mirror] Removed empty PID file."
  exit 0
fi

if ! kill -0 "$PID" 2>/dev/null; then
  rm -f "$PID_FILE"
  echo "[pico-phone-mirror] Process $PID is not running; cleaned up stale PID file."
  exit 0
fi

echo "[pico-phone-mirror] Stopping server (PID $PID)..."
kill "$PID" 2>/dev/null || true

# Wait up to 5 seconds for graceful shutdown
WAITED=0
while [ "$WAITED" -lt 25 ]; do
  if ! kill -0 "$PID" 2>/dev/null; then
    rm -f "$PID_FILE"
    echo "[pico-phone-mirror] Stopped cleanly (PID $PID)."
    exit 0
  fi
  WAITED=$((WAITED + 1))
  sleep 0.2 2>/dev/null || sleep 1
done

echo "[pico-phone-mirror] Process $PID did not exit after SIGTERM; sending SIGKILL..." >&2
kill -9 "$PID" 2>/dev/null || true
sleep 0.2 2>/dev/null || true
rm -f "$PID_FILE"
echo "[pico-phone-mirror] Force stopped (PID $PID)."
