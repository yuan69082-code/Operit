# 原生文档读取

+442 的标准读取先在原件旁写临时文本，仓库和 Linux 使用其他读法。目标是在合法读取权限内直接解析，保留输入路径与环境。按页限定 PDF 提取范围，区分无文字、损坏和需要授权打开，并防止长行截断后无法继续。

## 实现依据

- [PdfBox-Android](https://github.com/TomRoush/PdfBox-Android) 使用 Apache-2.0 许可。沿用应用初始化的资源加载器和 2.0.27.0 解析器。[PDFTextStripper 页码约定](https://pdfbox.apache.org/docs/2.0.13/javadocs/org/apache/pdfbox/text/PDFTextStripper.html) 将 startPage、endPage 均按 1 起算并包含终点。按物理页码归并，避免第一张空白页把后续引用错移。
- [Apache POI 文本提取](https://poi.apache.org/text-extraction.html) 使用 Apache-2.0 许可。沿用 5.2.3 的 WordExtractor、OPCPackage 和工作簿读取。表格读取已保存的值，不运行外部公式。演示文稿按关系表查找幻灯片顺序。
- [Android PdfRenderer](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer) 接受可定位的描述符，按 0 起算打开单页。图片页使用应用现有本地中文识别能力，用完即释放位图、页和渲染器。

## 平台核对

桌面上 XWPF、XSSF 解析正常，隔离 Android 公开 API 缺失的 StAX 类后，两个入口都会在 XMLBeans 初始化时访问 javax.xml.stream.XMLStreamException。缺类过滤实验使用相同样本，单独排除桌面 AWT 时 57 项通过，单独排除 StAX 时 48 项通过。应用现有 ProGuard 规则中的 dontwarn 不能提供运行时代码。实际 APK 是否包含其他依赖传递的 StAX 尚需在设备确认。

文档读取现通过 POI 的只读 OPCPackage 解析关系，用 Android 支持的 SAX 读取 DOCX、XLSX 和 PPTX。按关系顺序读取正文、表格、页眉、注释和幻灯片，排除删除修订及链接目标。XLSX 识别内联、共享及富文本字符串，按格式和工作簿日期基准显示缓存值。未重算公式。DOC 和 XLS 沿用二进制 Office 解析器，没有新增依赖。参考微软的 [Word 文档结构](https://learn.microsoft.com/en-us/office/open-xml/word/structure-of-a-wordprocessingml-document)、[共享字符串表](https://learn.microsoft.com/en-us/office/open-xml/spreadsheet/working-with-the-shared-string-table) 与 [工作表单元格](https://learn.microsoft.com/en-us/office/open-xml/spreadsheet/how-to-retrieve-the-values-of-cells-in-a-spreadsheet)，实现没有复制示例源码。

同一批真实合成文件在完整 JVM、Android API 26 和 35 缺类过滤下各 57 项通过。另用 1900/1904 两种时间基准及带页眉、页脚、链接与脚注的 Word 做 6 项核验。示例工作表输出包含 `A1=2024-02-29`、`B1=12.50%`、`C1=5`、`F1=RICH_富文_TAIL`。这些是 JVM 结果，未运行手机 OCR 或实际存储授权操作。


## 复查范围

同一份无扩展名、无专用 MIME 的双页 PDF 已在授权仓库及 Linux 提供器替身中复验，分段与预览都保留原路径。非文本调用失败不会再建议普通模型看不到的二进制读取工具。PDF 页识别直接调用现有本地高质量识别器，识别异常与识别完成但没有文本分开报告。发生取消时继续传出取消。纯扫描 PDF 只限定行号仍会处理整个页段，指定页码才能缩小识别范围。

解析超大 Office、未限定页段的 PDF 和部分远程输入仍可能完整驻留内存，未测 Android 内存峰值。调试器读取改由已授权的 shell 传输字节、应用写入私有临时文件。仅在 Linux 校验了含引号路径的传输字节，设备端 Shizuku、OCR 图像质量和 SAF 撤权仍须实测。
