---
branch: fix/vio-life-visual-442
base: bf6552ec074aeb77ac338928828435f75ea7225a
---

# +442 手机界面改造与验收

正式 +442 的 GitHub 合并提交签名已验证，发布标签和安装包仍指向原提交。本轮在独立工作树完成。展示沿用原有权限、数据及签名配置，梦档案另增仅供原生用户界面读取的顺序快照。候选仅供见棠独立审核及明镜集成。 [正式提交](https://github.com/yuan69082-code/Operit/commit/bf6552ec074aeb77ac338928828435f75ea7225a) · [+442 基准包](https://github.com/yuan69082-code/Operit/releases/tag/shared-v1.12.2-pc.1%2B442)

## 界面语言和参考

先看现在、时间和状态，再点原件。摘要用两三行，长文另展开，文本仍可选择。条目按当前阅读任务采用不同结构：列表用日期和标题，钟面保留原交互，安排详情保留手账纸页，书房仍可看书脊，梦档案用日期组和阅读页。导航控件用应用现有 Material3 主题及内置无障碍语义。长文中的关闭、回顶与转页原地可达。

- 平台层借用有界的 `LazyColumn`、稳定键、滚动状态、可见的点击标签和 Material 控件。把列表设为唯一纵向滚动容器，窄窗详情逐页，字号变大时操作换行。 [Android Compose 列表](https://developer.android.com/develop/ui/compose/lists) · [访问性默认规则](https://developer.android.com/develop/ui/compose/accessibility/api-defaults) · [自适应列表与详情](https://developer.android.com/develop/adaptive-apps/guides/list-detail)
- 同栈一圈参考 Now in Android 书签的加载、成功空态和有内容分支。该示例是 Apache-2.0。本轮的「尚未读到」和「已读完没有记录」是两个分别可观察的状态。 [固定版书签源码](https://github.com/android/nowinandroid/blob/2982e63cb691ad49cd009aab43dc206fee6699c2/feature/bookmarks/impl/src/main/kotlin/com/google/samples/apps/nowinandroid/feature/bookmarks/impl/BookmarksScreen.kt#L135-L146) · [许可](https://github.com/android/nowinandroid/blob/2982e63cb691ad49cd009aab43dc206fee6699c2/LICENSE)
- 产品一圈参考 Etar 的按日期浏览与按事件定位，议程两个源文件为 Apache-2.0，项目主体为 GPLv3。Fossify Calendar 的分批加载为 GPL-3.0。界面独立实现，没有引入其代码或视觉资产。 [Etar 议程定位](https://github.com/Etar-Group/Etar-Calendar/blob/3b7572b48282d88c1d23bde9c5e94b24b57832c9/app/src/main/java/com/android/calendar/agenda/AgendaListView.java#L207) · [Etar 许可](https://github.com/Etar-Group/Etar-Calendar/blob/3b7572b48282d88c1d23bde9c5e94b24b57832c9/README.md#L75-L84) · [Fossify Calendar 分批](https://github.com/FossifyOrg/Calendar/blob/731b984b9927458d26797b1d5a8da75f5ed493bd/app/src/main/kotlin/org/fossify/calendar/fragments/EventListFragment.kt#L103-L252)
- 相邻一圈参考 Fossify Notes 用笔记 ID 交还选择，项目为 GPL-3.0。书架使用既有书与章的身份读取，梦醒随记按同助手、种类、ID、版本核对已有来源，日程按实际 `activity_ids` 查活动。时间或标题相似只可辅助人识别。 [Fossify Notes 的原件选择](https://github.com/FossifyOrg/Notes/blob/be752d53759f11a01bcadd646e62abdaff330f99/app/src/main/kotlin/org/fossify/notes/dialogs/OpenNoteDialog.kt#L29-L34) · [许可](https://github.com/FossifyOrg/Notes/blob/main/LICENSE)

## 手机路径、证据和反例

| 手机怎么点 | +442 可定位的问题 | 改后看什么，继续往里核对什么 | 反证与边界 |
|---|---|---|---|
| 首页 → 选助手 → 此刻、日程与活动 | 圆环入口依赖图形。主体和时钟挤在一行。日期首读失败时仍出现正在读取，只有 日程页有实际重试。 | 主体名、当前状态、上次未完成及可访问的日程入口逐行呈现。在详情保持待发送、唤醒请求和上次失败的独立反馈。开启日程时暂停首页的同套日程轮询，返回保留根页滚动。 | 无助手、读失败、为空是不同状态。手动选助手后返回根页不被同一条活动会话流重置；活动会话真换仍按原角色。UTC 与设备时区跨午夜组合下，旧日期钟面不可冒充今日。 [首页](../../../app/src/main/java/com/ai/assistance/operit/ui/main/layout/VioShell.kt) · [状态页](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/SubjectLifePanel.kt) |
| 首页 → 日程与活动 → 日期 → 列表或钟面 | 换日读失败后日期控件会消失。文本项虽可点，排在钟面与设置之后，全部一起组成长列。 | 日期控制、今天与模式入口保持可达。列表按从昨天接续、上午、下午、晚上分段，日期胶囊置顶，不使钟面的画布手势与列表滚动竞争。当前、最近、下一段保留，多个并列时可展开。 | 320dp、200% 字号读失败仍能返回今天。DST 折返的一点半可同时显示两个不同真实时间戳。锁定惊喜仍只走既有可见投影。钟面拖动、改期提交和权限未改。 [日程](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/AutonomyClockPanel.kt) · [整理逻辑](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/AutonomySchedulePresentation.kt) |
| 日程 → 任一安排 → 当时的记录 → 长文底部 | 上下张只有第一屏能点；随记和技术回执混在长纸页。 | 选中的当天安排为纸页，上一张、下一张固定在标题下。先读安排和已有进展，再打开活动；活动片段读取失败有重试，正文底部有收起。滑过一屏后可返回顶部或关闭详情。 | 打开唯一安排后它被取消，显示该记录已变化。点空白时段才显示留白。旧快照仍能查看，实际修改依赖原计划的版本校验。 |
| 日程 → 当天活动与随记 | 旧版把所有存档页读完才显示当天记录。一个来源读失败会拖累另一个，误把没搜全当空。 | 可见活动与唤醒运行记录分开。每来源一次最多读四页，已读匹配立即可见。还没找到时可继续查，确实扫到结尾才表明当天未留存。 | 档案顺序可能和实际发生时间不同，翻过若干页无结果不意味着当天空。一个来源失败，另一来源仍可见。已读取部分保留；错误游标不会循环。 [批读取](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/AutonomyRecordPagination.kt) |
| 私域 → 休息 → 完整梦境 · 档案 → 某篇 | 列表把梦与梦过程读法及恢复状态分散。详情与醒后随记分开找，翻相邻篇需回档案。 | 按日期分组，列表显示有证据的状态。进入详情可看到已保存场景摘录、完整画面、醒后随记和上下篇。档案翻页异常时保留当前原件。 | 旧 `resume_claimed` 只证明等待执行。副机不把 `same_sleep=false` 当成已醒。无已存场景留空；梦醒随记只有明确来源才接入，可能同时关联几场梦。打开档案时冻结同助手的梦种类和编号。新增梦在刷新后出现，旧梦被同步更新仍在原位置。日期取记录的发生时间，晚到记录不冒充今天。 [梦档案](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/DreamArchivePanel.kt) |
| 空间 → 读书、共读、书房；助手房间 → 日记、资料、书架 | 「日记」原来只打开书架。书房搜索承诺大于实际搜索范围，加载或失败时也可能显示空架。房间单个摘要失败会干扰其他入口。 | 房间快捷入口进入载有真实内容的页。书房把查找范围写清楚，保留书脊，并提供可扫读的标题列表。概览返回保存滚动，独立房间读取有自己的状态和重试。 | 长标题、所有内容为空、书架加载失败、房间换另一个助手各有独立用例。资料和日记始终跟同一个助手。 [空间](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/CompanionSettings.kt) · [房间](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/AssistantRoomScreen.kt) · [阅读](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/ReadingPanel.kt) |
| 书房 → 书架 → 书的目录 → 正文或批注 → 返回 | 批注确实能打开原稿，但点返回会离开整本书。精确章节版本失败没有同屏重新读取。 | 从批注跳原件后退回批注，从正文退到目录，从目录退书架。重试仍读同一编号、版本；错误不会借其他版本显示。 | 在同一卷有两版、另一助手有同名书，并在打开旧版时模拟读取失败。确认记忆/内部状态版本入口由相应工位处理。 [书架](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/ReadingBookshelf.kt) · [目录和版本](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/StudyPanel.kt) |
| 生活、工具、我的 | 入口顺序和长列表难以快速定位，详情往返容易回顶。 | 生活按今天和留存记录分组，天气保持在前。工具扩展保留原入口，根页可回顶。手机闹钟和系统日历仍启动原 Intent。 | 没有系统日历应用时保留原失败提示。导航根页复用稳定标签，真实插件路由不重定向。聊天输入、内部状态、记忆、费用实体保持各自工位文件归属。 |

## 梦档案分页复验

+442 查询按 SQLite 行号倒序再用 OFFSET。第一页打开后插一条新梦，下一页会重复前页末条。只用行号做下一页游标也会漏读。同步或醒后复查替换了旧梦的存档行，编号仍相同，但行号已移到游标之前。

原生档案打开时只读取同助手完整的 `kind/id` 键序列。列表、上一页和详情上下篇共用这一序列，正文和卡片仍只按页加载。旧梦更新内容时保持其位置。若遇到已删或不可读的记录，页边界仍以原序列为准。主动刷新后可看到新增和新的归档顺序，日期仍标原记录。此入口需要一次与该助手梦数量成比例的键查询和排序。Web 偏移接口、主体选材顺序、同步写入、数据库结构、梦醒和续梦规则沿用原实现。 [读取入口](../../../app/src/main/java/com/ai/assistance/operit/core/companion/DreamArchive.kt) · [存储回归](../../../app/src/test/java/com/ai/assistance/operit/core/companion/DreamArchiveBrowseTest.kt)

## 交接边界

- **见棠与明镜**核对精确提交差异、触控 48dp、系统返回、320dp/200% 字号、TalkBack、深列表位置及关闭。评审先独立进行。明镜统一安排设备与构建，发布走原签名与审核门禁。
- **栖木**提供的展示数据应标明助手、原会话、时区、原件编号、当前版本、证据来源和失败状态。日程关联优先沿用 `clockItemKey`、`_calendar_date`、`_calendar_version` 与 `activity_ids`。`PrivateTime.status/userStatus` 在原规则下可能到点揭晓并写回计划，跨窗口适合消费已取得的可见投影。接入来源跳转要由用户显式点击并沿原入口授权。未知不要补成已完成或未完成。
- **知微与衡舟**拥有内部状态、记忆、费用的专用页面。通用语义可以复用 `VioSectionHeader`、`VioDatePill`、`VioBottomActions`，密集历史、来源与价格留在各自类型的详情。当前分支不连未发布的费用字段，也没有改私域和记忆模型。
- **普通空态与主体自由**。静默、留白、不公开、未执行、等待回执与读取失败在 UI 各有文字。界面不代替助手安排新任务。此次复用已保存的状态、动作和权限，未增加权限门或后台调度。

## 设备取证顺序

在明镜分配的隔离 arm64 Android 测试机或模拟器，先核对 +442 原包和确切候选构建。合成数据从正常 UI 创建，按上表分别录图；两边使用同设备、时区、字体比例与屏幕尺寸。分别保留未读失败、留白、跨日、并行安排和锁定惊喜这类反例的真实画面。不要在原用户环境覆盖安装。设备上的截图从系统截图或 `adb exec-out screencap -p` 取得，注明镜像、版本、字体比例、提交、采集时间和合成样本。

`AutonomyReadingAndroidTest` 用生产控件核对 200% 字号下的复原日期入口和长页收起。`DreamArchiveBrowseTest` 用独立测试数据库验收插入后重新翻页、覆盖旧梦更新和不同角色编号碰撞。设备批次可用 `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.ai.assistance.operit.ui.features.settings.AutonomyReadingAndroidTest`。测试调度由明镜负责。

本 Cloud 没有 SDK、`adb`、模拟器或 KVM，正式 +442 包只构建 arm64。目前未采集此批页面实机前后图。既有 CI 报告有三张旧私域页 Robolectric 原生图，且 +442 阶段单测使用 Gradle 缓存，不能视为本批设备运行。 [既有 CI](https://github.com/yuan69082-code/Operit/actions/runs/52013550357)

## 远山手机巡检复验

巡检稿 `Vio-Life-442-手机入口巡检稿.pdf` 第 2–4 页。以下是基于真实原生入口核对的四条补充，模拟样本均无用户档案、真实命令执行或模型请求。

| 手机路径 | 原因与改后 | 设备反例 |
|---|---|---|
| 私域 → 休息 → 完整梦境 · 档案 | +442 三秒重读成功只设置正文，旧错误仍遮住该正文。当前读状态与续梦动作回执分别显示。重读成功清除读错，失败保留同一页已读正文，确定缺失时清掉旧正文。 | 同一页先失败再成功能看正文。随后发生独立的续梦操作失败，读成功仍保留动作说明。切梦、切页和切助手时，旧请求不能覆盖当前页。 |
| 空间 → 选择助手 → 书房 → 写作 → 日常 → 目录 | 原书级未读数字混合新章与留言，统一跳到留言页。现在未看章节按实际章节 ID 和精确版本打开，只有未读留言才出现留言快捷入口。 | 合成书只发布 v2，无留言，直接显示 v2。v2 原稿缺失时可重试且没有已看回执。阅读完成不标其他留言已读，点击批量标记后新到留言仍保持未读。 |
| 工具 → 工具箱 → 命令执行器 → 展开长结果 | 原结果尾只有重新执行。现在底部先给「收起本条」，退出码和少量原始输出留在摘要，文本仍可选择。列表稳定键绑定结果，收起回这条摘要。 | 用 80 行虚构结果，打开后在列表头插入同毫秒、同命令的另一条。点击底部「收起本条」后保持原条身份，真实执行回调次数为零。运行中原有重执行按钮显示禁用。 |
| 我的 → 聊天记录管理 → 聊天记录批量操作 | 原计数把累计已选和筛选结果混用。现在累计、当前结果命中和筛选外数量分别显示，已选者可预览及逐项取消，零筛选结果仍能访问选集。 | 甲选择 2 条、乙只有 1 条，或筛选到 0 条。核对当前命中、筛选外数量和实际选集。用合成元数据验证预览与取消即可，不提交删除、转存或绑定。 |

Web 私域详情还存在独立的重叠请求竞态，异步旧请求能覆盖新详情的错误栏。此轮在原生路径完成读状态修复，Web 的请求归属复现单独交接。记忆详情跨助手显示旧历史由知微复核。
