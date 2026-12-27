# +442 Claude 与 OpenRouter 请求断点验证

基线为 `bf6552ec074aeb77ac338928828435f75ea7225a`。证据分为 S（项目源码和官方规范）、L（合成 JVM 和回环 HTTP）及 U（线上、账单或设备尚未验证）。所有位置均在 `app/src/{main,test}/java/com/ai/assistance/operit/api/chat/llmprovider/`，另有注明的配置入口。

## 先看三项

1. **Claude 直连存在自动与显式断点冲突，优先级高。** L 复现 `ClaudeProvider.kt` 的工具、系统、固定历史和末消息四个显式标记，再启用用户自设根 `cache_control` 会共发五个标记。另有末块 TTL 不同或短 TTL 在长 TTL 之前的情形。S 官方规范列出 400 风险。修复后保留手设根和可共存前缀，典型请求 5→4。没有向线上发送错误请求。
2. **OpenRouter 的 Claude 只设自动缓存时缺少可复用的固定历史断点，优先级中。** L 改变当前宿主时间，消息共同前缀为 62 条。原请求只设根，当前内容变动可能无法找到旧写入。现在仅对确认已启用、标准官方 Chat、可查明当前轮边界的请求补两个同 TTL 显式断点，消息正文、尾部范围和根键不变。默认仍为 0。该改动可能改变实际读写分布，没有观测到线上命中或扣费。
3. **Claude 每次为比较前缀重复构造历史，优先级中。** S 原 `stableMessageCount` 额外构造一遍前缀及一遍整段，逐条 JSON 字符串比较。改用 `StructuredToolCallBridge.compileHistoryForProvider` 合并后保留的宿主元数据，在输出本轮前记下实际消息数。L 800 条纯文本历史加一条当前消息的媒体检测替身调用从 2402 降到 801。它只代表构造器内该方法的调用次数，不代表网络请求数、时间、内存或 token 倍率。

## 最小修改和边界

- `ClaudeProvider.kt` 的 `buildSerializedHistory` 在工具回执排队处理后、当前用户内容输出前记录断点，合并后的整个用户块归本轮。估算和正式消息序列化共用同一计数。原三参数方法保留，现有反射测试继续有效。思考配置应用后调用 `ClaudeCacheBreakpoints.reconcileNative`。估算阶段尚未合入最终用户参数，调试计数明确为候选数。
- `ClaudeCacheBreakpoints.kt` 只调和 `ANTHROPIC` 补全后恰为 `https://api.anthropic.com/v1/messages` 的请求。无用户设置时保留既有自动生成的显式标记和 1 小时 TTL 开关语义。根字段占末块时移除冗余宿主末标记，用户手设块优先占槽位。1 小时开关开、根为 5 分钟，保留 1 小时前缀和 5 分钟自动尾。开关关、根为 1 小时，移除顺序不合法的 5 分钟宿主标记，不擅自升级。用户传入互相冲突的手设标记或不支持的格式仍有被端点拒绝的可能。未知代理与 `ANTHROPIC_GENERIC` 沿用旧策略，仍可能受旧冲突影响。
- `OpenRouterProvider.kt` 在可编辑思考规则作用后处理最终请求。模型和原消息数组仍归发送器管理，提供商为 `OPENROUTER`，地址补全后恰为 `https://openrouter.ai/api/v1/chat/completions`，模型为无变体后缀的 `anthropic/claude-…`，根 `cache_control` 已是标准 ephemeral 对象，TTL 缺省、5m 或 1h，才考虑补标记。沿用 `ui/features/settings/sections/ModelParametersSection.kt` 自定义 OBJECT 参数及 `data/preferences/ModelConfigManager.kt` 的启用位，未增设默认策略或新开关。Claude 原有 1 小时开关只选直连 TTL。
- OpenRouter 只在宿主元数据唯一且投影后用户文本在最终请求中唯一完全对应时，封装前导系统最后一条及动态消息前一条可用普通文本。不会重排、截断、删记忆或把动态状态移到系统层。工具回执、工具调用、已有内容数组均不重新封装。用户自定路由、策略、已有块标记、模型列表、混合或无法明确定位的本轮内容、兼容类和 Responses 保持原样。未添加 session_id、prompt_cache_key、额外 TTL、付费预热或网络重试。
- `ClaudeCacheBreakpointsTest.kt` 新增 5 条测试。与既有 `ClaudePromptCacheBoundaryTest` 一并通过。没有修改 usage、价格、路由、设置、数据库和会话持久化。

## 官方协议与开源参照

