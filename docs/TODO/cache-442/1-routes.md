# 从路由到缓存字段

基线以 ModelConfigData、AIServiceFactory、SubscriptionProviderFactory 和 OpenCodeProvider 的协议选择为准。名称不证明真实上游身份。以下依据指向服务商公开协议，不代替中转商日志。

- [OpenAI 前缀缓存](https://developers.openai.com/api/docs/guides/prompt-caching)按支持型号自动启用。固定开头和工具有利于复用，cache key 只是路由提示，不能代替相同前缀。Chat 与 Responses 的读取分别在 prompt_tokens_details 和 input_tokens_details。
- [OpenAI Agents SDK](https://openai.github.io/openai-agents-python/usage/) 记录每次请求和汇总，用量缺席不能反推出免费。[项目 MIT 许可](https://github.com/openai/openai-agents-python/blob/main/LICENSE)。本次借鉴分步记录和成功尝试归属，不复制代码。
- [Gemini](https://ai.google.dev/gemini-api/docs/caching)和 [Vertex](https://docs.cloud.google.com/gemini/platform/models/capabilities/context-caching) 有隐式缓存和显式存储，读取见 usageMetadata.cachedContentTokenCount。本批不创建、预热或续费存储。
- [百炼 Chat](https://www.alibabacloud.com/help/en/model-studio/compatibility-of-openai-with-dashscope)流式应要求 stream_options.include_usage，最后一个只有 usage 的块也要读取。[读写口径](https://www.alibabacloud.com/help/en/model-studio/context-cache)视模型而定。
- [OpenRouter](https://openrouter.ai/docs/cookbook/administration/usage-accounting)已默认提供 usage，旧的 include_usage 选项无效。[SiliconFlow](https://docs.siliconflow.cn/docs/api/chat-completions-post)需区分标准与专有命中字段，不把百炼选项强加到同一适配类下的不同服务。
- [DeepSeek](https://api-docs.deepseek.com/guides/kv_cache) 对支持模型自动使用上下文缓存，核对 prompt_cache_hit_tokens 和 prompt_cache_miss_tokens。[Claude](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) 分开统计普通输入、缓存读和写。

任何兼容协议都可能被中转改写或省略字段。只使用实际返回的用量证明读取。未观察到服务端用量不能推出命中或未命中。

## +442 的全部 39 个内建类型

依据 data/model/ModelConfigData.kt:7–46 和 api/chat/llmprovider/AIServiceFactory.kt:300–729。表中为程序发出的协议，不代表中转一定用同一模型或同一供应商，也不代表每个产品都支持缓存。单项回放范围另见 [供应商验证](4-providers.md)。

| 入口 | 发出协议和实际计数边界 |
| --- | --- |
| OPENAI、OPENAI_GENERIC、OPENAI_LOCAL、LMSTUDIO、OLLAMA | Chat Completions。请求和流式响应分别核对 stream_options 和末帧 usage。兼容本地服务不推断已有云缓存。 |
| OPENAI_RESPONSES、OPENAI_RESPONSES_GENERIC、OPENAI_CODEX | Responses。非流式看 usage，流式看完成事件内 response.usage。官方 Responses 原有自动键只在未手填时生效，Codex 保持其授权与专有参数。 |
| ANTHROPIC、ANTHROPIC_GENERIC | Messages。message_start 和 message_delta 都可能更新数量。对兼容端点另验 Chat 形态的回包。直连断点和未知代理的区别见 [断点验证](3-markers.md)。 |
| GOOGLE、VERTEX_AI、GEMINI_GENERIC | 原生 Gemini 内容和结构化工具，读取 usageMetadata。Vertex 为现有 API Key 路径。支持型号的大段相同开头有利于隐式复用，模型最小长度和时间间隔依具体产品。显式存储需单独创建、指定引用和生命周期，涉及费用，未启用。 |
| DEEPSEEK | DeepseekRouting 按地址结尾 /responses 选择 Responses，其他走 Chat。两种实现均向解析层传渠道名。兼容地址切换不代表官方提供 Responses 服务。 |
| ALIYUN、SILICONFLOW | 共用 QwenAIProvider 的 Chat 实现。百炼官方兼容路径补流式用量开关，硅基流动核实 hit / miss 字段，不沿用百炼的启用条件。 |
| OPENROUTER、NOUS_PORTAL、FOUR_ROUTER | Chat。Nous 继承 OpenRouter，4Router 直接继承 Chat。两者都不使用本次 OpenRouter Claude 增量标记。 |
| XAI、MOONSHOT、MIMO、MISTRAL、DOUBAO、NVIDIA | Chat 派生类。MiMo 继承 Kimi 的思考格式。已有 xAI、Kimi 等用量请求保留。 |
| BAIDU、XUNFEI、ZHIPU、BAICHUAN、IFLOW、INFINIAI、ALIPAY_BAILING、PPINFRA、NOVITA、MINIMAX、OTHER | 工厂共同分支调用 OpenAIProvider 的 Chat 格式。仅根据具体返回值读取，未向这些端点统一发送新字段。 |
| OPENCODE | OpenCodeRouting.protocolFor 根据 Zen / Go 路径和模型选择四种协议。Gemini 用 Gemini，Claude、qwen3. 系和指定 MiniMax 用 Messages，gpt、grok、muse-spark 用 Responses，其余按现有明确列表走 Chat。未知型号维持明确报错。 |
| MNN、LLAMA_CPP | 本地推理。LocalUsageReporter 的输入输出是本地计数。账本规则里的零缓存费不证明 KV 复用为零，消息端不生成命中率。 |

另有两类高于枚举的分支。SubscriptionProviderFactory 的 Gemini 订阅先解封 Code Assist 流，Grok 订阅走通用 Responses，其他已准入的订阅走通用 Chat。ToolPkgJsAiProviderService 按注册 ID 调用扩展。带 attempt 的更新按步合并，旧协议为累计快照，不假定插件来自任何特定上游。

未来接入沿用 AIService 的 onUsageReported 和 onUsageFinalized 契约。前者传真实分项和尝试编号，后者传正常结束的尝试。明确缺报、显式零、重复帧、矛盾别名、尾部中断和换供应商应独立验收。TokenTrackingAIService 仍是正常用量账本写入处。聊天简报只旁听快照，不二次结算。无法确认的供应商计价、降价或命中不推断。

## 前缀与路由的边界

OpenAI 标准缓存要求完全相同的前缀，支持模型通常从 1024 token 起。系统、工具定义、内容顺序及媒体差异均应检查。首轮动态材料在第一条用户消息中时，OpenAIResponsesProvider.buildPromptCacheKey 的历史锚点仍可能在进入第二轮时变化。没有经过端点绑定且可跨轮使用的独立不透明会话标识，未去掉首用户锚点或改手设键。对稳定目录顺序能改善的部分已有回环反证。[OpenAI 流式返回说明](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create/) 指出启用 include_usage 后末块仍可能因中断而收不到。该开关只请求返回用量，不会启用缓存。

百炼官方兼容 Chat 的大陆、国际及美国地址按 HTTPS、主机和完整路径核实。OPENAI_GENERIC 指向官方 OpenAI Chat 或同类百炼地址才补开关。自定义中转如已明确支持，可在原模型配置的自定义参数中设置对象 stream_options 为 {"include_usage":true}，不建议给不认识该字段的服务试发。其他选项及明确 false 保留。回环 64 对 POST（修前 64，修后 64），覆盖流式与普通、手设值和同提供商的不同地址。修前百炼和通用 OpenAI 指向官方地址均无此项，修后为 true。未知中转和硅基流动原先未设的仍不传，已有 OPENAI 分支开关保持。请求生成选用真实 Chat 方法与百炼扩展，外围认证、媒体和 Android 环境为替身。
