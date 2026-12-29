# 代理历史参数类型和部分工具排名

基线 886332212708e5ec6567b5485d6a3a827d0f0176，独立临时目录 third-proxy。实测对象为四个提供商的非流式 sendMessage 最终 HTTP 请求体。使用合成模型回复、权限筛选后的工具示例、127.0.0.1 MockWebServer，关闭代理、重定向与重试。无真实模型费用、工具执行、用户记录、设备配置或共享 Gradle 构建。

## 1. 修复历史对象参数变成字符串

EnhancedAIService.kt 的 package_proxy 和 CliToolModeSupport.kt 的 proxy 将 params 声明为 object。已有应用执行和历史工具结果关联都使用具体 target 的名称。模型回复通过 XML 中转后，原来 StructuredToolCallBridge、OpenAIProvider 和 ClaudeProvider 的 parseXmlToolCalls 对每个参数一律写入字符串。OpenAI Responses 转换沿用 Chat 的 arguments，因而也受影响。

在这三处共享 StructuredToolCallBridge.replayParameter，严格限于上述两个代理的 params。XML 反转义后由 org.json 解析一个完整对象并核验没有多余内容。保留嵌套数组、对象、数字、布尔、空值、像 JSON 的字符串、空格和 XML 特殊字符。无法作为单个对象读取的值保留历史文本，不合成空参数。普通工具、限定名称调用的业务参数、其他字段保持原行为。GeminiToolSchema 让动态 object 和 array 以 JSON 文本进入其函数声明，继续保持该平台的 string 表达。

测试先让真实 provider 读取一条合成函数调用回复，将输出 XML 与 demo:inspect 的结果送入同一 provider 的下一次请求。下表是捕获后的内部参数类型和整包请求字节。OpenAI 的外层 function.arguments 按协议始终为 JSON 字符串，解析一层之后再检查 params。

| 端点 | 原 params | 新 params | 原始请求字节 | 改后请求字节 |
| --- | --- | --- | ---: | ---: |
| Chat Completions | String | JSONObject | 1,126 | 1,070 |
| Responses | String | JSONObject | 1,174 | 1,118 |
| Claude Messages | String | JSONObject | 1,114 | 1,086 |
| Gemini | String | String | 1,171 | 1,171 |

第一份请求在前后版本逐字节相同。对历史回放仅将基线三个错误的 params 字符串还原一层对象后，整包 JSON 与改后深度一致，含原工具名、目标名、调用 ID 或名称、对应的相邻结果、规则及消息。验证了 n=0、flag=false、嵌套数组含 1、2、字符串“0”、false、null 和对象、JSON 外观的字符串以及 XML 转义。没有观察到丢失或替换为“工具结果缺失”。字节差不等于 token 或账单差。

## 2. 只设置一个工具优先时的剩余顺序

ToolDefinitionOrder.declarations 此前把所有未排工具给同一末位排名，导致它们按发现顺序变化。新增名称次排序键，保留显式名次，仅使未排名称的尾部稳定。CLI、改动列表的提示钩子、同名声明的原序保护不变，未增加或恢复未获准的工具。

固定 use_package 优先，枚举 use_package、read_file、package_proxy 全部六种排列。四个端点的完整请求均从两种排列变为一种，顺序为 use_package、package_proxy、read_file。Responses 自动键也由两个变成一个，没有更改键算法。

## 复跑与限制

bash /tmp/operit-442-cache.19ErJUNz/third-proxy/rerun 使用同目录 before.jar（复制自 providers/final3/lib.jar，涉及的五份 provider 与 bridge 源文件和 88633221 已按字节核对）与现有临时 jvm/kc。改后编译工作树内的三个改动协议文件和 ToolDefinitionOrder，保持其他部分一致。独立 JVM 使用 Android 环境、日志、密钥、端点与存储替身。测试代码移去仅用于应用日志的 JvmAppLogRule，生产解析逻辑保留。合计 2 版 × 4 个端点 ×（2 步代理历史 + 6 排列）= 64 次 HTTP 捕获，见 before.log、after.log、compare.log 和 capture。ProxyParameterReplayTest、ToolDefinitionOrderTest、StructuredToolCallBridgeHistoryTest 共 14 项通过。

未运行 Android 全应用或线上服务。未改变其他工具的 XML 类型语义。历史纯文本中无法区别一个刻意作为字符串发送的对象字面量与对象本身，只有两个明示对象契约的代理字段按该契约处理。平台 org.json 实现对非标准 JSON 的宽容程度可能有差异。未假设缓存命中率或费用变化。
