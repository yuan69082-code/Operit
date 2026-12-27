# 原生文档读取

+442 的标准读取先在原件旁写临时文本，仓库和 Linux 使用其他读法。目标是在合法读取权限内直接解析，保留输入路径与环境。按页限定 PDF 提取范围，区分无文字、损坏和需要授权打开，并防止长行截断后无法继续。

## 实现依据

- [PdfBox-Android](https://github.com/TomRoush/PdfBox-Android) 使用 Apache-2.0 许可。沿用应用初始化的资源加载器和 2.0.27.0 解析器。[PDFTextStripper 页码约定](https://pdfbox.apache.org/docs/2.0.13/javadocs/org/apache/pdfbox/text/PDFTextStripper.html) 将 startPage、endPage 均按 1 起算并包含终点。按物理页码归并，避免第一张空白页把后续引用错移。
- [Apache POI 文本提取](https://poi.apache.org/text-extraction.html) 使用 Apache-2.0 许可。沿用 5.2.3 的 WordExtractor、XWPFWordExtractor 和工作簿读取；表格读取已保存的值，不运行外部公式。演示文稿按关系表查找幻灯片顺序。
- [Android PdfRenderer](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer) 接受可定位的描述符，按 0 起算打开单页。图片页使用应用现有本地中文识别能力，用完即释放位图、页和渲染器。
