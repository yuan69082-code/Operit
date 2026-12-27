package com.ai.assistance.operit.core.tools.defaultTool.standard

import com.ai.assistance.operit.core.tools.FileContentData
import com.ai.assistance.operit.core.tools.FilePartContentData
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.core.tools.ToolExecutionLimits
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.StringWriter
import java.util.concurrent.CancellationException
import javax.xml.parsers.SAXParserFactory
import org.apache.poi.EncryptedDocumentException
import org.apache.poi.hwpf.extractor.WordExtractor
import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.openxml4j.opc.PackageAccess
import org.apache.poi.openxml4j.opc.PackagePart
import org.apache.poi.poifs.filesystem.FileMagic
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.apache.poi.xwpf.extractor.XWPFWordExtractor
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.xml.sax.Attributes
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** The physical file can be an app-private copy. Only the caller's path belongs in the result. */
internal object DocumentFileReader {
    private const val ENCRYPTED_PACKAGE = "office-password-required"
    val formats = setOf("pdf", "doc", "docx", "xls", "xlsx", "pptx")

    fun supports(format: String) = format in formats || format == ENCRYPTED_PACKAGE

    fun formatForMime(type: String?): String? = when (type) {
        "application/pdf" -> "pdf"
        "application/msword" -> "doc"
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
        "application/vnd.ms-excel" -> "xls"
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
        else -> null
    }

    // Hash-named sync assets have no extension. A ZIP signature alone does not prove Office content.
    fun detect(file: File): String? {
        if (file.length() < 5) return null
        return when (FileMagic.valueOf(file)) {
            FileMagic.PDF -> "pdf"
            FileMagic.OLE2 -> POIFSFileSystem(file, true).use { fs ->
                when {
                    fs.root.hasEntry("WordDocument") -> "doc"
                    fs.root.hasEntry("Workbook") || fs.root.hasEntry("Book") -> "xls"
                    fs.root.hasEntry("EncryptedPackage") -> ENCRYPTED_PACKAGE
                    else -> null
                }
            }
            FileMagic.OOXML -> try {
                OPCPackage.open(file, PackageAccess.READ).use { pkg ->
                    pkg.getPartsByRelationshipType(OFFICE_DOCUMENT).firstNotNullOfOrNull { part ->
                        when (part.contentType) {
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml" -> "docx"
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml" -> "xlsx"
                            "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml" -> "pptx"
                            else -> null
                        }
                    }
                }
            } catch (_: org.apache.poi.openxml4j.exceptions.NotOfficeXmlFileException) {
                null
            } catch (_: org.apache.poi.openxml4j.exceptions.InvalidFormatException) {
                null
            }
            else -> null
        }
    }

    private class InputError(message: String) : Exception(message)
    private class NoText(message: String) : Exception(message)

    private fun AITool.position(name: String): Int? {
        val raw = parameters.firstOrNull { it.name == name }?.value ?: return null
        return raw.trim().toIntOrNull()?.takeIf { it > 0 } ?: throw InputError("$name 需要从 1 开始的整数。")
    }

