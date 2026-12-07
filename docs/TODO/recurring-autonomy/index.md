---
repository: https://github.com/yuan69082-code/Operit
branch: feat/recurring-autonomy-recovery
---

# 重复安排与有界补做

现状：只有单次日历；异常结束后暂停；权限检查和实际工具执行之间可能跨越时间边界。
目标：每日、每周、每 N 天的用户留言安排；漏掉时补最近一次；异常停止可有限续接，补做只占空档；不并发运行、不挤掉后续安排。

范围：沿用 PrivateTime 日历、归档与 SubjectLife / CompanionRuntime 单执行队列，扩展安排表单和回执，不改主题、内部状态、工具实际权限或模型通道。

实施与验证见 01-implementation.md。合并发布沿用现有 CI。
