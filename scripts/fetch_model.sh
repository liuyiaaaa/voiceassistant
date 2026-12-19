#!/usr/bin/env bash
# 下载 Vosk 中文小模型并放入 app/src/main/assets/model-cn/
# 用法：bash scripts/fetch_model.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/src/main/assets/model-cn"
URL="https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip"
ZIP="${TMPDIR:-/tmp}/vosk-model-small-cn-0.22.zip"

if [ -f "$DEST/am/final.mdl" ]; then
  echo "[fetch_model] model already present: $DEST"
  exit 0
fi

echo "[fetch_model] downloading $URL"
mkdir -p "$ROOT/app/src/main/assets"
rm -rf "$DEST" "$ROOT/app/src/main/assets/vosk-model-small-cn-0.22"
# 断点续传 + 重试，网络慢也能完成
for i in 1 2 3 4 5; do
  if curl -L --fail --retry 3 --retry-delay 5 -C - -o "$ZIP" "$URL"; then
    break
  fi
  echo "[fetch_model] retry $i ..."
  sleep 5
done

# 校验压缩包完整性
unzip -tq "$ZIP" >/dev/null
unzip -q "$ZIP" -d "$ROOT/app/src/main/assets"
mv "$ROOT/app/src/main/assets/vosk-model-small-cn-0.22" "$DEST"
echo "[fetch_model] done -> $DEST"
ls -la "$DEST"
