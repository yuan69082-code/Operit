# 手机验收与交接

> 第一轮样本与操作入口。最终还展示已报部分和整轮区间，统计页补充覆盖说明。鉴湖的另一组 511825 样本和最终验收值见 [审核对照](9-review.md)。

下列均为合成。未查看园园的历史、令牌、手机数据库或真实账单。JVM 方法测试不能证明手机布局、服务端命中、真实消费或主观效果。

## 手机上怎么验

1. 在主题设置 → 聊天 → 显示选项启用“显示消息 Token 简报”，保存后返回聊天。接入测试机本地的假服务，分别回放下表。正常文字回复下方保留总量、输入、输出，读数不齐显示已知下界和缺失步数。关掉简报后不读取气泡回执，长按信息仍可单独查看。
2. 长按消息 → 信息 → Token 统计 → 查看各步明细。对比每步读、写与输入输出，报告补交有单独标签。一个请求可能含多个工具，步数按模型请求区分。工具回执只能按原 ID 在下一轮交回，不能为统计再次执行。没有上报的写入不能据此宣称没有收费。
3. 重生成一条回复，来回切换版本，关闭重开、切换会话、测试取消与分段回复。ChatMessage、消息实体、变体、归档和同步字段保持 +442 的约定。没有本地记录时保留原有数值或显示无记录，不替旧默认零断言一个 0.00%。
4. 从模型配置的自定义参数核对已有根级 cache_control 及 stream_options。启用前先用假端点或请求捕获确认，不能为验收直接向真实服务发请求。自定义角色撤掉全部外部来源后，工具清单不再声明执行器已经拒绝的 package_proxy。重新授权后原调用链完整。主体内容、工具说明、顺序优先级和选择权均不为缓存而删减。

## 合成对照

表内 511825、54472、111933 是总量。实际页面的任一条旧消息都不能从总量反推输入、上报步骤或使用的模型。用相同假服务分别跑流式与非流式，旧版 50 次、本版 50 次 HTTP POST。每个流式请求重复同一尾帧两次，不能重复累加。另按这些数字是输入量的假设单独重跑本版 50 次。旧版使用 +442 供应商、sumKnownCache、格式化函数和原资源，修复版使用当前生产发送器、ChatTurnMeter、回执编解码和 turnSummary，以及三个语言资源的实际格式串。用内存存储、Android 和 Compose 桩替代设备层。工具结果按脚本插入，不实际执行工具。

| 总量与请求 | 旧版缓存读与占比 | 新版缓存读与占比 |
| --- | --- | --- |
| 511825，输入 511755、输出 70，七步缺第四步 | ? 与 - | ≥360000 · 缺 1/7 步，不给比例 |
| 770，输入 700、输出 70，六次各报 60 | ? 与 - | ≥360 · 缺 1/7 步，不给比例 |
| 511825，七步都报读数 | 430000，84.02% | 430000，占输入 84.02% |
| 54472，普通单步无缓存字段 | ? 与 - | 未上报 · 缺 1/1 步 |
| 111933，明确报零 | 0，0.00% | 0，占输入 0.00% |
| 111933，上报 70000 | 70000，62.54% | 70000，占输入 62.54% |
| 只报读取 4321 和输出 10 | 缓存显示 ? | 读取 4321，输入标记 ≈，不给比例 |

每一步先按成功的 attempt 取最终快照。总输入覆盖所有步骤且大于零、每步读数都明确且无计数溢出时，整轮读占比才是 Σ读取 / Σ输入，向下取到 0.01%。不取各步百分比平均值，不除以输出或输入输出合计，也不对缺报步按 0 计算。已知读写分别求和，分开计覆盖步数。缺失的整步分项不通过估算补入账本。≈ 表示本地估算或不完整数量。Gemini 的独立思考量缺失时仅能展示已见候选。Claude 总输入应含普通输入、读和写三项。重试、切换和终止异常另查原账本，失败尝试是否收费须查供应商。

## 代码与反证

