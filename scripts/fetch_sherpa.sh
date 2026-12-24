#!/usr/bin/env bash
# 下载 sherpa-onnx Android JNI 库与中文流式 ASR 模型，放入工程对应目录。
# 在 GitHub Actions（云端可直连 GitHub Release）里执行；本地网络不通也能编译。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMP="$ROOT/.sherpa_dl"
mkdir -p "$TMP"

VER="2.0.4"
AAR="sherpa-onnx-static-link-onnxruntime-${VER}.aar"
AAR_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${VER}/${AAR}"
MODEL="sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01"
MODEL_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/${MODEL}.tar.bz2"

echo "[fetch_sherpa] download AAR"
curl -L --fail --retry 5 --retry-delay 3 -o "$TMP/$AAR" "$AAR_URL"

echo "[fetch_sherpa] extract arm64 JNI libs"
mkdir -p "$ROOT/app/src/main/jniLibs/arm64-v8a"
unzip -o -j "$TMP/$AAR" 'jni/arm64-v8a/*.so' -d "$ROOT/app/src/main/jniLibs/arm64-v8a" >/dev/null
ls -lh "$ROOT/app/src/main/jniLibs/arm64-v8a/"

echo "[fetch_sherpa] download Chinese streaming ASR model (int8, ~21MB)"
curl -L --fail --retry 5 --retry-delay 3 -o "$TMP/$MODEL.tar.bz2" "$MODEL_URL"
tar -xjf "$TMP/$MODEL.tar.bz2" -C "$TMP"

echo "[fetch_sherpa] install model into assets/asr-model"
mkdir -p "$ROOT/app/src/main/assets/asr-model"
cp "$TMP/$MODEL/model.int8.onnx" "$ROOT/app/src/main/assets/asr-model/"
cp "$TMP/$MODEL/tokens.txt"      "$ROOT/app/src/main/assets/asr-model/"
ls -lh "$ROOT/app/src/main/assets/asr-model/"

# 模型包自带的中文测试音频，供车机端到端自测（随 artifact 一起上传）
mkdir -p "$ROOT/test_wavs"
cp -f "$TMP/$MODEL"/test_wavs/*.wav "$ROOT/test_wavs/" 2>/dev/null || true
ls "$ROOT/test_wavs/" | head -10

# 中文 KWS 唤醒模型（wenetspeech-3.3M mobile int8，三件套约 4.5MB）
# 只复制 KWS 必需的 3 个 onnx + tokens.txt；keywords.txt 由仓库 assets 提供，不覆盖
KWS_MODEL="sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile"
KWS_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/${KWS_MODEL}.tar.bz2"
echo "[fetch_sherpa] download KWS model"
curl -L --fail --retry 5 --retry-delay 3 -o "$TMP/${KWS_MODEL}.tar.bz2" "$KWS_URL"
tar -xjf "$TMP/${KWS_MODEL}.tar.bz2" -C "$TMP"
mkdir -p "$ROOT/app/src/main/assets/kws-model"
KWS_SRC="$TMP/${KWS_MODEL}"
cp "$KWS_SRC/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx" "$ROOT/app/src/main/assets/kws-model/"
cp "$KWS_SRC/decoder-epoch-12-avg-2-chunk-16-left-64.onnx" "$ROOT/app/src/main/assets/kws-model/"
cp "$KWS_SRC/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx" "$ROOT/app/src/main/assets/kws-model/"
cp "$KWS_SRC/tokens.txt" "$ROOT/app/src/main/assets/kws-model/"

# 校验 keywords.txt 里每个拼音 token 都在 tokens.txt 中，避免产出加载即失败的 APK
python3 - "$ROOT/app/src/main/assets/kws-model" <<'PY'
import sys, os
d = sys.argv[1]
toks = set()
for line in open(os.path.join(d, "tokens.txt"), encoding="utf-8"):
    parts = line.strip().split()
    if len(parts) >= 2:
        toks.add(parts[0])
bad = []
for line in open(os.path.join(d, "keywords.txt"), encoding="utf-8"):
    line = line.strip()
    if not line:
        continue
    kw = line.split("@", 1)[0].strip()
    for t in kw.split():
        if t not in toks:
            bad.append((line, t))
if bad:
    print("[fetch_sherpa] ERROR: keyword token missing in tokens.txt:", bad)
    sys.exit(1)
print("[fetch_sherpa] keywords.txt token check OK")
PY
ls -lh "$ROOT/app/src/main/assets/kws-model/"

echo "[fetch_sherpa] done"
