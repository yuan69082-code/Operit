# 事物档案与原始依据

以前查询要分别翻时间线、关系与旧版。现在用同一条已发布记录的 UUID 展开一层，点分支继续查。读操作不合并同名记录，不把修订或回想当成新事件。关联以保存时明确写入的关系为准，无关系的旧记录仍可检索。

## 给助手的查阅顺序

1. 当前私聊自动确定归属。在 companion_memory 使用 action=search 和 details={"query":"关键词或别名"}。从 items 取 uuid，不能用标题猜编号。
2. 用 action=story 和顶层 id=该编号查分支、最新发展、分歧、未结线索与已绑定状态。按 next_offset 翻页。latest_update 仅指有明确 updates 关系的最新一条，尚须核对分歧。
3. get 查现行正文及 evidence，source 用其中的 source 编号查逐字原话，history 核对旧版本。thread_get 复核共用来源的未结事项。不要把某天一次表现说成永久改变。
4. 当轮用户的唯一原话可用 action=form、operation=quick_save。需要保留关系时，用 form 的 save 新建，update 取修订表。按 submit 指定的 action=save 提交填好的 template。核对 saved、receipt 和 index_ready。
5. 持续主题单列 topic、object、person 或 place，别名放 tags。有依据的分支用 part_of，经历用 about，后续用 updates，矛盾用 contradicts。理解和体验分别记 interpretation、self_experience。独立事件不要相互覆盖。省略 links 保留原关系，空数组会清除出向关系。

当日池仍按原来源和具体记忆点标注。夜间审核先读原话与成功回执，不能直接把草稿当结论。内部状态、人格、行动与便签保留原采用流程。完整规则在 action=contract，分步指引分别查 id=read 和 id=write。

[DONE]
