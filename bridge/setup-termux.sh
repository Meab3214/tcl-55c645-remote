#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
pkg update -y
pkg install -y python python-cryptography openssl libffi
python -m pip install --upgrade pip
python -m pip install -r bridge/requirements.txt
printf '\nاكتمل التثبيت. شغّل bash bridge/run-termux.sh ثم افتح http://127.0.0.1:8765\n'
