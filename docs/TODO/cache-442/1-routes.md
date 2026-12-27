# 从路由到缓存字段

基线以 ModelConfigData、AIServiceFactory、SubscriptionProviderFactory 和 OpenCodeProvider 的协议选择为准。名称不证明真实上游身份。以下依据指向服务商公开协议，不代替中转商日志。

- [OpenAI 前缀缓存](https://developers.openai.com/api/docs/guides/prompt-caching)按支持型号自动启用。固定开头和工具有利于复用，cache key 只是路由提示，不能代替相同前缀。Chat 与 Responses 的读取分别在 prompt_tokens_details 和 input_tokens_details。
- [OpenAI Agents SDK](https://openai.github.io/openai-agents-python/usage/) 记录每次请求和汇总，用量缺席不能反推出免费。[项目 MIT 许可](https://github.com/openai/openai-agents-python/blob/main/LICENSE)。本次借鉴分步记录和成功尝试归属，不复制代码。
- [Gemini](https://ai.google.dev/gemini-api/docs/caching)和 [Vertex](https://docs.cloud.google.com/gemini/platform/models/capabilities/context-caching) 有隐式缓存和显式存储，读取见 usageMetadata.cachedContentTokenCount。本批不创建、预热或续费存储。
- [百炼 Chat](https://www.alibabacloud.com/help/en/model-studio/compatibility-of-openai-with-dashscope)流式应要求 stream_options.include_usage，最后一个只有 usage 的块也要读取。[读写口径](https://www.alibabacloud.com/help/en/model-studio/context-cache)视模型而定。
- [OpenRouter](https://openrouter.ai/docs/cookbook/administration/usage-accounting)已默认提供 usage，旧的 include_usage 选项无效。[SiliconFlow](https://docs.siliconflow.cn/docs/api/chat-completions-post)需区分标准与专有命中字段，不把百炼选项强加到同一适配类下的不同服务。
- [DeepSeek](https://api-docs.deepseek.com/guides/kv_cache) 对支持模型自动使用上下文缓存，核对 prompt_cache_hit_tokens 和 prompt_cache_miss_tokens。[Claude](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) 分开统计普通输入、缓存读和写。

任何兼容协议都可能被中转改写或省略字段。只使用实际返回的用量证明读取。未观察到服务端用量不能推出命中或未命中。
