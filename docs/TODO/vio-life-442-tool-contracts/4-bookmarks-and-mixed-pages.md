# 书签换绑、环境与混合页

本批对照从 `161dc065d` 到 `2fc712d72`。以下入口均使用同名合成文件验证，正文只在宿主机上的测试目录读写。Android 界面、真实授权、移动端 OCR 和云盘仍待独立复核。

## 工作区的目标身份

在聊天工作区展开文件浏览器，选择已授权目录 B，打开 `same.txt` 后编辑。保留标签，再打开浏览器，移除书签 B，把另一个测试目录 D 命名为 B。D 的同名文件存有 15 字节。在旧标签直接保存，另做一轮关闭时保存。

原入口会把 D 改成 13 字节并清除草稿。现在应显示来源已更换，保留旧标签和编辑内容，两处原件不变。刷新并重新打开当前目录的文件后可另行编辑，只写新文件。即使书签名字和文件路径相同，两份草稿也分开。

`2fc712d72` 的 DirectoryListingData 与 FileEntry 在内存保留树和文档 URI 对应的标记，目录、标签、预览缓存及写入请求都区分来源。这些字段不进入目录结果或标签的序列化内容。标记只参与核对，无法选择其他授权。保存时只写已核对过的文档 URI。文件改名或原 ID 消失时不会擅自创建替代文件。如果切换发生在核对完毕后，已经取得的句柄仍指向原件，不会重新按书签名选择另一目录。

33 项隔离入口对照覆盖原书签保存、明确空写、权限拒绝、晚到回执、同目录换 ID、换提供器、旧列表新建与删除。另有 8 项工作区 JUnit。此处验证的是目标身份，不处理同一文档内其他应用并发修改内容的版本冲突，也未增加跨进程草稿存储。

## 调试器路由

在两端的隔离目录中准备同路径的 15 字节文件。在调试模式提交 `write_file`，设置 `environment=Linux` 和 `content=xyz`。旧入口显示 Linux，实际把 Android 文件写成 3 字节。现在 Linux、LINUX、linux 及首尾空白按同一规则解析，说明与派发一致。缺省或空白环境沿用 Android，未识别的名称在写入前返回可更正错误。书签名称保留大小写，混合复制分别解析两端。

`024179201` 调整 ToolInputs、ToolRegistration、StandardFileSystemTools、DebuggerFileSystemTools。普通、流式和直接调用共 234 项对照中，错误改动本地副本由 84 次降到 0。混合 URI 双向 16 项、非法目标 8 项、创建与编辑别名 20 项通过。另核对了递归删除提示与实际布尔值。该项只核对权限说明，未执行真实递归删除。

## 云盘移动

`453b3e15f` 在移动前核对源长度，目录会先核对所有文件。目录元数据没有长度时仍可用真实文件描述符长度确认。两者均不可用时，移动在写目标之前失败并返回 `changed=false`。此时可以主动用 `copy_file` 另存副本并核对原文，复制不会移除原件。普通复制不能仅凭未知长度的 EOF 证明完整。

内存提供器保有 15 字节却在第 3 字节静默结束，基线在单文件和目录移动时都删除源。现在均保留。反向模拟目标静默少写，源文件仍在，目标可能不完整，返回 `partial`。空文件、有明确长度的文件及目录仍可移动。含上一轮反例共 56/66 改为 66/66。相同长度的内容替换、提供器错误报告相同大小和外部并发写入仍超出长度校验的证明范围。

## 在聊天提及混合 PDF

在工作区选择 `@mixed.pdf`。第 1 页是原生文字，第 2 页是扫描图，第 3 页只有页脚能选中，正文在图片内。旧入口把页脚当成唯一文字，又未说明范围。现在第 3 页会标明仅提取文本层，并说明使用 `read_file` 保留路径和环境、设置 `start_page=3` 与 `end_page=3`。单独读这一页时保留页脚，另列实际 OCR 结果。渲染失败、不可识别或仅重复页脚时提示查看原件或将该页作为图片上传。

`d7d00c98f` 在 PDFBox 现有文本遍历中识别实际绘制图片的页面。多页预览不会把所有插图页都送去 OCR。原生文字单独读取、纯扫描页和取消语义保留。初次扩展检查中 22/23 通过，未通过的是无后缀 `@mixed` 自动附加。这个入口保持原有纯文本要求并明确提示改用 `read_file`。另验无后缀手动原路径读与其他入口共 25 项通过。宿主机用 Poppler 与 Tesseract 独立识别样本后把输出传入测试回调，未验证手机真实识别精度。PDFBox Android 的 [DrawObject](https://github.com/TomRoush/PdfBox-Android/blob/v2.0.27.0/library/src/main/java/com/tom_roush/pdfbox/contentstream/operator/DrawObject.java) 属 Apache-2.0。[DocumentsContract](https://developer.android.com/reference/android/provider/DocumentsContract.Document#COLUMN_DOCUMENT_ID) 和 [ParcelFileDescriptor](https://developer.android.com/reference/android/os/ParcelFileDescriptor#getStatSize()) 给出稳定 ID 和长度未知时的语义。

## 集成检查

独立复核需覆盖 DebuggerEnvironmentRoutingTest、SafTransferReceiptTest、WorkspaceEditorFilesTest 和 DocumentReadEntryPointsTest。还要检查工作区同名标签的区分、手机授权提示、旧标签保存失败后的实际可编辑状态、真实云盘移动与本地 OCR。宿主用例抽取 Kotlin 生产方法、Android 9 API、受控文件提供器及临时目录，尚未运行整应用、实际设备或升级测试。未改数据库、签名、版本、构建或发布配置。
