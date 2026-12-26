# 缓存用量与估价

统计仍只记录正式请求中成功结束且有服务端用量的那次尝试。工具续轮各有请求，取消、失败和缺少用量的请求不能据此推断实际扣款。缓存读量仍占输入窗口。

## 读写分项

- [DeepSeek](https://api-docs.deepseek.com/api/create-chat-completion/) 的命中与未命中相加应等于总输入。仅在 DEEPSEEK 端点解释专有字段。标准字段与专有字段重复时只算一次，矛盾时撤销拆分，保留可信的输入总量和输出。
- [OpenRouter](https://openrouter.ai/docs/cookbook/administration/usage-accounting) 将写入量列在输入明细里。OPENROUTER、OPENAI 和 OPENAI_RESPONSES 显式返回 `cache_write_tokens` 时，从总输入中扣除读取与写入得到普通输入，三者分别估价。其他兼容服务保留原有规则。
- [Claude](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) 的普通输入不含缓存。写入合计和两档明细不重复相加。只有分档时需同时知道两项才求和，未知字段不参与求和。单次请求内的累计流式分片按字段更新后重算总量。
- Gemini 的候选输出和思考分开上报。思考量缺失时保留候选数，账本中的计费输出仍未知。显式零可以核算。Chat 和 Responses 已包含的推理量不会再次加到输出。

## 费用边界

对 `ANTHROPIC:claude-sonnet-4-6` 使用[官方参考价](https://platform.claude.com/docs/en/about-claude/pricing)，每百万 Token 普通输入 3 美元，读取 0.30 美元，默认 5 分钟写入 3.75 美元，输出 15 美元。其他渠道同名模型维持原价。用户已设单价及按次计价仍按原有设置计算。

现有账本只存写入总数。默认估价按 5 分钟计，1 小时和混合时长可能被低估，历史分档不能还原。纯 1 小时场景可按配置设置写入单价。价格修改会影响历史估价。漫游沿用同一估价器及原预算策略。

## 合成验收

10,000 输入中普通 1,000、读取 8,000、写入 1,000，另有输出 100。输入缓存读取占 80%。上述默认价估算 0.01065 美元，手设写入每百万 6 美元时为 0.01290 美元，手设输入每百万 3 美元且不另分读写价时仍为 0.03150 美元。

独立 Kotlin/JVM 运行 `CacheUsageAccountingTest` 10 项、`ProviderUsageNormalizerTest` 28 项、`TokenCostCalculatorTest` 10 项和 `WanderMeterPricingTest` 4 项，52 项通过。临时抽取项目枚举与数据类并去除 Room 和序列化注解。该验证覆盖归一化、分片合并和估价，未覆盖 Android、Room 写入、真实缓存命中或实际扣款。

即时计数和写入账本共用同一份规范化结果。传输层按单次尝试合并 Claude 和 Gemini 累计分片，不会把重试前的用量加入新尝试。读与写都计入上下文。ProviderTokenCountersTest 4 项通过。另把实际 OpenAI、Claude 计数回调提取到隔离 JVM，输入 Chat、Responses、DeepSeek、Claude 四种同义报文，均得到输入 12000、读取 4000、输出 20。

当前账本只包括普通输入、缓存读、单独计价写入和输出。Gemini 的独立工具提示量 toolUsePromptTokenCount 未合入上述字段。合成提示 10000、读 4000、工具提示 300、候选 500、思考 200 时，应用可确认为输入 10000、生成 700，服务端全量另有工具提示 300。此差异不能补进候选输出或缓存分母。

要精确重建写入期限和独立工具费用，需要先设计独立可空字段及版本兼容。历史字段保留不动，新增字段仅接收服务端明确报告的值，旧行保持未知。导入、同步和备份要同时验证新旧版本互读，回退应保留原始分项或恢复升级前备份。此批不迁移数据、不更改预算规则。
