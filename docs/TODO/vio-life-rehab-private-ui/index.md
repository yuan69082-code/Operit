---
branch: fix/vio-life-rehab-private-ui
base: b5e0e1ae651bce367885c68a23ac6308e9d54db6
---

# 私域和生活 · 从一个变化找到它的来处

这是固定首版源码上的人类动线图。界面交互用虚构助手和合成记录核查，真实设备界面另验。生活里的记忆、空间里的待办和私域里的状态各有自己的记录来源。

```text
选助手 → 私域
 ├ 当前                    现在怎样 → 基础类别、采用内容 → 原规则、变化历史
 ├ 挂心的事                当前便签 → 进展、还在等 → 原文 → 已关联的当时原件
 │                        回想与后续变化 → 来源这版／后续这版 → 另看当前版
 ├ 人格与自我              已采用内容 → 来源、变化；初始人设与称呼另看
 ├ 偏好                    已采用偏好 → 什么时候适用 → 原文与历史
 ├ 关系                    这位助手的认识与感受 → 适用对象、来源、历史
 ├ 牵挂与事件              事件／重点／念头 → 某条详情 → 变化历史
 ├ 相互影响                联合记录 → 关联时的成员版本 → 现有成员查看
 ├ 打算与行动              想法、决定、方向、经历 → 操作 → 后续理解
 └ 休息                    休息状态 → 安排和待发送；梦醒随记、梦设置和梦档案另看

空间 → 私人打算 → 某条待办 → 关联事项 → 同一张待办板里的原件
首页 → 钟表 → 现在／最近／下一段 → 当次活动 → 片段、可见结果
生活 → 记忆库 → 正式记忆、版本、原话、关联
              → 本轮记忆 → 惦记、关联、偶然想起、主动看过
              → 迁移、备份与处理进度 → 今日池、草稿、未结、迁移批
     → 天气／惊喜／账本／闹钟／系统日历，各自显示自己的记录
```

## 九个私域入口

