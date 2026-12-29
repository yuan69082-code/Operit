# +442 供应商用量证据

> 第一轮实验记录。第二轮已补通用 DeepSeek 别名、跨行 SSE、Google 工具输入及 Sonnet 写入时长。最终口径和局限见 [审核对照](9-review.md)。

基线为 `bf6552ec074aeb77ac338928828435f75ea7225a`。当前结果来自真实 Kotlin 供应商类和进程内合成 HTTP 响应。没有请求付费接口、读取用户数据、调用 Gradle、写入数据库或验证实际扣费。这里的“确认”只表示服务端返回字段在合成回放中得到保留。

## 最影响使用的四项

1. 相同的用量尾帧曾在 Gemini 和 Vertex 上漏记。服务端正文先给出停止原因，随后发送 `data:{"usageMetadata":…}`。旧读取器要求冒号后有空格，另会继续解析 `[DONE]` 后的字节。修复后两种空格格式都可用，终止标志后的内容不再覆盖真实读数。Gemini 非流式响应明确标为完整快照，流式仍为部分累计更新。见 `GeminiProvider.kt:1624–1632,1924,1978`。[SSE 格式](https://html.spec.whatwg.org/multipage/server-sent-events.html#parsing-an-event-stream) [Gemini usageMetadata](https://ai.google.dev/api/generate-content) [Vertex 用量字段](https://docs.cloud.google.com/dotnet/docs/reference/Google.Cloud.AIPlatform.V1/latest/Google.Cloud.AIPlatform.V1.GenerateContentResponse.Types.UsageMetadata)
2. 同一笔输入的缓存读写曾在若干端点被漏掉或重叠。SiliconFlow 的命中、未命中字段与 DeepSeek 同名，只在这两个供应商解释。阿里云明确将写入包含于总输入，读取和写入各扣一次。通用兼容端点延续原有计价。Responses 接入兼容 Chat 字段，保留合法总数，互相矛盾的别名不取其一。见 `ProviderUsageSnapshot.kt:120–215`、`OpenAIResponsesProvider.kt:226–241`、`DeepseekProvider.kt:696`。[SiliconFlow 示例](https://docs.siliconflow.cn/docs/api/chat-completions-post) [DeepSeek 用量](https://api-docs.deepseek.com/api/create-chat-completion/) [阿里云显式缓存](https://www.alibabacloud.com/help/en/model-studio/context-cache) [OpenRouter 读写口径](https://openrouter.ai/docs/cookbook/administration/usage-accounting)
3. Claude 和 Gemini 的累计上报中，明确冲突的读写值曾被前帧旧数重新填上。现在区分字段省略、明确为零和字段矛盾。Claude 的写入总量与 5 分钟、1 小时两档同时出现时不相加，数字冲突只撤销写入及依赖它的总量。已经确认的读取仍可展示，计数器可显示上下文估算，绝不把该估算写回归一化快照。见 `ProviderUsageSnapshot.kt:226–317,379–408`、`ProviderTokenCounters.kt:12–34`。[Claude 缓存写入总量](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) [Claude 累计流](https://platform.claude.com/docs/en/build-with-claude/streaming)
4. OpenAI、Claude、Gemini 失败后成功重试，第二次若没有用量，原有文本回滚没有一并重置输出估算。现在每次发送前分别重置，OpenAI 和 Gemini 也在重新计算本次输入后才发布预览。对带有用量的旧失败尝试与没有用量的新成功尝试，仍只允许成功序号参与最终统计。见 `OpenAIProvider.kt:3250`、`ClaudeProvider.kt:1318`、`GeminiProvider.kt:1247`。这项修复不改变供应商对中断请求的计费。

## 证据等级和反证

按修复版 `final/src` 的文件名定位，生产目录前缀为 `app/src/main/java/com/ai/assistance/operit/`，供应商文件位于 `api/chat/llmprovider/`，快照文件位于 `data/stats/`。所有数值取自同一份 `Probe.kt` 的 `before/probe.log` 和 `final/probe.log`，用量格式顺序为总输入、读取、普通输入、单列写入、计费输出。问号表示未知，预览中的 -1 是缓存未上报标志。共 45 对场景。基线通过表示旧有对照条件成立，表中的缺口也是基线实测结果。

| 合成场景 | 基线 | 修复版 |
|---|---|---|
| 常规 Chat 含空 choices、重复末帧、Responses、DeepSeek finish 同帧、Kimi 思考开关、OpenRouter、Claude 累计或兼容 JSON、Gemini 数组和 Vertex 等 23 组 | 总输入 100、读取 30、计费输出 10 | 三个数保持一致，重复不翻倍 |
| SiliconFlow 只有 hit 30、miss 70，流和非流 | 100 / ? / ? / ? / 10 | 100 / 30 / 70 / ? / 10 |
| 阿里云输入 100 读 30 写 50 | 普通 70，写入仅作诊断 | 普通 20，读 30，写 50，按既有分项价格规则计 |
| Responses 兼容接口携 Chat 字段，流和非流 | 无快照 | 100 / 30 / 70 / ? / 10 |
| DeepSeek Responses 兼容 Chat 字段 | ? / 30 / 70 / ? / ? | 100 / 30 / 70 / ? / 10 |
| Gemini、Vertex 正文 STOP 后无空格 SSE 用量帧 | 无快照 | 100 / 30 / 70 / ? / 10 |
| Gemini 终止标记后再附读取 0 的帧 | 读取被覆盖为 0 | 保留标记前 30 |
| 已由图像分支处理的合成事件带 usage 再跟 [DONE] | 无快照 | 提取该帧用量。图片渲染及停止条件不变 |
| Claude 普通 20，读取 30，写入缺失 | 预览 18 / -1，快照读取 30 | 预览下界 50 / 30，快照总量及写入均未知 |
| Claude 写 50 与两档 35 + 25 不符 | 总量 100，写 50 | 总量、写入未知，仍保留普通 20、读取 30、输出 10 |
| Gemini 同次读取从 30 变成 130 而总输入为 100 | 旧值 30 留下 | 读和普通均未知，保留总 100 与输出 |
| SiliconFlow 明细报 56、同报文命中报 30 | 读取 56 | 拆分未知，保留总 100 与输出 |
| OpenAI 通用接口只报 DeepSeek 专有字段 | 不推断命中 | 不推断命中 |
| Gemini 被拦截和 Chat、Gemini、Claude 裸 EOF 共 4 组 | 无成功序号 | 无成功序号 |
| Chat、Gemini、Claude 第 1 次输出 10 后中断，第 2 次仅返回四个英文字母 | 预览 11 | 预览 1，成功序号 2，均无成功用量快照 |

OpenAI 的额外空 choices 尾帧和 Responses 的嵌套 response.usage 已由旧实现处理，保留原行为。[Chat 官方接口](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create/) [Responses 事件](https://developers.openai.com/api/reference/resources/responses/streaming-events) [图像事件](https://developers.openai.com/api/reference/resources/images/generation-streaming-events) 图像支路只改 `OpenAIProvider.kt:3159` 已处理后跳过的用量。合成测试不读取实际图片，未验证独立图像端点不带 [DONE] 的终止情形。

## 开源参照

- [openai-python 的 Chat 流解析](https://github.com/openai/openai-python/blob/main/src/openai/lib/streaming/chat/_completions.py) 将 usage 作为请求快照，空 choices 的末帧仍能更新用量。[Apache-2.0](https://github.com/openai/openai-python/blob/main/LICENSE)
- [anthropic-sdk-python 的 Messages 流解析](https://github.com/anthropics/anthropic-sdk-python/blob/main/src/anthropic/lib/streaming/_messages.py) 按字段覆盖累计数量，只处理有值的输入、读取与写入字段。[Apache-2.0](https://github.com/anthropics/anthropic-sdk-python/blob/main/LICENSE)

以上参考的是协议机制，未拷入 SDK 代码，也没有新增依赖。

## 复跑

在本报告目录使用现有隔离 Kotlin 2.2.21、JUnit 4.13.2、OkHttp 4.12、org.json 20250517。所有请求由 OkHttp 进程内拦截器直接构造 Response，未访问网络。构建脚本仅写本目录，读取相邻 checkout 及已获准复用的 JVM 依赖。

```bash
bash build.sh before
bash probe.sh before
bash build.sh final
bash probe.sh final
bash tests.sh final
bash frames.sh final
```

- `build.sh` 编入 OpenAI、Responses、DeepSeek、Qwen、OpenRouter、Claude、Gemini、Kimi 八个供应商文件、源项目 Stream、ChatUtils、TokenCacheManager、快照归一化和计数器。修复版也含 ChatStreamUsage 与 ClaudeCacheBreakpoints。仅在临时的 DeepSeek、Kimi 副本给传入 JSONObject.put 的 null 标注 Any? 以消除桌面版重载歧义。Android、日志、模型配置、凭据、媒体、端点补全及其他外围实现用桩。合成 HTTP 只比较响应解析和生命周期，不能证明每个请求 URL 或缓存前缀正确。
- `final/junit.log` 为 58 项，包括新增 ProviderUsageBoundaryTest 6 项、已有快照 28、缓存核算 10、即时计数 4、两套 Responses 适配器 10。缓存核算中价格类和数据类来自既有隔离 usage-jvm 测试依赖，当前快照类在类路径中优先。
- `final/frame-results.log` 为 27 项。新增 ProviderUsageFrameTest 2 项、既有 ProviderUsageCancellationTest 17 项在临时副本用 Context、日志、凭据桩替换 Android/Mockito，保留测试负载和断言。另 8 项为 ChatStreamUsageTest、ClaudeCacheBreakpointsTest，属于其他同事的改动，综合统计时去重。首次用直返地址的 EndpointCompleter 桩运行断点测试有一项失败，改在帧测试中载入真实 EndpointCompleter 后这 27 项全部通过。
- 反向运行 `bash tests.sh before` 和 `bash baseline-frames.sh before`，原 52 项计算及适配测试、17 项回调测试通过，新增 6 项边界与 2 项帧测试均在基线失败。旧版重试输出为 11，正确值为 1。紧凑格式末帧预期看到 2 份重复上报，旧版只看到 1 份终止标记后的污染数据。两条反向验证命令预期返回非零。
- 与先前正常分支一致的判断不应外推到所有第三方接口。当前未单列 Gemini 额外工具提示量、OpenRouter 托管多轮工具累计费用或 Claude 写入期限费用。未修改价格表、消耗预算、持久化结构、UI 和重试策略。部分接口不回传用量，当前代码不会把它们标成缓存零。无法从这些回放断言缓存实际命中率或扣费改善。
