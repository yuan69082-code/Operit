# +442 的主体材料和工具目录如何影响请求前缀

基线为 bf6552ec074aeb77ac338928828435f75ea7225a。路径以 app/src/main/java/com/ai/assistance/operit/ 为起点。证据分为源码、合成回环和不可验证的线上表现。无真实日志、账单、手机记录或付费调用。

## 可以稳定的部分

- core/config/SystemPromptConfig.kt 的 getSystemPromptWithCustomPrompts 路径生成 SYSTEM 中的 ACTIVE_PACKAGES_SECTION。FULL 且启用工具及 use_package 时，按角色过滤可见的 JS、MCP、Skill。JS 的顺序来自启用配置，保留。MCPRepository.getConfiguredServerPackages 以已启用的插件元数据生成 Map，SkillManager 从目录扫描。两种发现来源在过滤后各按原始键排序，不跨来源合并，不动描述、工具定义、处理器或选择。禁用和撤销仍须反映到请求中。
- core/companion/CompanionContext.kt 的 compose 用快照字符串差异向主体报告能力变化。model_and_tools.tool_visibility 是键值映射，插入顺序改变容易造成误报。比较旧、新快照时仅统一这个映射的顺序，保留原始记录与能力载荷。授权范围、模型、可见值和其他字段变化仍应体现。ConversationService 提供的 allowed_packages、allowed_skills、allowed_mcp_servers 已经排序。
- core/companion/SubjectMaterialBudget.kt 的 DEFAULT_TOKENS 是 2048，MAX_TOKENS 是 16384。material_selection_cursor 影响 drive_values、相关类别、旧材料和普通材料选取，不能据上限推断每轮消耗。InternalStateStore.kt 的 recordSnapshot 控制写回。core/chat/CurrentRequestContext.kt 仅在 project 消费本轮暂存；固定指引保留 SYSTEM，资料与本轮用户话同处一个 USER、资料居前，纯唤醒不改写历史用户。工具续跑携带同帧，下一轮由 clearPrevious 按元数据恢复旧用户正文。原样保留新的选择和轮换，不缓存旧状态。
- core/tools/packTool/PackageManager.kt 的 registerPackageTools 在执行器登记实际工具。常规 use_package 的回执属于工具结果，需保留当前链的工具名称和参数。在 core/chat/HistoricalPackageContext.kt，下一次真实输入之后，满足已有头部条件的旧目录才可缩为重取提示；并非所有带回执前缀的结果都匹配。保留工具相邻性，未引入预激活或在角色间共用历史。

## 规则和参考

