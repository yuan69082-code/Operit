# +442 缓存独立复验

起点 bf6552ec074aeb77ac338928828435f75ea7225a，独立分支 fix/vio-442-cache。第二轮代码和测试截至 37182d0317d8514b2688723dcdb163f806566a57。鉴湖的结论针对旧版，候选尚待独立复审。本页覆盖早期记录中已经变化的口径。证据来自源码、JVM、进程内假响应、回环 HTTP 和内存 SQLite。没有设备截图、供应商命中日志、实际插件调用或真实账单。

## 手机入口和三个最高优先级问题

1. 主题设置 → 聊天 → 显示消息 Token 简报。旧版任何一步缺失会把已知缓存读取抹掉。回放下表，检查气泡保留已知值。长按 → 信息 → Token 统计，展开每步。区分有用量但没报读取、全部用量缺失、明确为零。历史或其他设备没有分步记录时不能还原缺失项。
2. 模型配置 → 工具调用。在假端点对照连续轮的最终 HTTP body，切换角色、授权、工具顺序与本轮材料。声明无序时规范排序，实际调用、执行资格、参数和回执顺序维持原样。角色和权限发生真实变化时必须承认前缀变化。不得为命中率禁用记忆、检索或动态工具。
3. 设置 → Token 使用统计。已记录请求中有部分缺读数时给出下界和覆盖数。统计账本仍只记录成功且有有效用量字段的推理请求。若一整步用量消失，回看单条消息的请求数与报告数。星号标注用量、时长或费率不全。金额是按当前配置得出的估价。

### 合成回放

下表中三项大总数是复现目标。所有拆分、模型、回包和工具结果均为构造值。第二轮实际调用 OpenAIProvider，逐步添加调用与结果，核对每对 ID、请求个数和当前材料唯一性。每个流式用量尾帧重复一次。流式及普通各 26 次 POST，合计 52 次。表内简报和详情由生产 Kotlin 函数与中英日真实格式串输出，使用内存回执、模拟 Context 和 Compose 接口，不能当作截图。

| 输入、输出和返回字段 | +442 表现 | 现有结果 |
| --- | --- | --- |
| 510000 + 1825，读取 32000、33000、缺、35000、36000、37000、38000。第三步输入 90000，其余每步 70000 | 整轮 ? | 总量 511825，读取 ≥211000，缺 1/7。用量 7/7，读数 6/7，已报部分 211000/420000 为 50.23%，整轮 41.37%–59.02% |
| 同样七步，补齐第三步 34000 | 可以计算 | 245000/510000，48.03% |
| 6 次各输入 100 读 60，另 1 次输入 400 读数缺失 | 整轮 ? | 读取 ≥360，缺 1/7。已报 360/600 为 60.00%，整轮 360/1000 到 760/1000，即 36.00%–76.00% |
| 54000 + 472 或 111000 + 933，读数缺失 | ? 和 - | 54472 或 111933，未上报，缺 1/1，无百分比 |
| 54000 + 472，分别明报 0、32000 | 0.00%、59.25% | 两项均保留 |
| 只报读取 4321 和输出 933 | 无法核实完整分母 | 保留读取，输入含估算，不显示比例 |

ChatTurnUsage 只取每次正常结束的尝试。同一尝试的累计分片做覆盖合并，重复快照不累加。重试有独立编号，失败不拿旧读数补新结果。补交报告的成功请求单独列步，步骤按模型发送计，不能由工具次数反推。对输入可靠的全部步骤，已知读取和为下界，加未报步骤可读的输入上限得到上界。已知 Google 工具输入不属于提示词缓存。下界向下、上界向上保留两位小数。分母不全时不显示整轮范围。仅在读数已报且对应输入完整的子集计算已报比例。旧消息的默认零不证明缓存未命中。

## 协议与反证

