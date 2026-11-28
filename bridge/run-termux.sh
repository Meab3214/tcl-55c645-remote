#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
termux-wake-lock 2>/dev/null || true
exec python -m uvicorn bridge.server:app --host 127.0.0.1 --port 8765
