---
repository: https://github.com/yuan69082-code/Operit
branch: feat/call-live-conversation
base: 05a8d29
---

# 通话的实时理解与播放

保留已有语音和视频入口、接听、主模型、工具和历史。解决逐句等整段音频、按声音长短抢话、摄像头错过短动作、打断后缺少播放进度和长时间只能等待等问题。

1. [流式发声](01-speech.md)
2. [本机字幕和插话意图](02-intent.md)
3. [短期画面](03-camera.md)
4. [播放进度和未讲完的话](04-playback.md)
5. [自然回应](05-listen.md)

本地 JVM 循环覆盖语音、视频、排队文字、允许或拒绝插话、跨句和挂断清理。模拟失效的保护条件会触发断言。设备回声、字幕准确度、网络和服务发声需按设备实测。
