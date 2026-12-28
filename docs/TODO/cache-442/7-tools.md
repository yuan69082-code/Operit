# 标准工具声明顺序与前缀

在 fix/vio-442-cache 的 11742e1e6d428b8c91fe4756d0b921958e394d89 上，重复测试了与目录排序无关的反例。包目录是 SYSTEM 中的一段文字，标准工具声明使用独立数组。后者也会影响请求一致性。本组没有动键算法、计费或执行器。

## 已复现的现象

固定模型、首条用户消息、角色规则、工具参数、历史与回复，枚举 use_package、package_proxy、read_file 三条标准声明的全部六种排列。基线每个端点的 tools 数组和请求体均出现六个版本。改后各端点仅剩一个版本。OpenAI Responses 的自动 prompt_cache_key 由六个变成一个。该结论的前提是消息和其余条件一致，未变动首条用户消息或加入动态附件。

| 最终 HTTP body | 基线首末排列的共同字节 | 改后共同字节 | 每份请求总字节 |
| --- | ---: | ---: | ---: |
| OpenAI Chat | 607 | 2,382 | 2,382 |
| OpenAI Responses | 571 | 2,401 | 2,401 |
| Claude Messages | 800 | 2,507 | 2,507 |
| Gemini generateContent | 585 | 2,515 | 2,515 |

字节按实际收到的 UTF-8 请求体计算，首末排列为 use_package、package_proxy、read_file 与其逆序。应用内构造器对乱序敏感的现象已经验证，但不能据此推断设备上固定类别的列表每轮必然乱序。无远端 usage 或账单，本组未测线上缓存率、价格或提示词实效。

## 改动与边界

以下路径均相对 app/src/main/java/com/ai/assistance/operit/api/chat。

- llmprovider/OpenAIProvider.kt 的 buildToolDefinitions、ClaudeProvider.kt 的 buildToolDefinitionsForClaude、GeminiProvider.kt 的 buildToolDefinitionsForGemini 原来直接遍历参数，改为调用同包 ToolDefinitionOrder.declarations。仅对名称唯一且无顺序要求的原生工具声明，按原始名称进行与区域设置无关的稳定排序，保留大小写、参数与必填项的原顺序。不会把新名字加进工具集合。Responses 仍走原有转换链，使用相同的 Chat 声明构造器。其他调用这一构造器的兼容端点也会得到一致的顺序，本组未逐个验证。
- EnhancedAIService.kt 的 getAvailableToolsForFunction 尾部依然在权限过滤、代理可见性与提示钩子之后处理。CLI 或钩子对列表作出改动时，按该列表的显式顺序发送。普通配置读取现有 getToolPromptOrder，沿用工具偏好名称排名，相同排名保持相对顺序。只有未获准工具出现在偏好里时，不能借此恢复被过滤的声明。重名不同描述的输入保留原序和数量，避免改变首项或末项的解释。
- 显式排序意图只附在当前请求的只读列表上，不写入 ToolPrompt、参数、线上 JSON、数据库或跨请求映射。OrderedModelService 继续传递同一列表引用。StructuredToolCallBridge、本地 MNN 和 llama.cpp 的数组生成、XML 工具文本、工具执行及结果匹配均未修改。如果将来在构造器之前复制这份列表，需要显式传递排序意图。
- 首次部署时，未指定优先级的默认声明可能改变位置。同类配置随后可复用同一顺序。配置和钩子明确改变顺序、增减工具、修改描述时，允许请求发生变化。新顺序对模型选用偏好的实际影响未向付费模型验证。

## 依据

[OpenAI Prompt caching](https://developers.openai.com/api/docs/guides/prompt-caching) 将工具列为影响共同前缀的内容。[Anthropic Prompt caching](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) 的逻辑层级从 tools 开始。[Gemini Context caching](https://ai.google.dev/gemini-api/docs/caching) 建议共享大前缀。工具选择顺序参考 [OpenAI Agents Python 的 get_all_tools](https://github.com/openai/openai-agents-python/blob/main/src/agents/agent.py#L281-L313) 对当前上下文判断 is_enabled 后再合并可见工具，代码为 [MIT](https://github.com/openai/openai-agents-python/blob/main/LICENSE)。只借鉴可见性检查与声明组合分离的机制，未复制代码。

## 如何复查

在同一临时环境执行 bash /tmp/operit-442-cache.19ErJUNz/prefix/tools/rerun。基线产物与配套源码保存在 tools/before.jar 和 tools/baseline，脚本先校对 11742e1 下三个 provider、Responses 和 StructuredToolCallBridge 源码，再将三个完整的工具构造函数从当前工作树提取到对应基线文件，连同 ToolDefinitionOrder 与单测，使用 /tmp/operit-cache-audit.dTKewBzA/jvm/kc 编译。只改变构造器的迭代源，排除并行的 SSE 与 usage 改动。EnhancedAIService 的尾部选择分支也从当前源码提取，传入合成权限筛选结果、CLI 模式、偏好与钩子结果。运行真实 provider.sendMessage 的非流式请求。OkHttp 只允许 127.0.0.1 上的 MockWebServer，禁用代理、重定向和重试。模拟资源、Android 上下文、密钥、网址补齐与回复，未触碰真实偏好或用户内容。

- tools/build.log 的 ToolDefinitionOrderTest 共 5 项通过。tools/capture.log 的最终对照为 4 个模式 × 15 个用例 × 2 个版本，共 120 次本机 HTTP 捕获，保存在 tools/output。此前 112 次试验是相同样本的较早子集，不要相加。六种排列之外还覆盖显式偏好、过期偏好、CLI、钩子更改位置、钩子更改描述、重名、撤权、修改 schema 和带包前缀的历史调用。
- 对每组请求各自核对名称、描述、参数与必填项，允许工具数组次序改变。Claude 在启用一小时缓存的样本中将 cache_control 固定于最后一个声明，排序后承载声明的名称可能变化。单独断言新旧两边均恰有一个工具断点、位置为末项、类型 ephemeral、时长 1h。Gemini 的 googleSearch 仍在声明组之后。
- 完整历史检查 use_package 和 read_file 的两对调用、结果顺序与对应 ID 或名称，额外使用 testPkg:query 测试包名前缀。OpenAI 仍封装为 package_proxy，Claude 和 Gemini 仍保留原始限定名称。同组去掉工具数组与自动键后，其他 JSON 字段在基线和改后匹配。未实际执行这些工具，不据此证明远端接受所有名称或某次授权已实际放行。
- 本组没有运行 Gradle、Android 真机、真实插件或远端计费服务。普通未被钩子改动的原生工具列表多读取一次既有偏好。诊断界面取的是序列化前的可用名称列表，展示顺序可能不同于最终工具数组。未改变其集合。
