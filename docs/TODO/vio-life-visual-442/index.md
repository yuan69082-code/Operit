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
| 日程 → 当天活动与随记 | 旧版把所有存档页读完才显示当天记录。一个来源读失败会拖累另一个，页间更新还可能漏掉当天唯一条目。 | 可见活动与唤醒运行记录各自在打开时锁定编号顺序。每批读取四页，找到当前日结果或读完才停。用户可继续查看更早的记录，主动刷新纳入新记录。 | 读取超过 32 条后，更新当天唯一条目，沿旧序仍能打开它的当前版。一个来源读失败时另一来源仍可读。已读部分保留并标出失败，尚在查找时不显示当天为空。 [批读取](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/AutonomyRecordPagination.kt) |
| 私域 → 休息 → 完整梦境 · 档案 → 某篇 | 列表把梦与梦过程读法及恢复状态分散。详情与醒后随记分开找，翻相邻篇需回档案。 | 按日期分组，列表显示有证据的状态。进入详情可看到已保存场景摘录、完整画面、醒后随记和上下篇。档案翻页异常时保留当前原件。 | 旧 `resume_claimed` 只证明等待执行。副机不把 `same_sleep=false` 当成已醒。无已存场景留空；梦醒随记只有明确来源才接入，可能同时关联几场梦。打开档案时冻结同助手的梦种类和编号。新增梦在刷新后出现，旧梦被同步更新仍在原位置。日期取记录的发生时间，晚到记录不冒充今天。 [梦档案](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/DreamArchivePanel.kt) |
| 空间 → 读书、共读、书房；助手房间 → 日记、资料、书架 | 「日记」原来只打开书架。书房搜索承诺大于实际搜索范围，加载或失败时也可能显示空架。房间单个摘要失败会干扰其他入口。 | 房间快捷入口进入载有真实内容的页。书房把查找范围写清楚，保留书脊，并提供可扫读的标题列表。概览返回保存滚动，独立房间读取有自己的状态和重试。 | 长标题、所有内容为空、书架加载失败、房间换另一个助手各有独立用例。资料和日记始终跟同一个助手。 [空间](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/CompanionSettings.kt) · [房间](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/AssistantRoomScreen.kt) · [阅读](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/ReadingPanel.kt) |
| 书房 → 书架 → 书的目录 → 正文或批注 → 返回 | 批注确实能打开原稿，但点返回会离开整本书。精确章节版本失败没有同屏重新读取。 | 从批注跳原件后退回批注，从正文退到目录，从目录退书架。重试仍读同一编号、版本；错误不会借其他版本显示。 | 在同一卷有两版、另一助手有同名书，并在打开旧版时模拟读取失败。确认记忆/内部状态版本入口由相应工位处理。 [书架](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/ReadingBookshelf.kt) · [目录和版本](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/StudyPanel.kt) |
| 生活、工具、我的 | 入口顺序和长列表难以快速定位，详情往返容易回顶。 | 生活按今天和留存记录分组，天气保持在前。工具扩展保留原入口，根页可回顶。手机闹钟和系统日历仍启动原 Intent。 | 没有系统日历应用时保留原失败提示。导航根页复用稳定标签，真实插件路由不重定向。聊天输入、内部状态、记忆、费用实体保持各自工位文件归属。 |

## 梦档案分页复验

+442 查询按 SQLite 行号倒序再用 OFFSET。第一页打开后插一条新梦，下一页会重复前页末条。只用行号做下一页游标也会漏读。同步或醒后复查替换了旧梦的存档行，编号仍相同，但行号已移到游标之前。

原生档案打开时冻结同助手的 `kind/id` 与原始发生时间。查询用短 JSON 前缀读取顶层时间，旧记录若把时间放在长正文之后，再按键读取该条原件。排序按原始时间，时间相同沿用归档顺序。日期筛选和逐篇阅读共用同一序列，正文仍按页读取。刷新纳入新梦，后到的旧梦仍归入实际日期。缺少日期的旧梦留在全部档案中。查询代价随该助手梦数量与少量旧格式回读增长。Web 旧列表仍使用偏移，原生与 Web 共用的详情现在按实际已存片段提供下一页。 [读取入口](../../../app/src/main/java/com/ai/assistance/operit/core/companion/DreamArchive.kt) · [存储回归](../../../app/src/test/java/com/ai/assistance/operit/core/companion/DreamArchiveBrowseTest.kt)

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

## 见棠退修逐条复验

