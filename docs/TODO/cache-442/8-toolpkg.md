# ToolPkg 的分片计数与重试归属

基线为 `11742e1e6d428b8c91fe4756d0b921958e394d89`。此处验证合成 ToolPkg hook 事件、服务计数回调、归一化后的快照和聊天汇总数据。未运行 Android 页面，不能把回调中的 200/100 直接当作用户已经看见 200% 的证据。

## 对照

- **同次尝试只补输出。** 第一个事件为 `{"usage":{"attempt":1,"input":1000,"cachedInput":600}}`，最终事件为 `{"usage":{"attempt":1,"output":70}}`。原回调依次为 1000/600/0 和 0/0/70，统计层则保留 1000/600/70。修复后回调与成功快照均为 1000/600/70，普通输入 400。这里三列依次为总输入、缓存读取、输出。
- **缺报与零。** `{"input":100,"output":3}` 原回调 100/0/3，现为 100/-1/3。只有明确传入 `cachedInput: 0` 才保留 100/0/3。复用同一服务接收完全没有用量的下一次请求，原服务仍返回上一请求的数值，现返回 0/-1/0。AIService 约定 -1 表示未取得可信缓存读数，账本内部使用 null。输入和输出计数器的 0 是旧显示接口的空值，未用作账本证据。
- **矛盾读数。** `{"input":100,"cachedInput":200,"output":20}` 原回调 100/200/20，现为 100/-1/20。两个版本的单包快照均保留总输入 100，读取与普通输入未知。基线 ChatTurnMeter 对上述三个场景的 messageCache 已分别为 600、-1、-1。由此可确认 ToolPkg 实时计数分叉，无法证实本版最终聊天气泡显示过 0% 或 200%。
- **跨片修正。** 同一 attempt 先报 1000/600，后将总量改成 100。原统计快照保留了相互冲突的总量 100、读取 600 和普通输入 400。修复后仅保留总量 100。再补读 20，得到 100/20、普通输入 80。负数、超长整数、非整数及相互冲突的读取别名均不得沿用旧命中。49 亿输入与 43 亿读取按 Long 保留。
- **重试与旧协议。** 无 attempt 是请求级完整快照，第二次只报输出要覆盖前次输入。新版按 attempt 保存分片，顶层和 usage 内的 attempt 或 attemptNumber 都可识别。尝试 2 成功但缺报用量，不得继承尝试 1 的读取。合法最终标号可选回较早的已报快照。最终标号缺失、冲突或溢出时不得将上一尝试作为已确认成功。旧版完整快照也不能混进新协议显式尝试 1。

## 修改位置与限制

`api/chat/llmprovider/ToolPkgJsAiProviderService.kt` 在每次收集时清空显示状态，使用请求私有的尝试映射。回调使用同一尝试合并后的数据，账本仍接收原来的完整或分片快照，最终只按正常完成信号选择。未取得总量时，已上报的单独读取分片可等待同次尝试补全，显示接口暂记为未知。计数器只保留最近一次发布的显示快照，不作为另一请求的基数。

`data/stats/ProviderUsageSnapshot.kt` 仅调整 `toolPkg` 与 `merge` 的 `SOURCE_TOOLPKG` 分支。每次合并后校验读数与最新总量，重算差值，矛盾时撤销旧拆分。无数据库、单价、模型参数、原聊天正文或重试策略修改。

`api/chat/llmprovider/ToolPkgUsageTest.kt` 通过生产 `mainHookRunnerOverride` 注入合成字符串，调用实际 sendMessage、Channel、Stream、hook 结果 JSON 解码和规范化方法。临时运行目录为 `marks/toolpkg/`。使用 `build`、`tests`、`run`，对照 `base-tests.log`、`after-tests.log`、`base-probe.log` 和 `after-probe.log`。探针用同一服务跑 16 组合成序列，使用实际 ChatTurnMeter 和与 TokenTrackingAIService 相同的合并及成功选择方法，未调用持久化仓库。

测试环境为隔离 Kotlin JVM、JUnit 4.13.2、org.json 与协程。Android Context、Mockito 的 Context 创建、日志、未用到的模型配置依赖、JS 包管理器、请求参数的 Map 转换和空历史正文清洗均由最小替身承担。回包解码提取生产函数。未执行真实 JS 插件、Gradle、Android、设备、用户数据读写、外部 API 或账单验证。

最终定向 JUnit 对照共 36 项。基线 28 项既有用例通过，新增 8 项全部复现失败。修复版 36 项全部通过。两组 JVM 的主测试代码相同，原始快照来自 11742e1，修复版包含并行集成的其他 provider 分支，只有 ToolPkg 两个局部改动属于本项。
