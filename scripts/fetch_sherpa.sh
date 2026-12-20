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

echo "[fetch_sherpa] done"
