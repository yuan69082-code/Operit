# 文件保留与工作区草稿

本次增量从工具分支 `c4856c3f5` 到 `d46f6c664`，主线比对点为正式 +442 的 `bf6552ec0`。各项对照使用合成文件和受控执行器。下面的点按路径供设备复核，尚未在 Android 上点按、截图或验证升级。

## 从聊天打开工作区

在文件页选择两个不同来源，在各自目录准备同名的 `same.txt`，内容分别为 A 和 B。先打开 A，再从 B 打开，修改 B，分别试普通保存及关闭标签时保存。只有 B 应收到一次新文本。同一路径的两个标签按来源区分。切回 A 后原文仍是 A。

在隔离环境让 B 拒写，两种保存按钮都应显示失败，保留标签、草稿和未保存状态。编辑后立即保存应取点击时的内容。保存中继续输入，旧回执不能关闭标签或清除后来的编辑。已提交写入后选择离开不会撤销写入。保护范围是当前工作区的存活标签，未增加持久化草稿库。

- `9001a3861` 让 FileManager、WorkspaceEditorFiles、WorkspaceManager 和预览共同使用文件来源。修正编辑器在一次重绘前输入再撤销时漏报最终文本的问题。提取实际打开、新建、保存、关闭回调做了六项入口对照，另测晚到回执、过期点击和解绑提示。
- `d46f6c664` 覆盖同属 Linux 环境的两个 SSH 会话。旧标签遇到另一主机、断开改走本地或同 ID 的新会话，合成通道原先六次误写。候选六次均未写入，标签仍有草稿。重新选中仍然存活的原会话后，六次补存只写入原会话。真正断开后重连会创建新会话，需要复制草稿并重新打开核对。
- 文件列表携带进程内的来源标记，目录项操作和存盘时核对当前提供器，检查与 I/O 使用同一个对象。标记不参与会话选择或授权，不序列化。没有标记的日常工具调用维持现有路由。七项工作区 JUnit 通过。

## 在文件页新建，或在聊天提交文件工具

在隔离目录写入 15 字节 `KEEP-0123456789`。在文件页点新建并输入同名，原件应保持 15 字节。换空闲名称应能创建空文件。打开已有文件，主动清空再保存应得到零字节。普通覆盖、追加仍沿用原授权。

- `36214b0f8`、`08080af72`、`5fe427d46` 让新建请求一直传递到最终打开。工作区、`create_file` 和 `apply_file(type=create)` 显式传入 `create_only=true`。检查后被人抢先创建的目标原先从 15 变 3 字节，现在保留 15 字节。两个别名的 20 项对照通过。标准路径 50 轮双写竞争各一人成功，本地 Linux 八路并发一人成功。
- 本地 Linux 使用固定终端的路径映射。两种运行模式映射到不同地点时，排他新建在打开前报错。固定终端模块 `045868988e4091d613cb34b2941057703899b96e` 的 SSH 提供器只暴露覆盖和追加。**SSH 排他新建仍不可用**，请求返回失败和 `changed=false`。受控 SFTP 通道观察到零次打开、零次写入，普通保存与追加各写一次。需要终端模块在同一 SFTP 会话提供独占创建。独立执行远程命令会重新查询连接，普通重命名也可能替换目标。
- `757ce0252` 先在 shell 私有临时目录写完并核对块，再向目标提交一次。原 15 字节追加 25000 字节，模拟第二块失败，原实现得到 37303 字节并报成功。候选追加和覆盖都保留 15 字节。正常多块 UTF-8、空写和 30 轮双写竞争通过。采用 Debian mksh R59，尚需验证手机的 Shizuku、临时空间和挂载行为。最终复制中断可能已有部分字节落盘，丢回执时返回 `unknown`，先查目标，不能重放追加。连接中断可能留下临时文件，预检后若被同时换成 FIFO，打开可能等待。
- `ea992f135` 处理聊天 XML 重复字段。先空后非空的 `content` 或 `base64Content` 原先会清空文件。普通、流式及直调路径的 52 项合成对照通过。重复载荷在写入前报参数错误，漏传仍被拒绝。唯一明确的空字符串仍可清空。授权描述与实际追加、新建模式一致。
- `42b062d0e` 让 `read_file_full(text_only=true)` 无损解码后再给编辑器。含旧编码的 1204 字节样本原先重编码成 1212 字节，现提示保留原件另存 UTF-8 副本。空文件、合法替换字符、换行和 emoji 可读。普通文本带页码会提示用 `read_file_part` 按行读取，未标后缀的 PDF 仍能按页读。四条读取路径 31/64 改为 64/64。保留原只读预览。

