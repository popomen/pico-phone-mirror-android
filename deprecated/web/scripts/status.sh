#!/bin/sh
# Display PicoPhone Mirror runtime status, health summary, and ADB devices
set -eu

export PATH="/data/user/0/com.agy/files/usr/bin:$PATH"
export HOME="/data/user/0/com.agy/files"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
PID_FILE="$PROJECT_DIR/data/server.pid"
LOG_FILE="$PROJECT_DIR/data/server.log"

PORT="${PORT:-8787}"
while [ $# -gt 0 ]; do
  case "$1" in
    -p|--port)
      PORT="$2"
      shift 2
      ;;
    -h|--help)
      echo "Usage: $(basename "$0") [-p|--port <port>]"
      exit 0
      ;;
    *)
      shift
      ;;
  esac
done

APP_URL="http://127.0.0.1:${PORT}"
HEALTH_URL="${APP_URL}/api/health"

echo "=== PicoPhone Mirror Status ==="
echo "URL:      $APP_URL"
echo "Log:      $LOG_FILE"

RUNNING=0
if [ -f "$PID_FILE" ]; then
  PID="$(cat "$PID_FILE" 2>/dev/null || true)"
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    echo "Process:  RUNNING (PID $PID)"
    RUNNING=1
  else
    echo "Process:  STOPPED (stale PID file: ${PID:-empty})"
  fi
else
  echo "Process:  STOPPED (no PID file)"
fi

HEALTH_JSON=""
if command -v curl >/dev/null 2>&1; then
  HEALTH_JSON="$(curl -fsS --max-time 2 "$HEALTH_URL" 2>/dev/null || true)"
elif command -v node >/dev/null 2>&1; then
  HEALTH_JSON="$(node -e "fetch('${HEALTH_URL}',{signal:AbortSignal.timeout(2000)}).then(r=>r.text()).then(t=>process.stdout.write(t)).catch(()=>{})" 2>/dev/null || true)"
fi

if [ -n "$HEALTH_JSON" ]; then
  echo "Health:   OK"
  RUNNING=1
  if command -v node >/dev/null 2>&1; then
    printf '%s' "$HEALTH_JSON" | node -e '
      const fs = require("fs");
      try {
        const d = JSON.parse(fs.readFileSync(0, "utf8"));
        console.log(`  Version:        ${d.version ?? "unknown"}`);
        console.log(`  ADB:            ${d.adbAvailable ? "available" : "unavailable"} (${d.adbVersion || "n/a"})`);
        console.log(`  scrcpy-server:  ${d.scrcpyServerAvailable ? "available" : "missing"} (v${d.scrcpyVersion || "5.1"})`);
        console.log(`  Local IPs:      ${Array.isArray(d.localIps) && d.localIps.length ? d.localIps.join(", ") : "none"}`);
        console.log(`  VPN Detected:   ${d.vpnDetected ? "YES (ensure LAN bypass is enabled)" : "no"}`);
        console.log(`  Active Sessions:${d.activeSessions ?? 0}`);
      } catch {
        console.log("  Raw:", fs.readFileSync(0, "utf8"));
      }
    ' 2>/dev/null || echo "  Raw: $HEALTH_JSON"
  else
    echo "  Raw: $HEALTH_JSON"
  fi
else
  echo "Health:   UNREACHABLE ($HEALTH_URL)"
fi

echo ""
echo "=== Connected ADB Devices ==="
if command -v adb >/dev/null 2>&1; then
  adb devices -l 2>&1 || true
else
  echo "(adb not found in PATH)"
fi

if [ "$RUNNING" -eq 1 ] && [ -n "$HEALTH_JSON" ]; then
  exit 0
fi
exit 1
