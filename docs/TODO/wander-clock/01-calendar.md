# 漫游日程

普通活动每格可有两件，漫游必须找到连续空档。先用 companion_life 的 free_status 查日期、计划版本与漫游授权。free_plan 在原增量写入上支持以下参数。

```json
{"date":"2026-12-23","expected_version":0,"wander":"random","minutes":30}
```

省略 minutes 使用助手在本机的设置。now 只适用于今天。指定时段与重复规则沿用 activity=wander。延长或改期用 free_edit，重复项明确选择 occurrence 或 following。可用 free_progress 继续、暂停、结束或取消。错过、失败或已取消的漫游没有自动补做。

日历的版本读写、相邻日期、尚未展开的重复安排和可用区间一起核对。局部策略和模拟存储共 69 项通过。反例包括占满当天、跨日睡眠、过期版本、关闭自行预约、关闭延长和已取消后再次调度。

[DONE]
