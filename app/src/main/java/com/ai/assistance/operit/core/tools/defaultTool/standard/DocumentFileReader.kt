package com.ai.assistance.operit.core.tools.defaultTool.standard

import com.ai.assistance.operit.core.tools.FileContentData
import com.ai.assistance.operit.core.tools.FilePartContentData
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.core.tools.ToolExecutionLimits
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.contentstream.operator.OperatorName
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.StringWriter
import java.util.concurrent.CancellationException
import org.apache.poi.EncryptedDocumentException
import org.apache.poi.hwpf.extractor.WordExtractor
import org.apache.poi.poifs.filesystem.FileMagic
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.WorkbookFactory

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

    fun hasDocumentHeader(sample: ByteArray): Boolean = sample.size >= 5 && when (FileMagic.valueOf(sample)) {
        FileMagic.PDF, FileMagic.OLE2, FileMagic.OOXML -> true
        else -> false
    }

    fun unsupported(tool: AITool, env: String, path: String): ToolResult = ToolResult(
        tool.name, false, StringResultData(""),
        "[$env] $path · 未识别为文本或支持的文档，请核对原件格式。支持 PDF、DOC、DOCX、XLS、XLSX 和 PPTX。"
    )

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
                OfficeDocumentText.detect(file)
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
                "docx", "xlsx", "pptx" -> OfficeDocumentText.read(file, format)
                "xls" -> workbook(file)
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
            val imagePages = mutableSetOf<Int>()
            val writer = StringWriter()
            val stripper = object : PDFTextStripper() {
                // A selectable footer can coexist with a scanned body. Observe actual image draws
                // (including forms) instead of a shared resource list, without decoding bitmaps.
                override fun processOperator(operator: Operator, operands: MutableList<COSBase>) {
                    when (operator.name) {
                        OperatorName.BEGIN_INLINE_IMAGE -> imagePages.add(currentPageNo)
                        OperatorName.DRAW_OBJECT -> {
                            val name = operands.firstOrNull() as? COSName
                            if (name != null && resources.isImageXObject(name)) imagePages.add(currentPageNo)
                        }
                    }
                    super.processOperator(operator, operands)
                }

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
                val mixed = native.isNotBlank() && number in imagePages
                // Preserve the scan-only behavior. For mixed pages, render just a single selected
                // page, never every page with an illustration in a multipage preview.
                val recognize = native.isBlank() || (mixed && first == last)
                var failed = false
                val recognized = if (!recognize) "" else try {
                    ocr(file, number)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ocrUnavailable = true
                    failed = true
                    ""
                }
                if (native.isNotBlank() || recognized.isNotBlank()) found = true
                if (output.isNotEmpty()) output.append('\n')
                if (tool.name != "read_file_full" || mixed) {
                    output.append("[PDF $number/$pages")
                    if (native.isBlank() && recognized.isNotBlank()) output.append(" · OCR")
                    output.append("]\n")
                }
                if (mixed) {
                    val inspect = "请查看原件第 ${number} 页，或将该页导出为图片再上传。"
                    val hasAdditionalText = recognized.isNotBlank() && recognized.trim() != native.trim()
                    val note = when {
                        !recognize -> "仅文本层，页内图片可能含正文。用 read_file 沿用原路径和环境，start_page=$number end_page=$number 识别此页。"
                        failed -> "仅文本层，页面渲染或图片识别未完成。$inspect"
                        !hasAdditionalText -> "仅文本层，OCR 未检出额外文字。$inspect"
                        else -> "文本层与整页 OCR 分列，识别文字可能重复或有误。"
                    }
                    output.append('[').append(note).append("]\n").append(native)
                    if (hasAdditionalText) output.append("\n[整页 OCR]\n").append(recognized)
                } else {
                    output.append(native.ifBlank { recognized }.ifBlank {
                        if (failed) "[此页无法打开识别]" else "[此页未识别到文字]"
                    })
                }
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

    /** Ignore only an incomplete final UTF-8 sequence at a known byte limit. */
    fun utf8Prefix(bytes: ByteArray, truncated: Boolean): String {
        if (!truncated) return bytes.toString(Charsets.UTF_8)
        val chars = java.nio.CharBuffer.allocate(bytes.size)
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .decode(java.nio.ByteBuffer.wrap(bytes), chars, false)
        chars.flip()
        return chars.toString()
    }

    /** Samples classify a file, but cannot establish that writing the whole string back
     * as UTF-8 is lossless. A literal U+FFFD in valid UTF-8 is valid user data. */
    fun editableText(tool: AITool, path: String, env: String, bytes: ByteArray, size: Long?): ToolResult {
        if (size != null && size > 0 && size != bytes.size.toLong()) {
            return ToolResult(tool.name, false, StringResultData(""),
                "[$env] $path · 文件读取不完整或大小已改变。请重新打开，原件未修改。")
        }
        val text = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            return ToolResult(tool.name, false, StringResultData(""),
                "[$env] $path · 无法按 UTF-8 无损打开。请保留原件，用原编码打开并另存为 UTF-8 副本。")
        }
        return ToolResult(tool.name, true, FileContentData(path, text, bytes.size.toLong(), env), "")
    }

    fun nonPdfPageError(tool: AITool, path: String, env: String): ToolResult? {
        if (tool.parameters.none { it.name == "start_page" || it.name == "end_page" }) return null
        return ToolResult(tool.name, false, StringResultData(""),
            "[$env] $path · 只有 PDF 支持 start_page 和 end_page。纯文本请用 read_file_part 按行读取。",
            correctableInput = true)
    }

    fun textPreview(tool: AITool, path: String, env: String, text: String, truncated: Boolean): ToolResult =
        nonPdfPageError(tool, path, env) ?: ToolResult(tool.name, true, excerpt(tool, path, env, text, moreText = truncated), "")

    /** Validate before asking any backend for a slice. In particular a past-EOF request must
     * not silently turn into a successful read of the last line. */
    suspend fun textPart(
        tool: AITool, path: String, env: String, total: Int,
        read: suspend (first: Int, last: Int) -> String
    ): ToolResult {
        return try {
            val first = tool.position("start_line") ?: 1
            val requested = tool.position("end_line")
            nonPdfPageError(tool, path, env)?.let { return it }
            if (total == 0 && first == 1 && (tool.position("start_column") ?: 1) == 1)
                return ToolResult(tool.name, true, FilePartContentData(path, "", 0, 1, 0, 0, 0, env), "")
            if (first > total || requested != null && requested < first)
                throw InputError("文件共 $total 行。请核对 start_line 和 end_line。")
            val last = requested?.coerceAtMost(total) ?: (first +
                minOf(total - first, ToolExecutionLimits.DEFAULT_FILE_READ_PART_LINES - 1))
            val data = excerpt(tool, path, env, read(first, last), textTotal = total)
            ToolResult(tool.name, true, data, "")
        } catch (error: InputError) {
            ToolResult(tool.name, false, StringResultData(""), "[$env] $path · ${error.message}", correctableInput = true)
        }
    }

    private fun excerpt(
        tool: AITool, path: String, env: String, content: String,
        textTotal: Int? = null, moreText: Boolean = false
    ): com.ai.assistance.operit.core.tools.ToolResultData {
        val lines = content.lines()
        val part = tool.name == "read_file_part"
        val first = if (part) tool.position("start_line") ?: 1 else 1
        val requestedLast = if (part) tool.position("end_line") else null
        val total = textTotal ?: lines.size
        val offset = if (textTotal == null) 0 else first - 1
        if (first > total || requestedLast != null && requestedLast < first)
            throw InputError("所选正文共 $total 行。请核对 start_line 和 end_line。")
        val last = requestedLast?.coerceAtMost(total) ?: if (part)
            first + minOf(total - first, ToolExecutionLimits.DEFAULT_FILE_READ_PART_LINES - 1) else total
        if (last - offset > lines.size) throw IOException("文件行数已变化，请重新读取。")
        val column = if (part) tool.position("start_column") ?: 1 else 1
        val line = lines[first - 1 - offset]
        if (column - 1 > line.length || column > 1 && line.getOrNull(column - 1)?.isLowSurrogate() == true)
            throw InputError("start_column 超出第 $first 行或断开了字符，请按上一段提示的位置续读。")
        val out = StringBuilder()
        val width = total.toString().length
        var end = first - 1
        var nextColumn = 1
        for (number in first..last) {
            val start = if (number == first) column - 1 else 0
            val row = lines[number - 1 - offset]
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
        if (moreText && end == last && nextColumn == 1) nextColumn = lines.last().length + 1
        if (end < (if (textTotal == null) total else last) || nextColumn > 1 || moreText) {
            val next = if (nextColumn > 1 || moreText && end == last) end else end + 1
            out.append("\n[续读 read_file_part，沿用原路径和环境，start_line=$next")
            if (nextColumn > 1) out.append(" start_column=$nextColumn")
            for (name in listOf("start_page", "end_page")) tool.position(name)?.let { out.append(" $name=$it") }
            out.append(']')
        }
        return if (part) FilePartContentData(path, if (textTotal == null) "[$path]\n$out" else out.toString(), 0, 1, first - 1, end, total, env)
            else FileContentData(path, out.toString(), out.length.toLong(), env)
    }
}
