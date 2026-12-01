# 原方案逐项验收对应

本文件记录检查入口，不以清单本身冒充通过。最终自动化状态以 PR #93 当前提交的 CI 为准；真实模型与设备行为单独列明。

| 原要求 | 实现与验证入口 |
| --- | --- |
| 压缩后四点吃饭、隔月肠粉加蛋和绕路 | MemoryHistoryIntegrationTest、ActivityContinuityEntryPointsTest；原文线索和历史内容参与检索，摘要以外细节有具体来源 |
| 更新保留旧内容、实际原因、纠错区别于改变 | MemoryExtractionTransactionTest 的来源、修改和手动纠错用例；MemoryHistory.snapshot/page/recall |
| 多条合并仍可追溯来源与旧ID | mergeRetainsExactSourcesReasonsAndLinksAndCorrectionIsNotAChangedPreference、MemoryHistoryIntegrationTest 的导出/重载用例 |
| 旧资料增量接入，不补造过去 | legacyBackfillNeedsBothOriginalWindowAndExactText；没有原窗口或逐字依据保留未核实标识 |
| 五轮同事只计一次，真实再发生另计 | ExperienceContinuityEntryPointsTest 的五轮、重复和实际再发生；具体来源指纹同时防改ID重复 |
| 同条消息两件事、同名不同人 | separateExactAnchorsAllowTwoEventsInOneMessage、personOverviewTracksChangeAndCannotSwitchToAHomonym |
| 重要单次、解释、修复和正向经历 | ExperienceContinuityEntryPointsTest；没有次数门槛，不设固定原谅或加怒结果 |
| 事实与理解、记录时间与事件时间 | ExperienceContinuity、ExperienceTrajectory；未提供真实发生时间则保留未知，旧观察与当前理解分别保存 |
| 人物、偏好和长期事情有变化过程 | subject/trajectory 存在已有 experience，人物用例跨窗口核对当前与旧理解，长文本不遮掉历程 |
| 最新理解与情绪、需要、关系、价值、方向相互影响 | newUnderstandingEmotionsAndDirectionInfluenceEachOtherAndPersistWithoutReplay，加原 InnerInteractions/SubjectReports 回归；实际采用后新增回写收据 |
| 常驻本意保护、进度持续、明确修订 | SubjectConcernsEntryPointsTest；新话题不改本意，明确修订先读详情和版本 |
| 想做、安排、实际动作与结果区分 | SubjectConcernsEntryPointsTest.fiveRoundsConnectAttentionStateRealExecutionFeedbackAndLaterChoice，加原行动反馈回归 |
| 大量命中按问题选取，相关时间跨度 | RecallPlanTest、SubjectRecall、普通记忆与原聊天入口；仅在相关候选中选跨度，不强塞旧事 |
| 标题、摘要、原文节选与全文区分 | MemoryExtractionGuardTest、SubjectConcernsEntryPointsTest 的索引/全文用例、read_level 与 full_text_tool |
| 多入口重复、预算、下轮仍可再读 | SubjectMaterialBudgetTest、MemoryRequestSelectionTest、desktop/test/memory-injection.test.cjs；只合并同证据且含义完整覆盖的投影 |
| 重启、并发、取消、失败不半写 | MemoryExtractionTransactionTest 的重启重试、8路并发、实际嵌入准备期间取消和非法关系事务回滚；InternalStateStorageIntegrationTest |
| 不同助手、窗口与群聊边界 | 原 ActivityContinuity/SubjectConcerns/群聊权限回归，沿既有归属与可见性校验；不开放新的跨助手读权限 |
| 找到、选中、实际请求材料、回写成功或失败可区分 | RecallEvidence、MemoryRequestSelection 决策、RequestDiagnostics 的 memory_writeback/subject_writeback 收据；诊断旁路不重复塞进模型请求 |
| AI 知道规则、用途、如何读详情和提交变化 | SubjectReportInstructions、LifeUnderstandings.instructions、ExperienceContinuity.instructions、实际增强记忆工具元数据与JS桥接 |
| 成本与取舍 | 有界投递及索引线索、增量轨迹、不新增默认LLM请求；存储和检索成本增加，不承诺总Token下降 |
| 真实模型连续交流 | 尚未在用户设备与所选模型上执行；以上回报用例为模拟模型输出，不能据此宣称模型每次会自然正确回忆 |

第一轮 CI 在新增事务用例发现 ObjectBox detached 关系和延迟加载版本问题，已据失败日志修正；通过状态必须再看修正后同一提交的复验，不沿用旧结果。

第二轮（294）运行2360项：2353通过、6跳过、1失败。两处存储修复及新事件/选择测试已通过。唯一失败经原始XML核对是旧测试仍要求具体查询凑满8条，实际正确只返回1条相关旧事；按本次“不填无关内容”要求更新断言，同时继续核对真实细节、原文和助手隔离。第四批新增检查仍需最终同提交回归。