- ProviderUsageSnapshot.kt、ProviderTokenCounters.kt、ChatTurnUsage.kt。Chat 和 Responses 的 prompt_tokens 或 input_tokens 已含读取。两种 details、cached_tokens、prompt_cache_hit_tokens 有多份时必须一致。DeepSeek 和 SiliconFlow 还可用可信的 miss 反算。通用中转有总数和 hit 或成对 hit/miss 时可读取，不把孤立 miss 当作命中。OpenRouter 样本总量 1000、读 600、miss 400、独立写 100 时普通输入为 300。不能把写入重复加到未命中中。分片只补输出的 1000/600/70 样本在聊天、回调和快照均保留。真实兼容端是否支持开关或是否命中未知。
- ClaudeProvider.kt、ClaudeCacheBreakpoints.kt。普通输入、缓存读、缓存写三项相加才是完整输入。20 普通 + 30 读取、写入缺失时保留读取 30，不能以 50 作为精确分母。写入总数和分档不累加，冲突留空。生成标记前先数既有断点，跳过空文本与思考块，最终直连请求核对根级和替换数组。手动顶层与自动生成断点从 5 变 4。额外的已有历史标记加三处分配共 4。外部自行构造的五个手设标记不会被擅自删除。首轮与后续差异见 [断点](3-markers.md)。
- Google、Vertex、Gemini 通用。promptTokenCount 1000 内含 cachedContentTokenCount 600，另有 toolUsePromptTokenCount 40。输入为 1040，普通输入 440。仅提示词占比 60.00%，全输入占比 57.69%。思考计入独立输出，缺少相应字段时不假定为零。参考 [Gemini](https://ai.google.dev/api/generate-content) 和 [Vertex](https://cloud.google.com/vertex-ai/generative-ai/docs/reference/rest/v1/GenerateContentResponse)。工具服务费需按具体服务核实。
- [跨行 SSE](6-sse.md) 和 [ToolPkg](8-toolpkg.md)。91 例中有效读数 600 的 70 例从旧采样的 22 例恢复到 70 例。中断、跨空行、终止后的污染均另测。插件回调缺失维持 -1，显式零保留，读 200 大于输入 100 拒用该读数。此前证实的是回调矛盾，未证实原机实际显示 200%。
- [目录和动态资料](2-prefix.md)、[声明顺序](7-tools.md)。Chat、Responses、Claude、Gemini 共 120 次发送，三项标准工具的六种排列各由六份请求收敛为一份。手排、CLI、钩子与重名保留，读取偏好失败时保留已有工具，取消仍传播。长历史 16384 预算回放中，变动材料所在末块之前的 51/52 个逻辑块一致。原生 use_package 和代理回合沿用前序记录。未移动或删减主体材料。首条消息的动态内容仍可能使 Responses 键变化，没有可用的独立不透明会话标识，保持既有算法及手填键。

## 估价、存储和回退

[Claude 官方计价](https://platform.claude.com/docs/en/build-with-claude/prompt-caching)中 5 分钟及 1 小时写入分别为输入价的 1.25 和 2 倍。仅对内置 ANTHROPIC:claude-sonnet-4-6 使用已有的输入 3、读 0.30、短写 3.75 和长写 6 美元每百万。先算写入总数乘短价，再对有证据的长写部分补差。用户设置的输入或写价继续优先，仅修改输出价时仍可计算写价。缺价与明确零分开。其他渠道、同名中转、漫游额度和预留策略未新增长写规则。旧费率表覆盖和币种准确性没有全面核账。

- 每笔 100 万写入，长写分别占 0%、40%、100% 时估价为 3.75、4.65、6.00 美元。三次合成 Claude 发送经过真实 TokenTrackingAIService、提取的 TokenUsageRepository 写方法、内存 DAO 和回执、真实 TokenStatsQueryService。三条记录、三份时长回执。累计、时段及同一时间桶均得 14.40。第二笔配置手填写价 8 后为 17.75。清空合成回执后为不完整的 15.50，再去掉该手价为不完整的 11.25。没有改漫游计费代码，漫游的原有单档估价可能与统计分档估价不同。
- 保持 Room 22，不改实体、迁移、同步、归档和签名。TokenUsageDao 新增只读投影。聊天和单笔写时长回执用现有 RequestEvidenceStore 的独立散列键，只存数字、布尔与缺失值。时长键含配置、行号、时间和写量的摘要。先写账本再附加证据，两库之间不保证原子性。缺证据时仍保留写入总量，按短价计算下界并标不完整。累计页面要读取相关 Sonnet 行和数字回执，大账本的耗时仍需设备量测。回退至 +442 无需新增降版迁移，旧版忽略额外键，无法显示部分读数和分档估价。尚未验证正式签名安装、降版、备份恢复、跨设备、重启和大规模滚动。
- SQLite 3.53.1 内存测试以相同列和 user_version 22 执行真实 DAO 查询。七笔缺一读得到请求 7、输入 1000、读 360、覆盖 6。删除整条合成记录则是 6、600、360、6。故统计页说明仅计有记录请求，消息信息另列成功步骤和用量覆盖。另以真实 evidence SQL 分两批读取 405 个数，排除同键不同命名空间、缺失和超长值。非 Room 编译或迁移测试。

## 复验清单和交接

在独立 Android 编译时段复跑 app 单测，特别是 ChatUsageSummaryTest、ChatUsageReceiptTest、ChatTurnUsageTest、TokenHitRateFormatTest、ProviderSseUsageTest、ProviderUsageFrameTest、ProviderUsageBoundaryTest、ToolPkgUsageTest、ToolDefinitionOrderTest、ClaudeCacheBreakpointsTest、CacheUsageAccountingTest、CacheWriteTimesTest、RequestEvidenceStoreTest。重新比对当前主线与候选，优先检查 EnhancedAIService 发送和补交、MessageProcessingDelegate 普通和变体保存、ChatArea 页脚、MessageInfoDialog、SystemPromptConfig 目录、CompanionContext 权限和 TokenUsageStatisticsScreen。其他工位修改同一方法时分别保留各自逻辑，勿整文件覆盖。

本工位没有可用 adb、模拟器或 /dev/kvm。未占用共享 Gradle。Linux 本地复验入口在 /tmp/operit-442-cache.19ErJUNz，依赖该工位的临时 JVM 和替身，结果互有重叠，不合计为测试总数。

| 入口或结果 | 已验范围 |
| --- | --- |
| providers/final3-run.log、providers/final3/probe.log、providers/final3/sse.log | 8 个供应商类和配套实现，61 项归一化等、29 项帧与取消、29 项跨行与取消。另有合成响应 45 例和 SSE 91 例。后两组单测含重复取消和标记样本 |
| bash turn/run2、bash turn/routes-v2、bash turn/smoke-v3、bash turn/test-locales | 19 项计数回执与比例，7 项路由，52 次回环，5 项简报测试各在中英日资源跑一轮。后者替换了 Android 和 Robolectric，保留测试请求和断言 |
| bash costing/test2、bash costing/query、bash costing/track、venv/bin/python costing/sql.py | 59 项计价、归一化及漫游回归。真实 DAO 接口与查询服务的 JVM 编译、三记录查询复验和内存 SQL。Room、Android、持久化和外围依赖为替身 |
| bash validate | 分支 Kotlin 语法、XML 格式参数及 git diff 空白检查。不能代替完整类型检查或 Android 构建 |

仅在独立审核及明镜统一集成门禁通过后才具备后续发布条件。本分支未创建 PR、合并或发布。
