# 语音助手（VoiceAssistant）

RK3568 Android 12 车机用的离线语音控制 APP（v3.2.2）。

- **离线唤醒**：sherpa-onnx KWS 中文模型（`wenetspeech-3.3M` int8，约 4.5MB），唤醒词 **“你好贝贝”**、**“小科小科”**
- **离线指令识别**：sherpa-onnx 流式中文 ASR（`streaming-zipformer-small-ctc-zh-int8`，约 21MB），partial 命中即执行
- **指令执行**：导航 / 音乐 / 电话 / 倒车影像 / 音量

## 支持的语音指令

| 功能 | 说法示例 |
| --- | --- |
| 导航 | 导航到天安门、去西湖、导航回家、导航去公司 |
| 切歌 | 下一首、上一首、暂停、继续播放 |
| 打电话 | 打电话给张三、拨打 10086 |
| 倒车影像 | 打开倒车影像、关闭倒车影像 |
| 音量 | 音量加、音量减、静音、最大音量 |
| 其它 | 打开音乐、打开地图、返回桌面 |

唤醒方式（可在 APP 里开关）：默认需先说 **“你好贝贝”** 或 **“小科小科”**，听到“干啥”后 8 秒内说指令；关掉“需要唤醒词”后可直接说指令。

## 实现说明

| 能力 | 实现方式 |
| --- | --- |
| 唤醒词 | sherpa-onnx `KeywordSpotter` + `assets/kws-model/keywords.txt`（拼音 token 序列，逐词可加 `:boost` `#threshold`）；KWS 加载失败时退回 ASR 谐音表兜底 |
| 语音识别 | sherpa-onnx `OnlineRecognizer` 流式 zipformer CTC int8，partial 命中即判定，不等 endpoint |
| 麦克风采集 | 因车机 audio policy 把 `AudioSource.MIC` 路由到 `AUDIO_DEVICE_NONE`，改用 root 启动常驻 `tinycap` 直接录音；**48kHz 立体声双声道平均 + App 内 3:1 降采样到 16kHz**（rk809 录音播放共用 I2S，16kHz 录音会锁死播放时钟导致所有声音消失） |
| 采集文件轮转 | `mic_capture.wav` 上限 24MB（约 125 秒），读满即停旧 tinycap、删旧文件、起新进程，防止长期运行撑爆 `/data` |
| 增益/声道校准 | 启动只读打印 `tinymix` 采集控件快照；每秒打印 `AUDIO_RMS=... L=... R=...` 便于确认主麦与校准增益；见 `scripts/audio_calibrate.sh` |
| 导航 | 目的地先经 Photon 免费地理编码（无需 Key）取经纬度，WGS84→GCJ-02，再发高德车机版 `androidauto://navi?...&lat=..&lon=..` 直达导航引导 |
| 切歌/暂停 | `AudioManager.dispatchMediaKeyEvent` 发给当前媒体会话（飞牛音乐 `com.trim.music`） |
| 打电话 | `Intent.ACTION_CALL` + `tel:`（有拨号权限直接拨，否则拉起拨号盘） |
| 倒车影像 | `su` 执行 `am start -n com.example.reversecam/.ReverseActivity` / 广播 `com.example.reversecam.REVERSE_OFF` |
| 音量 | `AudioManager` 调整 `STREAM_MUSIC` |
| 麦克风通路 | 启动时 `su` 写 `tinymix 'Capture MIC Path' <n>`（默认 1=Main Mic） |

## 编译

模型文件不入库，首次编译前先执行：

```bash
bash scripts/fetch_sherpa.sh   # 下载 sherpa-onnx JNI、ASR 模型与 KWS 模型到对应目录
gradle assembleDebug
```

推送到 GitHub 后 Actions（`.github/workflows/build.yml`）会自动下载模型并编译，
在 Actions 运行页面底部下载 `VoiceAssistant-v3.2.2-debug.apk` artifact。Release 见：
https://github.com/liuyiaaaa/voiceassistant/releases

## 安装与授权

```bash
adb uninstall com.example.voiceassistant   # CI 每次构建 debug 签名不同，升级需先卸载
adb install -r app-debug.apk
adb shell pm grant com.example.voiceassistant android.permission.RECORD_AUDIO
adb shell pm grant com.example.voiceassistant android.permission.CALL_PHONE
adb shell pm grant com.example.voiceassistant android.permission.READ_CONTACTS
adb shell pm grant com.example.voiceassistant android.permission.POST_NOTIFICATIONS
adb shell am start -n com.example.voiceassistant/.MainActivity
```

## 不接麦克风时测试指令

```bash
adb shell am broadcast -a com.example.voiceassistant.TEST_CMD --es text "导航到天安门"
adb shell am broadcast -a com.example.voiceassistant.TEST_CMD --es text "下一首"
```