- [Anthropic 缓存规则](https://platform.claude.com/docs/en/build-with-claude/prompt-caching)先比工具，再比系统，再比消息。相同前缀才有机会复用。显式断点最多四个，自动末端也占其一。末端重复设置不同 TTL、自动加四显式可能报 400。混用要求长在前、短在后。单个断点最多回看 20 个位置，回看不能创造之前没写过的中间前缀。首次响应开始后缓存才可用。门槛随型号变化，例如 Sonnet 4.6 为 1024、Opus 4.6 为 4096 tokens。实际读、写、普通输入分别核对 cache_read_input_tokens、cache_creation_input_tokens 和 input_tokens。
- [OpenRouter 官方缓存指南](https://openrouter.ai/docs/guides/best-practices/prompt-caching)支持 Claude 顶层自动和 Chat 内容块显式标记，Bedrock 由网关转换自动标记，实际路由仍会影响缓存。5 分钟写入通常为普通输入单价 1.25 倍，1 小时为 2 倍，读为 0.1 倍，写后不读可能更贵。核对 usage.prompt_tokens_details 内 cached_tokens 与 cache_write_tokens。具体型号、上游和实际账单另查。不能将 Chat 标记套到 Responses。
- [Anthropic Python SDK 顶层参数](https://github.com/anthropics/anthropic-sdk-python/blob/main/src/anthropic/types/message_create_params.py)和[两档 TTL 类型](https://github.com/anthropics/anthropic-sdk-python/blob/main/src/anthropic/types/cache_control_ephemeral_param.py)提供判别依据，采用 [Apache-2.0](https://github.com/anthropics/anthropic-sdk-python/blob/main/LICENSE)。
- [OpenRouter TypeScript SDK 请求结构](https://github.com/OpenRouterTeam/typescript-sdk/blob/main/src/models/chatrequest.ts)、[系统内容](https://github.com/OpenRouterTeam/typescript-sdk/blob/main/src/models/chatsystemmessage.ts)、[助手内容](https://github.com/OpenRouterTeam/typescript-sdk/blob/main/src/models/chatassistantmessage.ts)和[文本块标记](https://github.com/OpenRouterTeam/typescript-sdk/blob/main/src/models/chatcontenttext.ts)区分顶层和文本块字段，项目 [package.json 声明 Apache-2.0](https://github.com/OpenRouterTeam/typescript-sdk/blob/main/package.json)。参照协议结构，未复制 SDK 代码或引入运行时依赖。[概览中的简化类型注释](https://openrouter.ai/docs/api/reference/overview)只提 user 内容数组，而缓存指南明确示例使用 system，官方生成 SDK 也接收 assistant 文本块。后者未向线上供应商验证。

## L 级复现和验收

最终一轮 122 对、244 个真实本地回环 POST，每侧 60 个 OpenRouter、62 个 Claude，覆盖流式和非流式请求。构造正式 URL、使用虚构认证，创建网络调用前只将传输目的地替换为 127.0.0.1 的 MockWebServer，禁用代理、跳转与连接重试。HTTP 200 为桩响应，不是在线验收。

- 60 对逐字节完全一致。其余 26 对 OpenRouter 和 36 对 Claude 只改变标记或纯文本单块封装。去掉标记并还原这种封装后，122/122 对请求 JSON 等价，全部保留且仅出现一份合成状态，用户自设根、工具标记另行逐项核对。相似域、未知中继、兼容类、其他模型、自设 key、未启用、无根、纯 TTL 开关等检查逐字节不变。
- 以 60 条历史、2 条系统、2 个工具、1 个当前附件为例，非流式 Claude 5 分钟自动由 10998 B 变为 10961 B，工具、系统和消息 59（从 0 起）末块断点仍在。再续跑 12 对工具调用，按消息 JSON 逐项计算的共同前缀由 60/61 变为 61/61。两个手设 1 小时工具标记与 5 分钟自动共用时，原 6 个标记降至 4 个，保留两手设工具、末条稳定历史及根字段。
- 同样样本 OpenRouter 自动 5 分钟由 9422 B 变为 9546 B，增加 124 B，标记 1→3。消息 1 为系统末条、61 为固定历史末条、62 为动态内容，续跑 12 对工具共同前缀仍是 63/63。时间变化时两版共同前缀均为 62 条，新增写入位置才是差异。两种协议、两种 stream 配置的 12 对工具续跑样本共 48 对调用与回执 ID 逐一对应。上述数字衡量本地捕获的请求结构，无法换算为读写 token 或费用。
- 短历史、合并相邻用户输入、纯宿主唤醒、未匹配工具、摘要、思考规则设置及覆盖根 TTL、无工具、仅工具回执、800 条历史均纳入。5 条新增测试及 1 条原有测试通过。单独验收要求为关闭后不新增标记，手设键值完整，已知合法策略的自动与显式总槽位不超过四个且 TTL 顺序有效，稳定断点在当前附件之前，原工具与状态不丢失。

本目录 `build` 提取源代码，`Capture.kt` 和 `run` 抓取回环请求，`compare.cjs` 检查差异。具体结果见 `base/results.txt`、`after/results.txt`、`comparison.log` 和 `after/test.log`。JVM 使用 Kotlin 2.2.21、JUnit 4.13.2 和 MockWebServer 4.12.0。取 +442 基线及当前修复工作树的 Claude、OpenAI 请求构造段、整个 OpenRouterProvider、EndpointCompleter、StructuredToolCallBridge、ThinkingQualityMapping 和宿主投影，替换 Android Context、日志、密钥、媒体读取、本地 token 估计与未走到的 Responses 分支。媒体检测替身计数只用于验证重复序列化。未运行 Gradle、Android 构建或真机、真实音视频、线上 API、实际扣费及缓存命中验证。