| 编号与入口 | 改后验收和反例 |
|---|---|
| V01 私域 → 休息 → 完整梦境 · 档案 | 日期胶囊与「筛选日期」查整份当前目录。试跨午夜、同夜多页、清除空筛选、同步更新旧梦。列表两行印象取已存静态正文或第一个已完成场景。没有场景就省略。 |
| V02–V03 同一路径 → 第 8 篇 → 下一篇 | 第 9 篇关闭后应看到它所在页，长文底部仍可上下篇或返回档案。植入已保存的第 21 段，头进度仍为 20，第二页应可打开。只写了部分的第 21 段不提供下一页。第 2 页读取失败仍可返回第 1 页。 |
| V04 梦详情 → 梦醒随记 | 80 条无关随记后有一条引用当前梦的随记，可直接查到。核对同一随记引用多场梦、编号相同的其他助手、无来源旧随记、撤回、恢复前台及读取失败。查到之前显示查找状态。清除缓存后按原件可见性重读。 |
| V05 平板侧栏 → 私域 → 休息 | 展开侧栏点「私域」，收窄侧栏点有读屏名称的锁图标，均使用同一私域页。有效夜梦预定只先显示摘要，手动展开仍可编辑。 |
| V06–V07 首页 → 日程与活动 → 当天活动与随记、单个安排 | 活动、随记和日志冻结编号后仍读取各编号当前内容。片段及活动撤回在同一次提交生效，使用提交变化信号刷新读页，连续撤回时即使活动头部未升版也可更新。回前台重读。失败时清旧正文和预览。验收同时查正文与 Android 语义节点。 |
| V08–V09 空间 → 房间、书房 → 关注来源或长版正文 | 编辑已暂停来源的名称、地址、间隔后仍暂停，明确操作才改变启停。存在书房、房间、书房搜索各自的回顶。长版独立收合，其他版本与来源保留。799 个汉字后第 800 个字位为 🌱 的书房摘要，应保留完整字符。 |
| V10 日程 → 实际活动 → 安排回执 | 核实取消 0、1、2、3 条后的数字与来源，旧暂停和新回执分别显示。来源不一致、属整天的旧回执或隐藏预约均没有单预约正文。原件查看契约由栖木的 `CalendarActivityReceipt.resolve` 提供，实际点击接入及跨分支验收待独审。 |

表中设备步骤尚未在 Android 上执行。已完成 Kotlin/Compose 定向编译、离线合成 JVM、原 SQLite 查询对照和截断时间戳的真实 Gson 回退检查。两分支同时改到 `ReadingRoom.kt`，合并时复用栖木带迁移锁的 `editSource` 实现，保留本分支的书房界面和回归输入，再核对明确启停。在 `CompanionStore.kt`、`InternalStateHistory.kt` 保留两边各自授权检查与查询。

## b45ed764 复审后的第三轮

- 当天活动详情先读 P8–P1，再撤回 P0。下一页应读原编号 P0 的撤回标记。从单独的「梦醒随记」复验 W0–W8。连续撤回两片段，第二次即使头部版本未变也更新。同一界面上收起活动卡并注入刷新错误，正文和旧预览应清空。
- 梦境的关联随记先读 A，再使 offset 8 失败。A 只在重新核对通过时保留，重试仍从 8 开始。B 页可见期间撤回 A，回上一页应重新查询。旧梦缺日期可正常打开。2499 字紧接 🌱，片段无断裂。
- 书房来源旧版本第二页失败时可返回此前成功的那一页。章节或原稿读取失败后可回确切上一版。用 400 行旧版、1999 字正文、长随记核对底部收合。标题列表打开长正文后从底部关闭，返回列表原有位置。
- 预约兼容回执若明确 `saved=false`，只显示「结果暂时无法核对」。已核实取消数量与独立暂停继续各自呈现。

SQLite 验证覆盖前两类撤回的旧失败和新读页。梦档案、书房和日程另有定向 Compose 与 JVM 验证。设备、TalkBack、升级回退及全量 Gradle 待独立验证。

## 与栖木的联动界面

本节所在提交需在栖木 `d346a6997b2c5e996d6f69b40120e4f9f90ac850` 的 `ContactLedger` 与 `CalendarActivityReceipt` 可用后纳入集成。单独的第三轮视觉候选仍可独立构建。

- 空间 → 选中已绑定私聊的助手 → 主动联系记录。合成窗口先归甲，记录牵挂和 3 次未获回复，再改绑乙并选择乙。乙不继承牵挂和次数。点「查看未标明助手的旧记录」仅核查该窗口的无署名历史，显示与当前助手分开。+442 小镇账房没有生产入口，原账房组件也使用同一按助手及窗口读取的逻辑。
- 首页 → 日程与活动 → 当天活动与随记 → 展开活动 → 查看预约原件。只有实际保存的单条预约提供按钮。点击后按角色、活动片段和保存的预约原件核验，先看当时保存的内容。有变动时另展示时间表当前项，无法核对时给相应提示。取消回执、旧整日回执、跨助手及隐藏预约不据此打开正文。稳定分页也使用同一预约回执投影，技术详情不再带出旧回执里的整天计划。

联动的设备测试要在隔离构建中复验实际改绑与系统返回。两条入口都只读现有证据。
