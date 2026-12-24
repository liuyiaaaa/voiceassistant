#!/usr/bin/env bash
# P1 采集链路只读诊断脚本（不修改任何系统音频设置）
# 用法（root shell，先停掉语音助手服务避免 tinycap 被占用）：
#   adb shell 'su' 后执行 sh /data/local/tmp/audio_calibrate.sh
# 或查看 App 实时日志里的 AUDIO_RMS L=... R=... 即可判断左右声道能量。
set -u

echo "=== 1. 当前 tinymix 采集相关控件（只读） ==="
tinymix | grep -i -E 'capture|mic|alc|volume' || true

echo ""
echo "=== 2. 连续打印 8 秒 App 采集 RMS（需语音助手服务正在运行） ==="
echo "    另开一个窗口对着主麦说话，观察 L/R 哪一路明显更大："
echo "    adb logcat -s VoiceAssistant:D | grep AUDIO_RMS"
echo "    若 L 恒为 0 而 R 有值，说明主麦在右声道，可改 VoiceService.kt 取右声道或调整 micPath。"

echo ""
echo "=== 3. 增益校准参考（仅供人工确认，脚本不会自动执行） ==="
echo "    tinymix                              # 列出全部控件与可选值"
echo "    tinymix 'Capture Volume' <值>        # 调高/调低采集增益，调完重复第 2 步看 RMS"
echo "    tinymix 'Capture MIC Path' 1         # 1=Main Mic 2=Hands Free Mic 3=BT Sco Mic"
echo "    ALC 会自动压限，KWS/ASR 一般建议增益适中、说话时 RMS 峰值不削顶（< 30000）"