[OpenAI Prompt caching](https://developers.openai.com/api/docs/guides/prompt-caching) 说明前缀精确匹配，工具定义也参与缓存。[Anthropic Prompt caching](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) 按 tools、system、messages 逐级计算，断点之前的变动影响复用。[Gemini Context caching](https://ai.google.dev/gemini-api/docs/caching) 建议共享大前缀，实际命中须看 usage。归一已获准集合的发现顺序符合这些原则。不同权属不共用详情。[OpenAI Agents Python 的 get_all_tools](https://github.com/openai/openai-agents-python/blob/main/src/agents/agent.py#L281-L313) 对当前上下文检查工具可见条件，再合并可用工具，保留显式配置顺序，采用 [MIT 许可证](https://github.com/openai/openai-agents-python/blob/main/LICENSE)。仅参考机制，没有复制代码。

## 合成回环对照

固定同一角色、24 对历史、相同工具说明、相同可见集合，单独反转 MCP 与 Skill 的发现顺序。对照和改动组各测 18 种输入，覆盖 Chat Completions、Responses 及各自原生调用和 XML 两种模式，共捕获 144 次流式请求体。下表按最终 HTTP body 的原始 UTF-8 共同前缀字节统计。同一行两次请求字节数相等，改动后是整包相同。相同字节仅用于判别变化，不能换算为服务端缓存 token。

| 请求模式 | 基线共同字节 | 改后共同字节 | 请求总字节 |
| --- | ---: | ---: | ---: |
| Chat 原生调用 | 155 | 31,902 | 31,902 |
| Chat XML | 134 | 31,197 | 31,197 |
| Responses 原生调用 | 137 | 32,828 | 32,828 |
| Responses XML | 137 | 32,149 | 32,149 |

同一组内的 Responses 自动键在原先反转目录时改变，改后保持相同。真实描述改动、JS 显式顺序改变和角色撤权仍改变请求。权限禁用、CLI 模式、全局关闭工具时，包目录为空。被过滤的包名、描述、已缺失及容器包没有进入目录。使用 JVM 字符串散列冲突的两个合成键 Aa、BB 反向插入，旧快照比较报告变化，改后不误报，实际布尔值变化仍被发现，原快照字节保持原样。

### 轮换材料、连续性与后置反证

为区分 JSON 的字段次序和逻辑对话前缀，另外比较一个工具列表块（XML 用空数组作为占位），再顺序比较 messages 或 input 的完整元素。相同块数统计到第一个差异，不能当作服务端解析顺序或命中率。

- 上限 16,384，cursor 0 与 1 的真实 SubjectMaterialBudget.select 均估算 16,042（含保留量），所选 JSON 各 23,926 字节。首个 drive 从 drive-0 轮换到 drive-1。同一合成历史的前 51/52 块相同，差异起于最后的 USER。进入下一轮新问题、清掉上轮附件后仍为 51/52。InternalStateStore.kt:891–898 的普通默认值为 2048，日常记忆分支默认为 4096，按设置和特殊唤醒分批召回调整。不能用单个高上限样本推断真实分布。
- use_package 后第一次续跑前 52/52 块相同，随后调用已取得信息的 jsZ:lookup，经原生 package_proxy 或 XML 续跑的前 54/54 块相同。新帧仅一份，授权目录不含未经选择的包，实时 schema、工具结果及顺序都在。下一轮对满足既有条件的包详情做历史折叠，实际查询结果 FOUND-42 保留。缺少完整头部的回执不在这项测试覆盖内。
- 仅在对照脚本试移附件到同条 USER 尾部，未修改仓库中的正文布局。原话“嗯”只多匹配 3 字节。合成长输入多匹配 4,241 个序列化字节，完整块均仍停在 51/52。后置无法跨过下一轮本来就不再发送的旧动态区块，会让短输入远离回答生成位置。模型注意力影响未做付费实验。
- 明确反例来自 api/chat/llmprovider/MediaLinkParser.kt:40–65。手打未闭合的宿主起始标记后跟真实图片，原顺序能发出图片，而后置会令正则匹配到随后真实附件的关闭标记，吞掉用户图片。四种模式的回环均复现。保留宿主资料在同一 USER 前部，未伪造新轮次、未将材料迁入 SYSTEM、未按字符标记删用户原话。

## 复查与局限

独立临时脚本为 /tmp/operit-442-cache.19ErJUNz/prefix/rerun，运行方式是 bash /tmp/operit-442-cache.19ErJUNz/prefix/rerun。依赖同级 checkout 的基线对象与工作树，以及 /tmp/operit-cache-audit.dTKewBzA/jvm/kc 和该目录 JAR。脚本将合成样本保存在 prefix/captured，结果在 unit.log、probe.log。两次完整捕获均为 144 项，第二轮加强断言后依然通过。JUnit 17 项包含现有 CurrentRequestContextTest、HistoricalPackageContextTest 和新增 CompanionCapabilitySnapshotTest。新增覆盖旧快照、无快照、撤权、移除键和其他权限变化，比较不修改传入对象。未跑 Gradle、Android/Robolectric 或实机。

- 基线 SystemPromptConfig.kt:284–355 的目录构造与当前工作树实现并排提取。使用合成包管理器、技能仓库和已解析的角色集合，提取真实 ResolvedCharacterCardToolAccess、SystemToolPrompts.use_package 和 EnhancedAIService 的代理定义条件，未执行全应用初始化、安装、扫描、提示插件或真实工具。基线 EnhancedAIService.kt:3681–3714 在类别过滤后按 config.enableToolCall 追加 package_proxy。在自定义角色禁用 use_package 且已无获准外源的合成请求里，代理仍可见，但未带出任何未授权包的名字或说明。没有证据证明执行器能越权，本组没有更改代理定义或权限。
- 直接使用当前 CurrentRequestContext、MemoryRequestSelection、HistoricalPackageContext、SubjectMaterialBudget 和 MaterialEvidence。宿主指引、有限历史和候选条目是合成的，未执行整个 ConversationService、完整历史预算、发送租约或设备存储。权限差异比较提取自当前 CompanionContext。JVM 使用 org.json 20250517，键序规则可能与 Android 不同。
- 序列化侧锁定 +442 的 OpenAIProvider 创建请求和工具桥接方法、完整 OpenAIResponsesProvider、MediaLinkParser、StructuredToolCallBridge。替身覆盖 Android 资源、日志、令牌估计、媒体池和密钥获取，图片载荷是合成标记。最终请求使用 OkHttp 发送到 127.0.0.1 的 MockWebServer，禁用代理、重定向和自动重试。原生调用检查两对 call/result 的名称、相邻性与关联 ID，XML 检查相邻角色及标签。回环没有对远端发送任何请求，没有执行工具、读取账单或检查平台命中。Claude、Gemini 等平台仅作规则背景，本组字节数据不外推。
- ConversationService.kt:516 先 visibleHistory 后 clearPrevious 的顺序，对刻意传入带旧投影元数据的输入存在恢复旧原文的理论边界。生产上投影只在准备完成后于 EnhancedAIService 的估算或实发内部产生，续跑走 normalizeConversationHistoryForModel。未找到已投影历史再进入 prepareConversationHistory 的生产路径，保持原状。

### 第三轮撤权复查

进一步核对 ToolExecutionManager.kt:197–210 与 CharacterCardToolAccessResolver.kt:19–28、104–130。执行器会拒绝自定义角色无外部来源时的 package_proxy 调用。提示侧曾按 enableToolCall 无条件追加代理。现在 EnhancedAIService.getAvailableToolsForFunction 在同一位置调用已有 isBuiltinToolAllowed("package_proxy")。未改变执行规则，保留普通模式和已授权工具的原有能力。

加强断言后第三次完整重跑 144 项与 17 条测试。撤回所有外源、保留 use_package 时，Chat 原生请求 31821→31390 B、Responses 32747→32329 B，两者保留 use_package，移除无效代理。自定义角色同时禁用 use_package 时分别为 31427→30965 B、32366→31917 B，两项均不再列入。重授来源的样本仍有两项，真实调用名称、回执 ID 和可见选择不变。对照日志见 prefix/visibility.log。未修改 CLI 和执行器。
