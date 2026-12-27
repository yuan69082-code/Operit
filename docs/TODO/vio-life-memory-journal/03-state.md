# 心绪和自我认识

原先「私域 → 当前」先展示基础类别说明，事件目录按编号分页。直接把第一页当作最新消息会漏掉刚改变的事情。人格候选和已经采用的内容需要离开当前页分别查找。现在可以从当前感受看到实际变化，再打开当时的依据。

## 从手机查阅

1. 在「私域」选助手，进入「当前」。本机开关保留在前面。情绪按具体经历显示，思念独立查看。点开驱力可看原有规则、变化记录和具体经历。原有规则的数值与编辑入口仍在本页
2. 在「最近的变化」查看记录日期和当时的说明。相同事件只有明确指向上一版、归属相同且两版都在这一批里时，才显示强度变化。点「看当时」打开那条历史记录，点「看依据」看来源。重点安排沿用当时的顺序，逐项点开另看当前记录
3. 在「人格与自我」分别查看已认下的心里话和候选。原文来自记录的名称和完整描述，点标签切换，再点已选标签打开完整记录。停用的认识保留在历史和分类目录。初始角色设定另列，修订、撤回和承接窗口仍由「全部候选与修订」进入

## 看板读取的范围

[读取与归属](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/StateJournalReader.kt) 按选定助手的私聊检查归属。在只读快照上使用原有时间规则，不提交状态报告。基础情绪和个人情绪首批八个分类各看最后存入的一件事。思念按已有的思念分类取值。仅归一化驱力使用百分比。情绪记录强度和当下时间推算值分开呈现，未知强度保留未知。暂停时看板不另算情绪的时间变化。

当前页从最近二十条分类归档中取可见的心理事件、基础变化和采用内容。人格页取最近八次内在变化，以及第一页有效人格和第一页候选里的相关条目。两页分别按记录时间倒排。更早的内容可从原有分类目录、候选翻页和各条历史中查找。分类目录继续使用原分页。候选多于已采用内容时，已采用页使用自己的总条数判断下一页。

[依据](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/StateJournalSource.kt) 读取经过 PrivateStateView 处理的内容。事件引用核对存档校验值，引用记忆时保留当时摘录，有完整归属和修订指针才可打开原版。已有内容声明区分提交时间与填报的形成时间。原文受限、发生变化或缺失时保留相应提示。标识和校验信息放在技术详情。浏览和切换标签都不会让候选取得已读资格，也不会触发采用、外发或新一轮模型调用。

[看板](../../../app/src/main/java/com/ai/assistance/operit/ui/features/settings/screens/StateJournalBoard.kt) 使用 AndroidX 自带的 [FlowRow](https://github.com/androidx/androidx/blob/androidx-main/compose/foundation/foundation-layout/src/commonMain/kotlin/androidx/compose/foundation/layout/FlowLayout.kt) 换行排列标签和驱力。参照 [Effects.kt](https://github.com/androidx/androidx/blob/androidx-main/compose/runtime/runtime/src/commonMain/kotlin/androidx/compose/runtime/Effects.kt) 为异步读取设置助手、页面和刷新条件。两份 AndroidX 实现的文件头均为 Apache License 2.0。本次调用现有组件，没有引入新的运行依赖。

## 验证边界

- 使用蓝伞和修伞店改时的合成记录运行 StateJournalTest、StateJournalProjectionTest，共十五项通过。覆盖精确版本、不同助手和窗口、旧版与撤回、未量化、梦境与私密随记隐藏、已变更的摘录和分页。离线 JVM 使用生产投影函数和从源码单独取出的校验及引用转换函数
- 单独用合成存储替身运行看板读取函数，核对事件乱序、隐藏驱力、关停后不继续投影、群聊拒绝及切换私聊时舍弃旧结果。通过本地 Android Compose API 编译，项目服务使用接口替身。另用 Robolectric 对独立看板做 390 dp 宽度的主机绘制，检查七个驱力换行和人格分栏
- 以上验证没有访问真实记忆、设备或模型。完整应用、真实存储、双机同步和真机上的点按返回需要独立验收

[DONE]
