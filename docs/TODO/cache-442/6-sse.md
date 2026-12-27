# SSE 跨行用量专项

确认基线 `fix/vio-442-cache` 的 `11742e1e6d428b8c91fe4756d0b921958e394d89`。只改三个供应商类的读取处、新增 `SseJsonFrames.kt` 与 `ProviderSseUsageTest.kt`。未改计费、用量归一化、ToolPkg 或结束条件。没有真实请求、账单、用户数据或 Gradle 操作。

## 最小复现

正文先完成，此后同一个 SSE 事件跨两行返回缓存数据。以下例子可直接替换 Gemini 的最后一个用量事件。两行之间没有空行，第二行后保留空白行。

```text
data: {"usageMetadata":{"promptTokenCount":1000,"cachedContentTokenCount":
data:600,"candidatesTokenCount":8,"thoughtsTokenCount":2}}

```

基线在 `OpenAIProvider.kt:3120–3149`、`ClaudeProvider.kt:1524–1546`、`GeminiProvider.kt:1613–1638` 分别把每一个物理 data 行当成完整 JSON，因而无法解析。Responses 的 response.completed 被切开时还会漏掉完成信号。Vertex 使用 Gemini 的同一读取器。单行 `data:` 后有无空格在该基线均有效，不能把更早版本的无空格问题算到本次改动。

## 做法与边界

每个 HTTP 响应有独立的拼接器。按 [WHATWG SSE 格式](https://html.spec.whatwg.org/multipage/server-sent-events.html#event-stream-interpretation) 处理冒号后可选的一个空格，相邻 data 字段之间保留 LF，注释和 id、event、retry 不作正文。可参考 [OkHttp SSE 的 ServerSentEventReader](https://github.com/square/okhttp/blob/master/okhttp-sse/src/main/kotlin/okhttp3/sse/internal/ServerSentEventReader.kt) 的逐字段拼接方式，项目为 [Apache-2.0](https://github.com/square/okhttp/blob/master/LICENSE.txt)，没有复制库实现或新增依赖。

本工具限定于每个事件一个 JSON 对象的模型协议。为兼容不发送空行的现有端点，一旦外层对象闭合就交付原解析器，无须等下一行到达。括号扫描跳过字符串与转义，单次只扫描新字段。空行丢弃未完成对象。单独的 `[DONE]` 交原有终止处理。完整对象本身不代表 HTTP 尝试成功。原始 Gemini 数组、Claude JSONL 及非流响应仍走各自路径。多行缓冲参照现有 Gemini 订阅适配器设 16 Mi 字符上限，超出后丢弃当前事件至空行或终止符，普通单行未新增长度限制。

## 真实供应商代码的合成回放

复用 `report.md` 中的 Kotlin 2.2.21 和进程内 OkHttp 拦截器。合成响应直接交给实际 provider.sendMessage。对照组为 `final/src`，已逐份核对与 11742e1 一致，桌面 org.json 的 null 参数显式类型调整同前。实验组 `sse-after/src` 相比对照只变更上述三个读取处及新增拼接器。每组共 91 个请求，每个场景只允许一个请求。日志为 `final/sse.log` 和 `sse-after/sse.log`。

| 试验 | 数量 | 基线 | 修复 |
|---|---:|---|---|
| 单行、紧凑单行 | 22 | 全部读到 600 | 全部不变 |
| 跨两行、跨行且无空白分隔、CRLF 加注释及空 data、格式化多行，各 11 组 | 44 | 丢失读数或完成信号 | 全部 1000 输入、600 读取、10 输出 |
| 最后一个完整跨行对象不带尾换行，Responses、Gemini、Vertex、Gemini 通用 | 4 | 丢失读数或完成信号 | 全部读到 600 |
| 空白行隔断不完整对象 | 11 | 10 组有独立结束信号但读数未知，1 组缺完成信号 | 相同，不跨事件拼接 |
| 只有用量无正常结束的截断响应 | 5 | 没有成功序号 | 相同 |
| 终止符或 message_stop 后再发零读取干扰帧 | 5 | 保持 600 | 相同 |

11 种配置包括 OpenAI Chat、Responses、Claude 原生 message_start、Anthropic 通用 message_delta、Gemini、Vertex、OpenAI 通用、DeepSeek、SiliconFlow、OpenRouter、Gemini 通用。有效场景中正确提取数由 22/70 到 70/70。这是固定合成输入的解析覆盖率，无从推断任何真实命中率或节省金额。

## 验收与复跑

独立修复后另复跑上一份报告的 45 组输入，`cmp final/probe.log sse-after/full.log` 确认日志逐字相同。随后纳入并行修改的流式用量合并及工具顺序，`sse-combined/sse.log` 的 91 组结果保持一致，`sse-combined/frame-results.log` 仍为 28 项通过。

`sse-after/frame-results.log` 中 28 项通过，其中新增 3 项、既有取消与中断 17 项、其他工位的请求设置和断点 8 项。临时测试副本只替换 Android、日志、密钥和 Mockito 依赖，使用真实 EndpointCompleter。新增三项覆盖嵌套 JSON 和转义、空行切断及无空行、五个主端点的跨行 HTTP 用量和成功序号。未验证 Android 设备、第三方代理实际发包或超长事件内存峰值。

在本报告目录运行以下命令可重新检查已保留的隔离产物，再合编最新分支。每次构建生成独立的目录。前一份 `report.md` 中的 final 目录是本专项基线，复核前应保留原 final 目录。

```bash
bash sse-probe.sh final sse-after
bash sse-tests.sh sse-after
bash build.sh sse-current
bash sse-probe.sh sse-current
bash sse-tests.sh sse-current
```
