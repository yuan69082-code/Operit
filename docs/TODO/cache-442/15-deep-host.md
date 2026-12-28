# ④ 深度搜索插件与旧宿主

基线 `1e9abdc8ab78a47ca7866cbe803807708fb0c981`，分支 `fix/vio-442-cache`。仅修改 `examples/deepsearching` 的插件和计划管理器、两语文案及类型、对应 dist 和 `tests/host-compat.test.cjs`。没有变更原生计数或宿主路由。

## 已复现和修复

- `ToolPkgCommonBridgePlugin.kt:145–177, 318–347` 在 probe 成功时已选定消息流，正式调用返回 matched=false 不会重新选择普通聊天。基线独立插件在旧应用上先匹配、关闭开关，调用不存在的 beginDeepSearchUsage 抛错后没有任何输出。
- `JsJavaBridge.kt:868–900` 的代理对不存在的方法也可能给出可调用对象。不能只看 typeof。也不能在 probe 中试调 begin，`EnhancedAIService.kt:3225–3228` 会替换当前轮的计数器。
- `src/plugin/deep-search-plugin.ts:135,200,283` 在 probe 使用公开的 Java.classExists 只读检查 EnhancedAIService$DeepSearchUsage。缺少该类时不接管，原有宿主继续路由。菜单说明提示需更新，保留开关状态。没有重发问题、调用旧汇总接口或合成单步回执。
- `src/planning/plan-mode-manager.ts:204–222` 仅在正式执行中创建一次原生收集器，成功后消费开关。如果类存在但调用失败，已经分配的流返回本地化提示，开关不变，无子请求。已登记的取消句柄在 finally 注销。
- `examples/types/java-bridge.d.ts:188` 声明 classExists，`JsEngine.kt:167–175,2144–2149` 通过公开的 JavascriptInterface 调用 `JsJavaBridgeDelegates.kt:230,887–911` 的类查找，使用基于宿主 context 的类加载器。此调用未见额外权限检查。类及方法都有 @Keep。当前 `app/build.gradle.kts:464,489` 的 release、nightly 均关闭混淆，debug、clone 未启用。未验证其他厂商自定义的打包、混淆和权限设置。

## 合成验证

Node 24.22.3 驱动真实 dist/main.js、规划、子任务和总结路径。六项回归在基线通过 3 项，修复后通过 6 项。普通缺方法与旧代理均在 probe 返回 false，未创建服务、未登记取消、未修改开关。关闭开关不启动。当前宿主三次导入三次释放。规划流报错时唯一子服务也释放，返回错误提示。TypeScript 5.9.3 按原 tsconfig 编译，完整输出与提交候选 dist 逐文件一致。git diff --check 通过。

另用 `fourth-deep/public-bridge.cjs` 提取仓库 JsJavaBridge.kt 的 JS 代理，在 Node 执行，只替换 NativeInterface 为合成响应。下表三个环境的 typeof begin 均为 function。

| 合成宿主 | 基线 | 修复后 |
| --- | --- | --- |
| 无原生收集器 | probe=true，正式 matched=false，输出为空，写入 false | probe=false，0 次获取服务、注册、begin、写开关 |
| 当前版 | 英文样本 344 字符，读取 [60,-1,60]，释放 3 次 | 同一输出、同一组读取，注册/注销各 1，完成 1 次，释放 3 次，开关仅写 false 一次 |
| 有类但 begin 抛错 | 已接管、无输出且开关关闭 | matched=true，英文错误 108 字符，注册/注销各 1，无开关写入、无子请求 |

新宿主两次输出 SHA-256 同为 `086a5c959c27dc8da652959b35a6adf00667b5c2bf272daa88b7068ce79ad5b7`，流式拼接与当次最终结果相同。这里验证的是逐步导入与释放。原生 120、2/3 的计算沿用上一轮测试，本轮未重跑 JVM。未运行 Android、QuickJS 真机、UI 渲染、Gradle、真实会话或模型调用。旧宿主实际普通聊天后续行为依赖宿主路由，已静态核对，未联机发消息。新插件要执行深搜仍需要有原生收集器的宿主。

## 续跑

在隔离目录根运行。before 已保存基线 dist，其六项回归预期三项失败。before 和 after 目录各自的 result.log 与 bridge-*.log 为留档结果。

```bash
cd /tmp/operit-442-cache.19ErJUNz
d=checkout/examples/deepsearching
node third-deep/package/bin/tsc -p "$d/tsconfig.json" --outDir "$PWD/fourth-deep/after/dist"
diff -qr fourth-deep/after/dist "$d/dist"
node --test "$d/tests/host-compat.test.cjs"
node --test fourth-deep/before/tests/host-compat.test.cjs
for phase in before after; do
  for host in old new broken; do
    node fourth-deep/public-bridge.cjs "$phase" "$host"
  done
done
git -C checkout diff --check -- examples/deepsearching
```
