# 工具填表与任务回执

过去读出回顾任务后再取操作表会报「未知记忆表操作」。现在可按以下顺序操作。

1. 用 companion_memory 的 maintenance_status 找任务，maintenance_item 带顶层 id 查看原条目、证据和版本。
2. action=form，operation=maintenance_decision。提供顶层 id 时表中带该任务对应版本。不带 id 只给空表，不选中任务，不会执行。
3. 提交时 action=maintenance_decision，顶层带 id，在 details 填 decision、reason 和刚读到的 expected_version。过期先重读，不拿旧证据覆盖新版。maintenance_resume 只用于已暂停任务，带原 id 和 details.reason。
4. 批量处理先核对逐条回执。有成功项时只补剩余项。普通输入错误按字段更正，存储和连接异常保留真实故障。

同时核对日程、等待、书房、感知、事件确认和工具计数。空章节在写入前拒绝，改分类不丢原文，批量确认包含无效编号时整体不提交。回归覆盖取空表和指定编号、版本更替、旧引文、重复确认、错误字段与权限。

[DONE]
