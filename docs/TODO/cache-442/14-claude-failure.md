# Claude 兼容流错误尾帧复核

基线为 fix/vio-442-cache 的 1e9abdc8ab78a47ca7866cbe803807708fb0c981。用 cmp 确认 providers/final4/src 中 ClaudeProvider.kt、LlmRetryPolicy.kt 与基线逐字节一致。仅改两份仓库文件，分别是 app/src/main/java/com/ai/assistance/operit/api/chat/llmprovider/ClaudeProvider.kt 与对应的 test/java 路径下 ClaudeCompatibleResponseTest.kt。git diff --check 通过。

## 复现与结果

应用拦截器直接提供合成 HTTP 200 响应，通过完整 ClaudeProvider.sendMessage().collect 统计实际文本中的工具标签、请求次数、usage 报告所属尝试、最终成功回调及异常因果链。首帧是完整的 use_package(sample) 调用，finish_reason 为 null，附带 prompt_tokens=1000、cached_tokens=600。将四种错误尾帧分别放进有 [DONE] 的 SSE、无 [DONE] 的 SSE、直接 JSONL、前置心跳的缓冲 JSONL。每组 4 个样本。

| 末帧 | 基线 | 修改后 |
|---|---|---|
| error.code=429 且首个 choice 的 finish_reason=error | 4 次错误完成并输出工具 | 4 次抛错，保留 429 |
| 仅 error.code=429，无 choices | 1 次错误完成并输出工具，3 次普通断流丢失 429 | 4 次抛错，保留 429 |
| 仅首个 choice 的 finish_reason=error | 4 次错误完成并输出工具 | 4 次抛错，未编造状态码 |
| type=error 且 error.code 为字符串 429 | 1 次错误完成并输出工具，3 次普通断流丢失 429 | 4 次抛错，保留 429 |
| 正常 finish_reason=tool_calls | 4 次正常完成，输出工具各 1 个 | 同前 |

16 个错误样本的错误成功和工具输出从 10 次降至 0 次。其余 6 次由通用断流改为可识别的 429。修改后错误样本的 final 都为空，带码样本均可在异常链读取 429。此前已上报的首帧仍为 reports=[1]，不代表成功完成。另测以下路径。

- 开启重试，第一次报 429，第二次正常返回 use_package(replacement)。请求 2 次、重试通知 1 次、reports=[1,2,2]、final=[2]，工具标签仅 1 组且参数仅含 replacement。400 对照只发 1 次请求，未输出工具，无成功回调。
- 工具和错误同帧、先有结束标志再报错、流式整包 JSON 及非流 message 中 finish_reason=error，均没有输出工具或成功回调。显式 error=null 保留正常工具行为。
- JUnit 在基线对 ClaudeCompatibleResponseTest 执行 8 项，原 5 项通过，新增 3 项均失败。新代码叠加原 ProviderUsageFrameTest、ProviderUsageCancellationTest、ProviderSseUsageTest、ClaudeCacheBreakpointsTest 共 39/39 通过。

## 原因及修复

基线 ClaudeProvider.kt:1410–1439 中，非空 finish_reason 除 null 和 none 外都曾将 streamCompletionConfirmed 置为真。仅含错误对象的帧被忽略，随后 [DONE] 也能触发成功。于是约 1851–1859 行渲染了待提交工具并成功结束。

现 ClaudeProvider.kt:1120 的 throwIfFrameError 在 1476、1496、1539、1598、1828 行处理解析后的 JSON 对象。检查发生在接收文本、工具、完成标志前，且位于仅包裹 JSON 解码的 runCatching 之外。遇到错误对象、非空 error 文本、type=error 或首选项 finish_reason=error 即抛错。错误对象的 400–599 数字码或相应字符串经现有 HttpStatusException、Retry-After 和 LlmRetryPolicy 处理。其余错误经 IOException 处理。未修改重试预算、计价、工具执行或归一化。对应新增回归位于 ClaudeCompatibleResponseTest.kt:80、103、119。

## 证据和续跑

在 /tmp/operit-442-cache.19ErJUNz/fourth-claude 中运行。探针明细为 before.log、after.log，汇总为 summary.log。最后一条命令刻意用旧代码运行新测，应仅有新增 3 项失败。

```bash
cd /tmp/operit-442-cache.19ErJUNz/fourth-claude
bash probe.sh before
bash probe.sh after
bash matrix.sh
bash tests.sh
source ./local.sh
java -cp "tests.jar:before.jar:$dir/lib.jar:$j/*" org.junit.runner.JUnitCore com.ai.assistance.operit.api.chat.llmprovider.ClaudeCompatibleResponseTest
```

## 边界

运行环境为 Kotlin/JVM。基线使用只读 providers/final4/lib.jar，修复版优先加载本地编译的 ClaudeProvider，两组均编译真实 EndpointCompleter。Android Context、密钥和日志沿用已有桩，仅在临时测试副本中替换对应 mock。没有联网、真实模型、设备、真实用户记录、Gradle 或实际工具执行。此次观察的是兼容层在成功边界才输出的 XML。未覆盖已逐字输出的原生 Claude 工具块撤回、格式损坏的非 JSON 错误、已过 [DONE] 的内容或其他 choice，也不推断后台账单。TokenTrackingAIService 的上层计量回放见[第 16 项](16-usage.md)。
