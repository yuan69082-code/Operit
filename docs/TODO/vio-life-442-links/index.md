---
repository: https://github.com/yuan69082-code/Operit
branch: fix/vio-life-442-links
base: bf6552ec074aeb77ac338928828435f75ea7225a
---

# 回想、日程和房间应能核对到原件

现有回想双端索引已经记录发生过什么。私聊节选只剩消息号和时间，书房回信缺少书目。用户切换了消息版本后，当前消息可能跟当时引用不同。统一时间表返回整天计划，活动卡却只读独立预约字段。关闭内部状态后，部分情绪投影仍按自然时间流逝。

本分支负责领域事件、私域原件查询、房间只读投影、日程片段和各自测试。保持回执身份和既有数据结构，增加可选的宿主定位信息。打开原件不消费未读、不写回想、不改变时间表。房间仅接收可查的当前状态，无自动改装、预约或唤醒。

验收从最近回想、挂心的事、房间、碎碎念和书房的实际入口开始。用同编号异窗口、跨版本、跨日、取消、停钟与重启检验。移动端呈现、设备验收、发布分别交由界面工位及统一集成工位。

## 核对依据

- [Android 导航参数](https://developer.android.com/guide/navigation/use-graph/pass-data) 推荐只传定位信息，由目标页读取所需内容。
- [Now in Android](https://github.com/android/nowinandroid/blob/main/docs/ArchitectureLearningJourney.md) 采用本地存储作为可靠读取来源。参考其仓储与可观察数据流做法，项目许可证为 Apache-2.0。
- [W3C Web Annotation 文本定位](https://www.w3.org/TR/annotation-model/#text-position-selector) 区分正文中的起止位置和引用片段。此处与 SQLite 的字符位置保持一致，使用码点，另验片段摘要。
- [W3C PROV-DM](https://www.w3.org/TR/prov-dm/) 区分实体、活动和主体。回想保留事件两端与原有身份，送达、主动阅读和形成新理解分别记录。

以上资料供设计核对，没有引入新依赖或复制外部实现。