    suspend fun read(tool: AITool, file: File, path: String, env: String, format: String,
                     ocr: suspend (File, Int) -> String): ToolResult {
        fun fail(message: String, correctable: Boolean = false) = ToolResult(tool.name, false, StringResultData(""),
            "[$env] $path · $message", correctableInput = correctable)
        return try {
            if (tool.parameters.any { it.name == "text_only" && it.value.toBoolean() })
                return fail("text_only=true 仅接受纯文本。读取文档请用 read_file，保留原路径和环境。", true)
            if (file.length() == 0L) return fail("文件为空，没有可提取的正文。")
            if (format != "pdf" && tool.parameters.any { it.name == "start_page" || it.name == "end_page" })
                throw InputError("仅 PDF 支持 start_page / end_page。其他文档用 read_file_part 按行读取。")
            // Password-protected OOXML is an OLE compound document even when its suffix is .docx.
            if (format == ENCRYPTED_PACKAGE || format in setOf("docx", "xlsx", "pptx") &&
                FileMagic.valueOf(file) == FileMagic.OLE2 && detect(file) == ENCRYPTED_PACKAGE)
                throw EncryptedDocumentException("Encrypted Office package")
            val content = when (format) {
                "pdf" -> pdf(tool, file, ocr)
                "doc" -> file.inputStream().use { input -> WordExtractor(input).use { it.text } }
                "docx" -> file.inputStream().use { input -> XWPFWordExtractor(XWPFDocument(input)).use { it.text } }
                "xls", "xlsx" -> workbook(file)
                "pptx" -> slides(file)
                else -> return fail("无法识别文档类型。")
            }
            if (content.isBlank()) return fail("没有可提取的文字。请核对原件是否只有图片或空白页。")
            val result = if (tool.name == "read_file_full") FileContentData(path, content, content.length.toLong(), env)
                else excerpt(tool, path, env, content)
            ToolResult(tool.name, true, result, error = "")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: InputError) {
            fail(error.message.orEmpty(), true)
        } catch (error: NoText) {
            fail(error.message.orEmpty())
        } catch (_: InvalidPasswordException) {
            fail("PDF 需要打开密码。请提供可读取的授权副本。")
        } catch (_: EncryptedDocumentException) {
            fail("Office 文档受密码保护。请提供可读取的授权副本。")
        } catch (_: FileNotFoundException) {
            fail("文件不存在或不可读，请核对路径和读取权限。")
        } catch (_: SecurityException) {
            fail("当前环境没有读取此文件的权限。")
        } catch (error: Exception) {
            fail("无法解析 ${format.uppercase()}（${error.javaClass.simpleName}）。请核对格式，确认原件完整且可正常打开。")
        }
    }

    private suspend fun pdf(tool: AITool, file: File, ocr: suspend (File, Int) -> String): String =
        PDDocument.load(file).use { document ->
            if (!document.currentAccessPermission.canExtractContent())
                throw NoText("PDF 未授权提取文字，请提供允许提取的副本。")
            val pages = document.numberOfPages
            if (pages == 0) throw NoText("PDF 没有页面。")
            val first = tool.position("start_page") ?: 1
            val last = tool.position("end_page") ?: pages
            if (first > last || last > pages)
                throw InputError("PDF 共 $pages 页。需要 1 ≤ start_page ≤ end_page ≤ $pages。")

            // One PDFBox pass keeps physical page numbers even when a page has no content stream.
            val text = mutableMapOf<Int, String>()
            val writer = StringWriter()
            val stripper = object : PDFTextStripper() {
                override fun endPage(page: PDPage) {
                    super.endPage(page)
                    text[currentPageNo] = writer.toString().trimEnd('\r', '\n')
                    writer.buffer.setLength(0)
                }
            }
            stripper.startPage = first
            stripper.endPage = last
            stripper.writeText(document, writer)
            val output = StringBuilder()
            var found = false
            var ocrUnavailable = false
            for (number in first..last) {
                val native = text[number].orEmpty()
                var skipped = false
                val value = if (native.isNotBlank()) native else try {
                    ocr(file, number)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IOException) {
                    ocrUnavailable = true
                    skipped = true
                    ""
                }
                if (value.isNotBlank()) found = true
                if (output.isNotEmpty()) output.append('\n')
                if (tool.name != "read_file_full") {
                    output.append("[PDF $number/$pages")
                    if (native.isBlank() && value.isNotBlank()) output.append(" · OCR")
                    output.append("]\n")
                }
                output.append(value.ifBlank { if (skipped) "[此页无法打开识别]" else "[此页未识别到文字]" })
            }
            if (!found && ocrUnavailable) throw NoText("PDF 第 $first–$last 页（共 $pages 页）无可提取文本，图片识别未完成。")
            if (!found) throw NoText("PDF 第 $first–$last 页（共 $pages 页）没有可提取或识别的文字。请核对扫描质量或查看原件。")
            output.toString()
        }

    private fun workbook(file: File): String = WorkbookFactory.create(file, null, true).use { workbook ->
        val formatter = DataFormatter().apply { setUseCachedValuesForFormulaCells(true) }
        buildString {
            for (sheet in workbook) {
                var first = true
                for (row in sheet) {
                    val cells = row.mapNotNull { cell ->
                        val value = formatter.formatCellValue(cell)
                        if (value.isBlank()) null else "${cell.address}=$value"
                    }
                    if (cells.isEmpty()) continue
                    if (first) appendLine("[${sheet.sheetName}]")
                    first = false
                    appendLine(cells.joinToString("\t"))
                }
            }
        }.trimEnd()
    }

