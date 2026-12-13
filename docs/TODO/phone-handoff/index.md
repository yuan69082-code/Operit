---
fork: https://github.com/yuan69082-code/Operit
branch: fix/mobile-continuity
---

# 双机接续

- 冷启动时的压缩可能将多批原文合成超长请求。先处理不可见内容，按上限分窗，逐窗继承已审摘要。分窗只用于本次请求。
- 在发送时把语音条和附件保存在持久目录，通过现有的附件通道传输和校验，接收机可以脱离发送机查看。
- 在本机提供 PRoot 兼容设置与启动诊断，配置命令绑定到初始化完成的会话。
- 应用更新按双端预览发布通道查询，明确区分内嵌终端，允许重新检查。

验证包括超长工具返回、单条超长文字、历史摘要、双机文件引用、更新顺序以及 Android 构建。手机上仍需验证特定内核的实际执行结果。

## 终端与构建

终端使用固定的 OperitTerminalCore 子模块。Android 测试和构建在检出后应用 [内置终端补丁](../../../ci/script/embedded-terminal.patch)。本地在干净的子模块上执行一次以下命令。升级子模块时需核对补丁能否干净应用。

```sh
git submodule update --init terminal
git -C terminal apply --check ../ci/script/embedded-terminal.patch
git -C terminal apply ../ci/script/embedded-terminal.patch
```

## 数据范围

通过已配对会话的原文件通道传输。发送前将临时附件保留为按 SHA-256 命名的本地副本，文件下载校验成功后才推进同步位置。旧语音不能按时间猜配，未选中的录音和未发送的草稿不会因此上传。超过单文件上限或原文件不存在会明确标记，不阻断后续消息。
