# 88633221 复审反例与第三轮验证

第三轮由 886332212708e5ec6567b5485d6a3a827d0f0176 继续，代码和测试截至 d9712c0da75d7e79a056df95b20cffe29d1304d6，起点仍为正式 +442。第一、二轮文档保留当时的测量口径。以下是工程工位的复现，独立复审待鉴湖进行。

## 从手机入口验收

| 操作与合成输入 | 旧候选 | 第三轮预期及实测 |
|---|---|---|
| 聊天气泡 → 长按消息 → 信息。Claude 兼容流先报输入 1000、读 600，再只报输出 70 | 输入和读取丢失 | 合并后 1000、600、70。SSE、JSONL 与缓冲解析均核对。只返回工具时还原一次完整调用 |
| 同一路径。DeepSeek 或硅基总 100、读 60 后报未中 70 | 仍显示 60% | 保留输入 100，冲突的读数和普通输入不进入账本，修正未中为 40 后恢复 |
| 同一路径。OpenRouter 总 100、读 40，随后写 120 或 61 | 仍保留不可能的写入 | 正、逆和重复分片都撤销冲突拆分。写入修正至 60 后普通输入为 0 |
| 同一路径。Google 和 Vertex 提示 1000、读 600、候选 70、思考 30、总计 1140，缺单列工具输入 | 原显示 1100 和 60% | 补出工具输入 40，总输入 1040、输出 100，读取占 57.69%，提示词部分仍为 60%。两种渠道的流式及普通响应通过 |
| 设置 → Token 使用统计 → 模型定价。Sonnet 4.6 设 CNY，仅填输出 98，其余留空，汇率 7。100 万一小时写入 | 错用 3.75 元 | 内置长写 6 美元换为 42 元。手填写价 9 元时仍为 9 元。再加 100 万输出则内置长写与手设输出合计 140 元 |
| 设置 → Token 使用统计。各 1000 输入的 MNN 或 llama.cpp 与远端混合，远端明报 600 | 本地 0%，合计 30% | 本地未知，远端 60%。合计读取至少 600，覆盖 1/2，不给整段命中率。普通输入计价保持 |
| 深搜 → 消息信息 → 各步。三次输入均 100，读 60、缺、60 | 错计 119、39.66%、1/1 | 读取至少 120，覆盖 2/3，已报 120/200 为 60.00%，整轮 40.00%–73.34% |
| 角色工具授权 → 激活包 → 代理调用 → 续跑。参数中有 0、false、数组和嵌套对象 | 三种协议历史对象变字符串 | Chat、Responses、Claude 按其声明恢复对象。Gemini 保留其平台声明要求的字符串。只把 use_package 排在最前时，四端点剩余两项的输入排列也稳定 |

页面入口按代码核对。真实供应商类、查询和显示函数在本机使用合成负载及替身复验，无手机截图。数字是构造样本，不代表任何人的账单。

## 核对方法与边界

