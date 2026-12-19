# 语音助手（VoiceAssistant）

RK3568 Android 12 车机用的离线语音控制 APP。

- **离线语音识别**：Vosk 中文小模型（`vosk-model-small-cn-0.22`，约 44MB），不联网也能识别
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

唤醒方式（可在 APP 里开关）：默认需要先说 **“你好小车”**，8 秒内说指令；
关掉“需要唤醒词”后可直接说指令。

## 实现说明

| 能力 | 实现方式 |
| --- | --- |
| 语音识别 | Vosk 离线 ASR，16kHz 单声道 PCM |
| 导航 | 目的地先经 Photon 免费地理编码（无需 Key）取经纬度，WGS84→GCJ-02，再发高德车机版 `androidauto://navi?...&lat=..&lon=..` 直达导航引导（不带坐标只会打开地图/需要手点） |
| 切歌/暂停 | `AudioManager.dispatchMediaKeyEvent` 发给当前媒体会话（飞牛音乐 `com.trim.music`） |
| 打电话 | `Intent.ACTION_CALL` + `tel:`（有拨号权限直接拨，否则拉起拨号盘） |
| 倒车影像 | `su` 执行 `am start -n com.example.reversecam/.ReverseActivity` / 广播 `com.example.reversecam.REVERSE_OFF` |
| 音量 | `AudioManager` 调整 `STREAM_MUSIC` |
| 麦克风通路 | 启动时 `su` 写 `tinymix 'Capture MIC Path' <n>`（默认 1=Main Mic） |

## 编译

模型文件不入库，首次编译前先执行：

```bash
bash scripts/fetch_model.sh   # 下载并解压到 app/src/main/assets/model-cn
gradle assembleDebug
```

推送到 GitHub 后 Actions（`.github/workflows/build.yml`）会自动下载模型并编译，
在 Actions 运行页面底部下载 `VoiceAssistant-v1.0-debug-apk`。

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