- EnhancedAIService.sendMessage、processToolResults 及 requestStateReportRepair 共享本次执行的计数器。报告纠正每次正常收完的请求单计一项，不改变纠错策略或工具调用。旁路标题、独立后台任务不并入聊天气泡。OrderedModelService 把各路从 1 开始的 attempt 映射到当前发送的独立编号。模拟 A 已报 900、读 800 后失败，B 成功无上报且估算输入 100。新观察器接旧路由实测错误拿到 900，修复后得到估算 100、读未知。此对照证明接线风险，不能认定旧手机使用过这一路由。
- MessageProcessingDelegate 写入前一次性取不可变快照，普通消息与分段共享同一个回执，重生成按发送时刻隔离。中断快照保留已完成步骤，未完成的活跃请求不取失败缓存。ChatUsageEvidence 在现有 RequestEvidenceStore 的 DIAGNOSTICS 命名空间按键读写。键由会话、发送时间、输入输出及旧计数的摘要组成，值只有数字、空值和布尔标识。无正文、工具参数、用户名或密钥。用量回执不另建表，不写到会话同步。与原诊断数据具有相同的本地存储生命周期。没有额外跨设备同步或历史补账。
- 本地记录缺失、损坏或无法读写时不能阻断聊天。聊天的原 cachedInputTokens 保留“完整可信值或 -1”的约定。旧客户端读不到下界，原理上无法从一个 -1 还原所有步骤。回执按精确键读取，冷启动和滚动时的 SQLite 代价仍需在测试机量测。同一会话相同毫秒、所有旧统计值也完全相同的记录可能同键，现有会话串行发送下尚未复现。
- ChatArea 只动 MessageFooterBar 的传参与 Token 简报。MessageInfoDialog 只替换 Token 内容。ChatUsageSummary、TokenHitRateFormat 与独立三语资源负责显示，不改其他工位的导航和主题。对 Android 设备需补看长文本换行、窄屏、大字体、滚动、重生成及明细可读性。当前隔离 Linux 环境没有 adb、Android 模拟器、/dev/kvm，未安装到个人手机，没有原生截图。未使用共享 Gradle。

## 可复核测试

- 分支内 ChatUsageSummaryTest 含合成 OkHttp 拦截器、每次历史和工具 ID 检查、同聊天重生成与跨会话隔离、显式零和旧记录。另有 ChatTurnUsageTest、ChatUsageReceiptTest、TokenHitRateFormatTest、ModelRoutesTest、ProviderUsageFrameTest、ProviderUsageBoundaryTest、ChatStreamUsageTest、ClaudeCacheBreakpointsTest 和 CompanionCapabilitySnapshotTest。请在独立编译时段用正常的 app 单测任务运行这些类。ChatUsageSummaryTest 需要项目 Robolectric 与真实资源。
- 本工位 Kotlin JVM 2.2.21 离线子集，计数、编码、比例 19 项通过，路由 7 项通过，简报与回执 3 项通过。路由用简化租约、Context 和动态代理。简报用内存存储和资源、Compose、Android 桩替代 Robolectric，14 次请求直接由 OkHttp 拦截器应答。另有供应商组 77 项、开关 3 项、断点新增 5 项的合跑，现有 ClaudePromptCacheBoundaryTest 另验。目录与快照组 17 项。各组有复测，不按轮次加总。Kotlin PSI 和 XML 一致性检查有效范围仅限语法及格式，完整 Android 编译和手机取证待明镜排期。
- 原工位目录 /tmp/operit-442-cache.19ErJUNz。顺序是 bash turn/pre-ui、bash turn/smoke、bash turn/test-render、bash turn/run2、bash turn/setup-route、bash turn/routes、bash validate。合成捕获见 turn/display-before.log、turn/display.log 和 turn/display-input.log。各组脚本对应 streams/run、marks/run、prefix/rerun 及 providers/report.md。脚本依赖临时 JVM 和本地替身，跨工位请按分支内测试类和上表重放。
- 鉴湖独立审核待完成。合并冲突重点是 EnhancedAIService 的消息执行上下文、发送和工具续跑回调、纠错发送、代理注册判断，MessageProcessingDelegate 的取消、普通完成、变体保存，ChatArea 的页脚调用及 MessageInfoDialog 的 Token 卡片，SystemPromptConfig 的目录循环与 CompanionContext 的快照比较。仅明镜整合，未审核不得合并或发布。