    private const val OFFICE_DOCUMENT = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"

    // Follow presentation relationships, not ZIP entry order. Use SAX so no desktop rendering classes are needed.
    private fun slides(file: File): String = OPCPackage.open(file, PackageAccess.READ).use { pkg ->
        val presentation = pkg.getPartsByRelationshipType(OFFICE_DOCUMENT).single()
        val ids = mutableListOf<String>()
        presentation.parse(object : DefaultHandler() {
            override fun startElement(uri: String, name: String, qName: String, attrs: Attributes) {
                if (name == "sldId") ids += requireNotNull(attrs.getValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id"))
            }
        })
        buildString {
            ids.forEachIndexed { index, id ->
                val slide = presentation.getRelatedPart(presentation.getRelationship(id))
                val body = StringBuilder()
                slide.parse(object : DefaultHandler() {
                    private var inText = false
                    override fun startElement(uri: String, name: String, qName: String, attrs: Attributes) {
                        if (name == "t") inText = true
                        if (name == "br") body.append('\n')
                    }
                    override fun characters(ch: CharArray, start: Int, length: Int) {
                        if (inText) body.append(ch, start, length)
                    }
                    override fun endElement(uri: String, name: String, qName: String) {
                        if (name == "t") inText = false
                        if (name == "p") body.append('\n')
                    }
                })
                if (body.isNotBlank()) appendLine("[PPTX ${index + 1}/${ids.size}]").appendLine(body.trimEnd())
            }
        }.trimEnd()
    }

    private fun PackagePart.parse(handler: DefaultHandler) {
        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.setEntityResolver { _, _ -> throw SAXException("External entities are not document text") }
        inputStream.use { reader.parse(org.xml.sax.InputSource(it)) }
    }

    private fun excerpt(tool: AITool, path: String, env: String, content: String): com.ai.assistance.operit.core.tools.ToolResultData {
        val lines = content.lines()
        val part = tool.name == "read_file_part"
        val first = if (part) tool.position("start_line") ?: 1 else 1
        val requestedLast = if (part) tool.position("end_line") else null
        if (first > lines.size || requestedLast != null && requestedLast < first)
            throw InputError("所选正文共 ${lines.size} 行。请核对 start_line 和 end_line。")
        val last = requestedLast?.coerceAtMost(lines.size) ?: if (part)
            first + minOf(lines.size - first, ToolExecutionLimits.DEFAULT_FILE_READ_PART_LINES - 1) else lines.size
        val column = if (part) tool.position("start_column") ?: 1 else 1
        val line = lines[first - 1]
        if (column - 1 > line.length || column > 1 && line.getOrNull(column - 1)?.isLowSurrogate() == true)
            throw InputError("start_column 超出第 $first 行或断开了字符，请按上一段提示的位置续读。")
        val out = StringBuilder()
        val width = lines.size.toString().length
        var end = first - 1
        var nextColumn = 1
        for (number in first..last) {
            val start = if (number == first) column - 1 else 0
            val row = lines[number - 1]
            val prefix = number.toString().padStart(width) + "| "
            val remaining = ToolExecutionLimits.MAX_FILE_READ_BYTES - out.length - prefix.length - 1
            if (remaining <= 1) break
            var count = minOf(remaining, row.length - start)
            if (start + count < row.length && row[start + count].isLowSurrogate()) count--
            if (out.isNotEmpty()) out.append('\n')
            out.append(prefix).append(row, start, start + count)
            end = number
            if (start + count < row.length) {
                nextColumn = start + count + 1
                break
            }
        }
        if (end < lines.size || nextColumn > 1) {
            val next = if (nextColumn > 1) end else end + 1
            out.append("\n[续读 read_file_part，沿用原路径和环境，start_line=$next")
            if (nextColumn > 1) out.append(" start_column=$nextColumn")
            for (name in listOf("start_page", "end_page")) tool.position(name)?.let { out.append(" $name=$it") }
            out.append(']')
        }
        return if (part) FilePartContentData(path, "[$path]\n$out", 0, 1, first - 1, end, lines.size, env)
            else FileContentData(path, out.toString(), out.length.toLong(), env)
    }
}