1. [Claude 兼容回包、工具与断点](11-claude.md)。官方域名大小写、默认 443 及显式 443、两种 Anthropic 枚举映射到同一官方目标时核对断点。典型冲突 5→4。陌生中转的用户策略保持不变，仍可能有 5 个标记，需要中转方自行说明支持条件。
2. ProviderUsageSnapshot.kt 的 reconcileChat 和 reconcileGoogle 使用服务端给出的原始数字检查累计分片。单帧和分帧使用同一组算术约束。未命中加命中应等于输入，独立写入不能超过未命中部分。Google 依据 [GenerateContentResponse](https://ai.google.dev/api/generate-content) 及 [Vertex](https://cloud.google.com/vertex-ai/generative-ai/docs/reference/rest/v1/GenerateContentResponse) 的总量关系，先扣除提示和候选。剩余的工具和思考只有一项缺失时可以反推。若两项都缺且余数为零，则两项皆为零，提示 1000、候选 70、总计 1070 的输出为 70。若两项都缺且余量为正，或给出的数字冲突，保留可信读取并标不完整。推导的值不会被当作下一分片的原始证据。未核对具体检索服务和工具附加费。
3. TokenPriceResolver 和 TokenCostCalculator 按字段保留模型层、配置层及默认价格的原币种，分别汇总再按已设汇率换算。同样的价格数字在不同币种下不能合并。TokenStatsDialogs 重新打开已保存的空字段仍为空。旧的以零作缓存费的本地记录不修改，TokenUsageDao 的累计和时段 SQL 不把它算入读数覆盖，TokenStatsQueryService 分开处理计费和测量。未改漫游设置、上限、预留算法或记录结构。共享的 Token 估价函数现在按字段换算，混合币种时估价也可能影响漫游已用金额。漫游原有的单档写入价格、固定费用和说明文字不在此次分档统计内。
4. [深搜提交步骤](13-deep-search.md)。新版 TS 和 dist 使用同版宿主桥接，部署时需要配套。旧插件只交合计时保留输入输出，不从哨兵值反猜真实读取或覆盖率。没有改写旧聊天。
5. AIMessageManager 在查找插件前调用 EnhancedAIService.beginMessageUsage，纯文本接管不会继承上一轮的读数。MessageProcessingDelegate 对持久化通话用户文本保存回执，只有工具历史时延后到历史写入分支，避免两处重复。未持久化的播放不写回执。ChatUsageSummary 对缺少本机回执的旧值标注 ≈，不输出精确命中率。这一项只用生产代码片段和替身做分支复验，未运行完整插件注册、通话界面或设备存储。
6. [代理对象和工具声明序列](12-proxy.md)。仅在已声明对象的两个代理的 params 读取单一 JSON 对象，不改变其他工具的文本语义。没有向端点实际提交工具副作用。当前机制保留已排序项、CLI、钩子和重名的原意。

## 已执行的验证

工作目录 /tmp/operit-442-cache.19ErJUNz。各组有重复，不相加为唯一测试数。Kotlin JVM 使用现有 Android、资源、日志和环境桩。检查按以下日志分开核对。

| 本地入口或日志 | 结果 |
| --- | --- |
| bash third/test old 与 bash third/test new | 45 项中 4 个新增反例在旧版失败，新版 45/45 通过。对应 UsageFragmentConsistencyTest |
| third/price-old.log、third/price-new2.log | 63 项中 3 个币种反例在旧版失败。第一版修复使 copy(currency) 原用例失败，调整字段币种来源后 63/63 通过，含旧漫游计价测试和 MixedCurrencyPricingTest |
| venv/bin/python third/local.py、bash third/track | 内存 SQLite 使用实际累计与时段 SQL，旧本地覆盖 1 变为 0，远端明确零仍为 1。另用真实 TokenTrackingAIService 和 TokenStatsQueryService、抽取的仓库写方法、内存 DAO 测三笔写入，累计 14.40 美元，人民币输出手价覆盖时仍为 100.80 元。混合本地加远端读取 600、覆盖 1/2，未知总比例 |
| third/providers.log、third/frames.log | 八个供应商实现合编。61 项适配和计数、39 项帧解析与取消测试通过。后者包含 ClaudeCompatibleResponseTest 和新增两项真实提供商收发测试。另 45 组合成回包与 91 组 SSE，70 个有效读数全部恢复 |
| third/combined-turn.log、third/dispatch.log | ChatUsageSummaryTest 中英日每种 6/6，原 52 次回环及 7 项路由通过。新旧代码提取的 32 种插件接管和通话持久化组合通过。DeepSearchUsageTest 等 9 项另测 |
| third-proxy/compare.log 与 third-proxy/tests | 64 个回环请求，14 项测试。首发请求逐字节相同，历史只改变三个协议的目标参数类型。普通与部分手排的序列均核对 |

复审请特别检查 AIMessageManager 与 EnhancedAIService 的入口和插件桥接、MessageProcessingDelegate 的通话写入、同一 ClaudeProvider 中响应与历史两组修改，以及 TokenStatsDialogs 的空字段。Room 仍为版本 22，原有签名、实体、同步字段和回退点保持。无共享 Gradle、真实模型或设备操作。待整合窗口核验 Android 编译、Room 读写、冷启动、旧版降回、跨机同步、真实 JS 调用、通话打字与 UI 布局。未合并、发布或向私人手机安装。