| 从哪里进入 | 原件、版本、时间及范围 | 目前能看见什么、还缺哪一段 |
|---|---|---|
| 当前 | `foundation` 是当前基础投影，`inner_family` 是已采用内容，`legacy_handoff` 是原定义、窗口值及承接。基础变化走 `foundation_history`。 | 有本机此助手的开关和当前值。区分尚未形成、已经采用和仍在运行的原规则。趋势需打开类别历史，暂停并无新观测时不可补线。[页面](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/PrivateInnerStatePanel.kt#L47) · [读取](../../../app/src/main/java/com/ai/assistance/operit/core/companion/InternalStateStore.kt#L654) |
| 挂心的事 | 便签页是方向或经历的摘要索引，保存原记录类型、编号、版本、更新时间、进展、等待和复核时间。回想按同助手和私聊读取 `origin/target`、各自版本及回想时间。 | 本批让进展和等待先露出。同一页内按更新时间排列，存储分页仍按现有顺序。明确区分回想时刻、原件时刻和当前版。抽选设置收起。还没有关联的便签如实显示。[便签索引](../../../app/src/main/java/com/ai/assistance/operit/core/companion/SubjectConcerns.kt#L88) · [回想](../../../app/src/main/java/com/ai/assistance/operit/core/companion/InternalStateHistory.kt#L525) |
| 人格与自我 | 角色卡上的初始人设与助手后续采用的人格、认识、价值和立场分别保存。已采用记录的 `adopted_at`、`version` 与来源留在私域，候选还要经过阅读及明确采用。 | 初始参考、称呼、已采用正文和候选有入口。澄清“已经收到”和“已经采用”可拆成两条时间节点，不能把初始设置登记成新理解。[页面](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/PrivateInnerStatePanel.kt#L58) · [采用](../../../app/src/main/java/com/ai/assistance/operit/core/companion/InnerStructure.kt#L119) |
| 偏好 | `inner_family=preference`，同助手的采用记录，带版本、来源、持续性、适用情境或例外。 | 已采用条目和历史可读。长期、临时、配合他人的原始字段仍主要在详情，列表无法一眼分辨。[页面](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/PrivateInnerStatePanel.kt#L65) |
| 关系 | `inner_family=relation`，按此助手的记录保存对象、称谓、感受与理解。版本属于记录本身。 | 能核对该助手的认识与来源。对方的态度没有对应证据时留空，不能从关系名称反推。[页面](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/PrivateInnerStatePanel.kt#L69) |
| 牵挂与事件 | `episode` 记录事件的理解，`focus` 是明确选择的重点，`thought` 单独保存选择、更新时间、`branch_from` 与 `origins`。版本历史按存储类与编号取。 | 回想里的已记录念头和事件有本批的当时原件入口。事件分类取回的是 `episode`，从分类详情按 `episode_category` 拼历史键会漏掉原历史，后续按真实存储类修。念头分支和待办没有通用互链，念头回看时间不会创建日程。[念头](../../../app/src/main/java/com/ai/assistance/operit/core/companion/ThoughtPool.kt#L70) · [事件读取](../../../app/src/main/java/com/ai/assistance/operit/core/companion/InternalStateStore.kt#L670) |
| 相互影响 | `union` 记录当时成员的类型、编号与版本，局部联合只在原窗口可读。 | 旧页“关联时第 N 版”按钮实际取当前成员，需分清关联时与当前，现有入口暂不扩大。结束一个联合不会结束成员。[成员界面](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/PrivateInnerStatePanel.kt#L300) · [窗口范围](../../../app/src/main/java/com/ai/assistance/operit/core/companion/InternalStateStore.kt#L714) |
| 打算与行动 | `decision`、`direction`、`experience`、`action` 和 `feedback` 各是不同记录。实际操作有声明、回执、版本，某些回执有 `activity_id`，范围由原私聊验证。 | 本批允许从已关联的回想查看决定、方向、经历和后续理解的指定版。操作、作者专属结果和实际活动还有各自界面，交接需用已投影的同域活动或回执编号，不靠标题或时间找相似项。[详情](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/PrivateInnerStatePanel.kt#L222) · [操作范围](../../../app/src/main/java/com/ai/assistance/operit/core/companion/SubjectActions.kt#L291) |
| 休息 | `SubjectLife` 和实际收件状态聚合在安排区。梦与梦醒随记有既有分开的读取路径。 | 能分别看休息、最近失败、排队与确认接收。休息到点不代表已醒。原梦与作者私记不通过回想快捷入口显示。[状态和收件](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/SubjectLifePanel.kt#L76) · [用户投影](../../../app/src/main/java/com/ai/assistance/operit/core/companion/PrivateStateView.kt#L8) |

## 生活与空间

| 想做什么 | 真实路径和凭据 | 可见缺口 |
|---|---|---|
| 看一条旧记忆、它的来源与随后变化 | 生活 → 记忆库。个人库固定在所选助手，正式记录由助手范围、UUID 与版本标识。详情有正文、关联、历史、引文，部分引文自带 `saved_version`。本轮材料另有浮现、主动读与摘要。 | 详情的历史引文与当前正文明示版本后才适合做精确跳转。待用已验证的同助手 UUID 与历史版本接口，保留当前来源与旧版来源的区分。本轮浮现只说明曾送达，不能当成采用或完成。[记忆页](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/DailyMemorySettingsButton.kt#L189) · [本轮](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/MemoryTurnButton.kt#L72) · [正式详情](../../../app/src/main/java/com/ai/assistance/operit/core/memory/DailyMemoryIndex.kt#L203) |
| 看当日记忆池和旧库迁移等在哪里 | 记忆库 → 迁移、备份与处理进度。池里的来源、草稿、待复核项、批次和正式库分别有状态。 | 现有批次首屏、草稿标题不等于原件可查。独立复核失败重导、批次分页与同版索引后再改成功说明，避免把待修索引当成可查或正式采纳。[处理界面](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/DailyMemoryTransferControls.kt#L163) |
| 看一项待办及它真连着哪项 | 空间 → 私人打算。房间待办也使用同一视图，作用域由传入的待办板决定。该板的 `linked_ids` 是明确关联，条目保留当前版本、历史、批注、进展、等待和处理回执。 | 本批可用同一张板的已有链接打开另一项，即使它在别页。删除或读不到时分别提示。自动领取与日历安排是不同记录，没有已绑定原件便不跳猜测的便签、聊天或日程。[空间入口](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/CompanionActivityPanel.kt#L73) · [按编号读取](../../../app/src/main/java/com/ai/assistance/operit/core/tasks/TaskBoard.kt#L87) |
| 看今天哪段在进行、做到哪一步 | 首页 → 钟表。日程项的 `activity_ids` 打开可见活动，再读片段与操作结果。生活页的系统日历与此数据不同。 | 由已存投影显示现在、最近和下一段。私密未揭晓内容沿用日程的可见投影，活动自述与实际结果分别核对。天气、惊喜、账本、闹钟、系统日历没有可靠的通用原件链接。[日程摘要](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/AutonomyClockPanel.kt#L260) · [活动链接](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/AutonomyEventNotes.kt#L25) · [生活页](../../../app/src/main/java/com/ai/assistance/operit/ui/main/layout/VioShell.kt#L252) |

## 合成验收

- 用同一助手的虚构便签记录「修伞店已收件」「等店家短信」。打开私域的「挂心的事」，能看到进展、等待与时间；看原文后沿已保存的关联打开念头第 2 版。设置在列表后展开，原入口仍可编辑。
- 在回想页用同编号第 4、3、2 版。点击「查看来源这版原件」要显示第 2 版和那一版的时间，「另看当前」单独显示第 4 版。「筛选这条来源的回想」只换回想列表。换助手、另一局部窗口、群聊、撤回、梦境、另一档案同名、无引用均跑反例。
- 源待办保存同一张板另一页的真实编号。预览后返回源项，原筛选和页码保留。另一块板复用相同编号、目标已删除及临时读错分别验收。预览不会变更待办状态、派发、领取或安排提醒。

版本筛选使用既有分页，逐页继续找当时版，也可以显式查看当前版。合成图仅说明改动和点击位置。Android 的字号、滚动位置、系统返回和 TalkBack 在设备验收时分别核查。
