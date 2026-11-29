#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
PORT="${PORT:-8090}"
MUSIC_DIR="${MUSIC_DIR:-/storage/emulated/0/Download/Música}"

echo "================================================="
echo "  AURAWAVE — SERVIDOR MULTIMEDIA PERSONAL"
echo "  Carpeta: $MUSIC_DIR"
echo "  Local:   http://localhost:$PORT"
echo "  Wi-Fi:   http://10.0.0.243:$PORT"
echo "================================================="

PORT="$PORT" MUSIC_DIR="$MUSIC_DIR" exec node "$DIR/server.js"
