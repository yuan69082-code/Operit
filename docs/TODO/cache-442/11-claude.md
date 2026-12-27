# 第三轮复核 · Claude 兼容响应和官方缓存断点

在 fix/vio-442-cache 的 886332212708e5ec6567b5485d6a3a827d0f0176 基线上核对。用 cmp 逐字节核对 providers/final3/src 中 ClaudeProvider 和 ClaudeCacheBreakpoints 均与基线一致。合成 OkHttp 应用拦截器直接回包，未联网、未执行工具、未调模型、未运行 Gradle 或连接设备。

## 结果

| 输入 | 88633221 实测 | 变更后实测 |
|---|---|---|
| SSE、直接 JSONL 先报 prompt_tokens=1000 和 cached_tokens=600，末帧只报 completion_tokens=70 | 归一化为未知、未知、70，实时为本样本估数 18、未知 -1、70 | 实时与归一化均为 1000、600、70，文本 hi，完成一次 |
| SSE、JSONL、整包非流仅含 use_package(sample)，工具开 | 成功一次但文本空 | 每次还原一组完整的原生工具 XML，含 package_name=sample |
| ANTHROPIC 的 api.anthropic.com 默认端口、显式 443 | 4、5 | 4、4 |
| ANTHROPIC_GENERIC 的同一官方目标 | 5、5 | 4、4 |
| 两种枚举的未知中继 relay.invalid | 5 | 5，保留现有策略 |

新增 ClaudeCompatibleResponseTest 在基线 5/5 失败，变更后 5/5 通过。与原 ProviderUsageFrameTest、ProviderUsageCancellationTest、ProviderSseUsageTest 和 ClaudeCacheBreakpointsTest 合跑 34/34 通过。新增用例还覆盖前置心跳触发的缓冲 JSONL、重复尾帧、交错调用片段按 index 对齐、工具禁用时保留混合文本、缺终帧、损坏参数、长度截断、大小写和未知目标。旧断言中 Generic 改用未知中继，官方 Generic 正例由新测试覆盖。

## 实现和范围

生产目录为 app/src/main/java/com/ai/assistance/operit/api/chat/llmprovider，测试在对应 test 目录。

- ClaudeProvider.kt 基线 1372–1381、1530–1539、1825–1834 把每个兼容流分片当成完整快照。现约 1410–1449、1467、1571、1792 统一走同一分片处理函数并标记为部分更新。缓冲分支用 JSONTokener 验证确实只有一份整包，防止 JSONObject(String) 吞下首行后掩盖后续 usage。仅一行的 delta 按流式分片处理并检查结束条件。完整非流快照语义保持原样。
- ClaudeProvider.kt 基线 1249 及上述分片只提取 content。现约 1110–1172、1314、1338、1851 每次尝试独立聚合兼容 function 参数，完成后才复用 Claude 原有 tool_use 转 XML 路径。禁用工具时忽略附带调用并保留正文，只有调用且禁用、损坏或截断时不会把空答标成成功。损坏调用的解析错误不触发自动重试。不会主动执行工具。247 附近的历史参数改动属于同组另一工位。
- ClaudeCacheBreakpoints.kt 约 81–93 以 URI 的协议、主机、端口、路径等判断同一官方目标。仅 https、api.anthropic.com、默认或显式 443、标准 /v1/messages 路径，兼容补全和尾斜杠。排除用户信息、查询串、片段、非标端口和其他域名。没有添加新缓存策略，也没有修改用户自带的断点。断点数量是请求结构，不能证明服务端命中或账单变化。

## 复跑

在 /tmp/operit-442-cache.19ErJUNz/providers/third-claude 依次执行以下命令。前后探针输出见 before.log、after.log，回归结果见 oldTests.log、results.log。最后一条专门在旧代码上运行，应有五项失败。

```bash
bash runprobe.sh before
bash runprobe.sh after
bash tests.sh
source ./local.sh
java -cp "tests.jar:before.jar:../final3/lib.jar:$j/*" org.junit.runner.JUnitCore com.ai.assistance.operit.api.chat.llmprovider.ClaudeCompatibleResponseTest
```

## 待审边界

验证使用 JVM 和 final3/lib.jar 的 Android、日志、密钥等本地桩。覆盖了真实 ClaudeProvider、ClaudeCacheBreakpoints、EndpointCompleter 和同步改动的 StructuredToolCallBridge，归一化器沿用 final3/lib.jar 的基线，主控最终合编另核。未测试真实网络、Android org.json 容错差异、上游工具执行或端到端 UI。兼容工具仅覆盖首个 choice 中标准 function 调用，参数须能组为一个对象。遇到调用参数完整重复而非增量、未知工具协议、单行 JSONL 缺完成标志等情况，不尝试猜测或代为执行。未知中继保留原行为，任意自定义断点自身超过四个时也不擅自改写。