## 从聊天工具复制、移动或删除测试仓库文件

只用合成的授权树和测试目录。在工具测试或受控聊天工具调用中观察实际目标、源文件和回执。旧版危险的删除反例只在内存提供器运行。

- `f452e2172` 对 `copy_file` 使用相同的环境解析来描述权限与实际派发。`environment=linux` 且 `dest_environment` 为空、空格或制表符时，原先本地同路径文件从 15 变 8 字节。现在三次均保留 15 字节，按共用环境复制。显式跨环境及仓库 URI 与本地路径组合仍可用。
- `3a83ac302` 处理 SAF 目录加载中、离线、复核时状态变化、同名父目录和短读。加载中或报错的空列表不能证明目录为空。路径有多个匹配的父目录时，先取得无歧义的文档 URI。文件元数据为 15 字节却只读得 3 字节时，保留原件和已有目标。已创建的新目标可能部分完成。源大小未知仍可正常移动，无法仅凭长度排除提供器静默少发。
- SAF 合成提供器对照从 31/53 到 53/53，另有两条单端空白的混合路径通过。通过变更方法与测试的 Android 9 API 定向类型检查。SAF 没有跨提供器全树事务，复查后仍可能发生外部并发修改。根据现场区分未写入、`partial` 和 `unknown`，不得在结果未确认时自动重放。

## 独立复验与集成

先审 ToolInputs、ToolRegistration、SystemToolPrompts 与 SystemToolPromptsInternal 的共用参数、权限说明、错误返回。再审 FileBindingService 和工作区的调用链。合并其他候选时要核对同名工具注册、预览路径、保存回调和合并后实际使用的终端模块版本。

常驻测试位于 app/src/test。按仓库已配置的 Android 变体执行 WorkspaceEditorFilesTest、LinuxExclusiveCreateTest、DebuggerFileWriteTest、SafTransferReceiptTest、DocumentReadEntryPointsTest 和 ToolInputsTest。隔离验证使用宿主 Kotlin/JVM、临时文件、受控会话及部分入口提取，不能代替整应用编译、Robolectric、设备点击和云盘验证。此增量不改授权策略、数据库、签名、Gradle 或版本号。代码撤回无法恢复已写入数据。

## 核对依据

- [Android DocumentsContract](https://developer.android.com/reference/android/provider/DocumentsContract#EXTRA_LOADING) 与 [AOSP 实现](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/core/java/android/provider/DocumentsContract.java)，Apache-2.0。核对目录加载、错误和可空大小。
- [Android Files.newOutputStream](https://developer.android.com/reference/java/nio/file/Files#newOutputStream(java.nio.file.Path,%20java.nio.file.OpenOption...))，核对 CREATE_NEW 与普通覆盖的区别。
- [Android mksh](https://android.googlesource.com/platform/external/mksh/+/1548076841f243748a3f56da23b38794d437bc12/src/exec.c#1435)，MirOS Licence。核对 noclobber 的普通文件及特殊节点行为。
- [JSch 0.1.55 源码](https://repo.maven.apache.org/maven2/com/jcraft/jsch/0.1.55/jsch-0.1.55-sources.jar)，BSD 风格许可证。对照 [OpenSSH PROTOCOL](https://github.com/openssh/openssh-portable/blob/master/PROTOCOL) 复核 POSIX rename 可能覆盖目标。
