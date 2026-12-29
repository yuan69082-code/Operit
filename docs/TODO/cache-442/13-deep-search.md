# 深搜分步缓存回执

基线 886332212708e5ec6567b5485d6a3a827d0f0176，分支 fix/vio-442-cache。

## 已复现

`examples/deepsearching/src/planning/plan-mode-manager.ts` 原 150–166、333–380 行把内部服务的缓存读数直接相加，再通过 `EnhancedAIService.setCurrentTurnTokenCounts` 调用 `ChatTurnMeter.seed`。-1 是缺报标记。Node 执行基线 dist 实际 scoped sender 和汇总逻辑，合成三个子服务均输入 100、输出 10，读取 60、-1、60。捕获旧接口参数 300、30、119。JVM 用原 seed 得到 1/1、119/300，保留两位并向下取整为 39.66%。这是代码及合成桥接复现，未操作真实聊天。

## 修复和验收

- 深搜 TS 和发行 dist 同步替换为每轮私有的原生收集器。每个子服务释放前仅导入已成功完成的原始步骤，保留同一子任务的多次工具请求、修复、读写、长 TTL 及估算标记。JS 不再对 token 求和，也不经 JS Number 转换 Long。
- `EnhancedAIService.beginDeepSearchUsage` 返回本轮收集器，只接收本轮新建且在其私有映射中的内部 ID。拒绝非深搜 ID 和已存在的实例，取出即移除，重复、已关闭或后来被另一轮替换的收集器不能写回。原释放流程仍在 finally。旧接口只接收合计的插件无法证明真实分母和已报步数，保留输入输出数字，读取未知、步骤为空，避免伪造一条 1/1 回执。已有可信单步 seed 路径不变。
- `ChatTurnMeter.appendCompleted` 追加原有 `ChatUsageStep`，沿用既有回执格式。三步样本得到输入 300、输出 30、已知读取 120、读覆盖 2/3、已报输入 200、上界 220、messageCache=-1。由此已报样本为 60%，整轮取 120/300 到 220/300，对应 40%–73.34% 的向外取整范围。未声称整轮为 60%。把 -1 换为明确零时，读取 120、覆盖 3/3、整轮 40%。估算分母不产生完整比例。

## 验证范围

本目录 `third-deep/` 保留合成脚本和日志。基线 `base/js.log` 与 `base/jvm.log`，修复版 `after/js.log` 与 `after/jvm.log`。按项目锁文件校验 TypeScript 5.9.3，使用插件 tsconfig 将结果输出至隔离目录并比对产物。Node 驱动实际执行流程，模拟 Java 对象和子任务回复，验证三次导入、三次释放。JVM 提取新增 EnhancedAIService 桥接段，配合真实 ChatTurnUsage 和 ChatUsageReceipt；上下文、服务外壳和状态流使用替身。非法 ID、重复导入、迟到和过期收集器通过。DeepSearchUsageTest 3 项和原 ChatUsageReceiptTest 6 项全部通过。未运行真实 Android/JS 引擎互调、Gradle、存储、付费模型或页面渲染。新版深搜 dist 需同版宿主的原生接口。

第二轮将当前工作树 ProviderUsageSnapshot.kt 与仪表一并编入同一 jar，并置于 final3/lib.jar 之前运行。after/recheck.log 再次 9/9 通过，数值和防重复检查一致。
