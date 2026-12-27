# 从记忆到当时的原话和后续

+442 的「生活 → 记忆库」先展示收集开关、设备、传输和存储统计，再显示正文。历史详情只取 `memory.text`，本机修订的快照却将原文存为 `content`。旧版的引文也可能排在本次修订的原话之前。现在按同助手、同记录、同版本核对来源。人在手机上翻阅不写入主体的回想记录。

## 手机查阅

1. 在「生活 → 记忆库」选择个人助手。已启用当日记忆库的助手直接进入「纪念册」。未启用时保留原库和原设置入口。群聊、固定查看、整理设备和暂停开关继续沿用原有归属
2. 搜索标题、正文或主题词，点「选日期」按助手记忆时区的发生日筛选。默认按登记时间排序。可单独查看经历、历史迁入、受保护、已沉底及未留日期的记录。「约定账本」列出正式记忆里已有的约定和账目，支持按未结、已结、待核实筛选。它不改个人账本，也不创建提醒
3. 点一张卡片读全文。标题、主题词、正文和引文分别展示。只有来源属于本助手的个人会话、作者是用户、保存的位置与引文逐字相符时，才标为「你的原话」。迁入内容标为历史陈述，日期不详时不显示 1970 年，旧档案可分片核对
4. 在原文页点「上一篇」「下一篇」可跨页连续阅读，「收起」回到列表。关系、修订历史和回想都从当前记录进入。旧版缺失时保留提示，点「另看当前记录」才打开现在的版本。复制核对仍带编号和版本，正文区把技术字段收在详情里
5. 点「本轮记忆查看」核对系统提供、搜索返回、具体打开和回复节选。最近一次实际打开的原件单独列在开头。点「私域 → 挂心的事 → 回想与后续变化」或便签的原件与关联，也可直接查当时的记忆。来自私域的入口在读取前后核对助手及当前个人窗口。只有真实回想记录或明确的状态关联才显示后续。没有后续记录时不推断忽略、同意、遗忘或已经执行
6. 点「整理与备份」调整收集、整理时间、设备和旧档案。存储用量统计按展开读取，关键词切换不重复扫描向量和文件。今日池和迁移登记的复核见[今日池说明](02-pool.md)

## 读取边界

[MemoryJournal](../../../app/src/main/java/com/ai/assistance/operit/core/memory/MemoryJournal.kt) 按 `dm_record` 与 `dm_search` 同助手、同记录、同版取交集。每页展示 12 条，再取 1 条判断能否向后翻。来源关联批量查当前页，历史证据仍在原库。日界取本地这一天和下一天的起点，日历控件中的 UTC 零点只表示选中的公历日期。页面没有新增索引和数据库迁移。并发写入时按偏移量翻页仍可能移动位置，可重新查询。

[JournalArchive](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/JournalArchive.kt) 先核对同助手已发布的最新版本，再按引用指向的版本读取。兼容本机 ObjectBox 快照和还原的历史快照两种已有格式。当前版的状态关联与故事关系不覆盖到旧版。回想只查询该助手当前私聊窗口该条记忆的事件，每页读取 8 条后筛出所查版本。查到别的修订时可继续翻页。可打开的念头、经历、决定或结果沿用原来的 PrivateRecordReference 和 PrivateStateView。

[MemoryAttention](../../../app/src/main/java/com/ai/assistance/operit/core/memory/MemoryAttention.kt) 只在无话题的续问中优先接续上一轮最后一次有版本的成功 get。仍从当前已发布正文读入，不沿用旧摘录。其他搜索结果不会被当成同一事件的后续。明确点名、仅搜索、无可接续内容、自然浮现、同窗口、一天及近八轮范围仍按原路径处理。当前摘录的证据键先按修订版本筛选，再维持原四点上限。没有新增模型请求、定时任务、行为命令或令牌额度。

## 合成验证

- 两位助手使用同一蓝伞故事。旧导入有同义词、精确词和久远记录，另有新更正、花盆干扰以及另一位助手的相同标题。普通提问首轮仍取新更正和精确词，十轮里三个相关旧条目都得到过位置。96 条弱匹配没有挡住精确结果。向量探针第一次读 8192 项，第二次读余下 9 项命中唯一同义项，未声称首次就能发现
- 检索返回四篇，明确打开第二篇后问「然后呢」。取实际 CurrentRequestContext.finalizeBoundRequest 末条用户消息，改前带 new、literal、syn，改后只带 literal，保留版本与证据定位。4096 预算下宿主估算总量从 1125 变为 641，两个样本的预算省略均为零。这里没有联网发送，也未观察真实模型采纳
- 四个旧证据点排在唯一当前点之前时，改前四个位置都给了旧点。改后当前材料只取有效的一点，完整历史仍有五点。定向测试还覆盖重复引文、表情占两个 UTF-16 单元、错位、旧版、本机与恢复两种历史、未确认发布、跨助手、跨私聊、跨日、旧版更正、同日 23 小时和第 13 条跨页
- Robolectric SDK 35 原生绘制合成组件，检查普通宽度与 320 dp 大字。最早一轮顶栏被裁切，分类横向滚动难发现，现使用可换行分区及下拉筛选。搜索结果太长时曾把真正打开的条目挤出对话框，现把最近核对放到顶部。组件只使用合成服务及局部数据库，不覆盖应用导航、设备权限、真实双机同步和系统文件选择器

## 对照的实现

- Google [Now in Android 文章卡片](https://github.com/android/nowinandroid/blob/main/core/ui/src/main/kotlin/com/google/samples/apps/nowinandroid/core/ui/NewsResourceCard.kt#L264-L304) 分开展示发布日期和主题。[书签页](https://github.com/android/nowinandroid/blob/main/feature/bookmarks/impl/src/main/kotlin/com/google/samples/apps/nowinandroid/feature/bookmarks/impl/BookmarksScreen.kt#L159-L205) 将列表状态与动作分离。本次借用这些组织方式，使用项目已有 Material 组件。上游为 [Apache 2.0](https://github.com/android/nowinandroid/blob/main/LICENSE)
- [Android DatePickerState](https://developer.android.com/reference/kotlin/androidx/compose/material3/DatePickerState) 明确日期按 UTC 零点表示。[Compose 状态保存](https://developer.android.com/develop/ui/compose/state-saving) 建议仅保存恢复画面所需的最小状态。这里只保存分区、排序和日期等条件，不将引文写入可恢复状态
- [SQLite 对分页代价的说明](https://www.sqlite.org/rowvalue.html#scrolling_window_queries) 指出偏移越大跳过行越多。已有查询保留稳定的编号次序及逐页读取协议，深页成本仍需在真实规模的授权测试库里量测

[DONE]
