package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.FileContentData
import com.ai.assistance.operit.core.tools.FileOperationData
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.core.tools.FilePartContentData
import com.ai.assistance.operit.core.tools.registerAllTools
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.preferences.initAndroidPermissionPreferences
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DocumentReadEntryPointsTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var handler: AIToolHandler

    @Before fun register() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Application
        PDFBoxResourceLoader.init(context)
        initAndroidPermissionPreferences(context)
        handler = AIToolHandler.getInstance(context)
        handler.registerDefaultTools()
        registerAllTools(handler, context)
    }

    private fun read(file: File, name: String = "read_file", vararg options: Pair<String, String>) =
        handler.executeTool(AITool(name, listOf(ToolParameter("path", file.absolutePath)) +
            options.map { ToolParameter(it.first, it.second) }))

    private fun pdf(file: File) {
        PDDocument().use { document ->
            for (text in listOf("Short", "Only page two", "Last")) {
                val page = PDPage()
                document.addPage(page)
                PDPageContentStream(document, page).use { stream ->
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA, 11f)
                    stream.newLineAtOffset(20f, 700f)
                    stream.showText(text)
                    stream.endText()
                }
            }
            document.save(file)
        }
    }

    @Test fun shortPdfWithDigestNameReadsTheRequestedPhysicalPage() {
        val source = temp.newFile("a".repeat(64))
        pdf(source)
        val result = read(source, "read_file", "start_page" to "2", "end_page" to "2")
        assertTrue(result.error, result.success)
        val data = result.result as FileContentData
        assertEquals(source.absolutePath, data.path)
        assertTrue("[PDF 2/3]" in data.content && "Only page two" in data.content)
        assertFalse("Short" in data.content || "Last" in data.content)
        assertTrue(read(source, "read_file_part", "start_page" to "4").mayCorrectInput)
        assertEquals(listOf(source), temp.root.listFiles()!!.toList())
    }

    @Test fun unknownProviderTypeAndIncorrectTextSuffixNeverProduceRawPdf() = runBlocking {
        val source = temp.newFile("download.txt")
        pdf(source)
        val original = source.readBytes()
        val context = RuntimeEnvironment.getApplication() as Application
        for (name in listOf("read_file", "read_file_part")) {
            val tool = AITool(name, listOf(ToolParameter("start_page", "2"), ToolParameter("end_page", "2")))
            val local = read(source, name, "start_page" to "2", "end_page" to "2")
            val remote = DocumentAccess.staged(context, tool, "/sample", "repo:fixture", null) { it.writeBytes(original) }
            for (result in listOf(local, remote)) {
                assertTrue(result.error, result.success)
                val text = result.result.toString()
                assertTrue("[PDF 2/3]" in text && "Only page two" in text)
                assertFalse("%PDF-" in text || "document-" in text)
            }
            assertTrue("/sample" in remote.result.toString() && "repo:fixture" in remote.result.toString())
        }
        assertFalse(read(source, "read_file_full", "text_only" to "true").success)
        assertArrayEquals(original, source.readBytes())
    }

    @Test fun plainTextRangesAndUtf8ContinuationDoNotLoseCharacters() {
        val file = temp.newFile("long.txt")
        val input = "中".repeat(10667) + "👋中文".repeat(19500)
        file.writeText(input)
        val prefix = DocumentFileReader.utf8Prefix(file.readBytes().copyOf(32000), true)
        assertEquals("中".repeat(10666), prefix)
        val joined = StringBuilder()
        var body = (read(file).result as FileContentData).content
        while (true) {
            val row = body.lineSequence().first().substringAfter("| ")
            assertTrue(row.isNotEmpty())
            joined.append(row)
            assertFalse(joined.last().isHighSurrogate())
            val column = Regex("start_column=([0-9]+)").find(body)?.groupValues?.get(1) ?: break
            assertEquals(joined.length + 1, column.toInt())
            body = (read(file, "read_file_part", "start_line" to "1",
                "start_column" to column).result as FilePartContentData).content
        }
        assertEquals(input, joined.toString())
        assertTrue(read(file, "read_file_part", "start_column" to "10669").mayCorrectInput)
        file.writeText("a\nb\nc")
        for ((first, last) in listOf("10" to "12", "0" to "2", "3" to "1")) {
            assertTrue(read(file, "read_file_part", "start_line" to first, "end_line" to last).mayCorrectInput)
        }
        val throughEnd = read(file, "read_file_part", "start_line" to "2", "end_line" to "10")
        assertEquals("2| b\n3| c", (throughEnd.result as FilePartContentData).content)
    }

    @Test fun imageAndFooterOfferTargetedOcrWithoutTreatingTheFooterAsTheWholePage() = runBlocking {
        val file = temp.newFile("mixed.pdf")
        PDDocument().use { doc ->
            // Both pages can reference the bitmap, but only the second page actually draws it.
            val shared = PDResources()
            val bitmap = PDImageXObject(doc).apply {
                width = 1
                height = 1
                bitsPerComponent = 8
                colorSpace = PDDeviceRGB.INSTANCE
                cosObject.createOutputStream().use { it.write(byteArrayOf(0, 0, 0)) }
            }
            for (n in 1..2) {
                val page = PDPage().apply { resources = shared }
                doc.addPage(page)
                PDPageContentStream(doc, page).use { canvas ->
                    if (n == 2) canvas.drawImage(bitmap, 20f, 400f, 100f, 100f)
                    canvas.beginText()
                    canvas.setFont(PDType1Font.HELVETICA, 11f)
                    canvas.newLineAtOffset(20f, 20f)
                    canvas.showText("Footer $n")
                    canvas.endText()
                }
            }
            doc.save(file)
        }
        val preview = (read(file).result as FileContentData).content
        assertTrue("Footer 1" in preview && "Footer 2" in preview)
        assertTrue("仅文本层" in preview && "start_page=2 end_page=2" in preview)
        assertFalse("start_page=1" in preview)

        val page = AITool("read_file", listOf(ToolParameter("start_page", "2"), ToolParameter("end_page", "2")))
        val calls = mutableListOf<Int>()
        suspend fun readSecond(ocr: () -> String): String {
            val result = DocumentFileReader.read(page, file, file.path, "android", "pdf") { _, number ->
                calls += number
                ocr()
            }
            assertTrue(result.error, result.success)
            return (result.result as FileContentData).content
        }
        val unavailable = readSecond { error("offline") }
        assertTrue("Footer 2" in unavailable && "识别未完成" in unavailable && "图片" in unavailable)
        for (text in listOf("", "Footer 2")) {
            val result = readSecond { text }
            assertTrue("仅文本层" in result && "Footer 2" in result && "未检出额外文字" in result)
        }
        val recognized = readSecond { "Body from image" }
        assertTrue("Footer 2" in recognized && "[整页 OCR]" in recognized && "Body from image" in recognized)
        assertFalse("Footer 1" in recognized)
        val cancelled = runCatching { readSecond { throw kotlinx.coroutines.CancellationException() } }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(List(5) { 2 }, calls)
    }

    @Test fun recognizerFailureAndBlankPageHaveDifferentReceipts() = runBlocking {
        val file = temp.newFile("scan.pdf")
        PDDocument().use { doc -> doc.addPage(PDPage()); doc.save(file) }
        suspend fun call(ocr: suspend (File, Int) -> String) = DocumentFileReader.read(
            AITool("read_file"), file, file.path, "android", "pdf", ocr)
        val blank = call { _, _ -> "" }
        val failed = call { _, _ -> error("recognizer unavailable") }
        assertFalse(blank.success)
        assertFalse(failed.success)
        assertFalse("识别未完成" in blank.error.orEmpty())
        assertTrue("识别未完成" in failed.error.orEmpty())
        val cancelled = runCatching { call { _, _ -> throw kotlinx.coroutines.CancellationException() } }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test fun longWordLineCanBeReassembledWithoutDroppingEmoji() {
        val source = temp.newFile("report.DOCX")
        val value = (1..8500).joinToString("") { "片段$it😀" }
        XWPFDocument().use { word ->
            word.createParagraph().createRun().setText(value)
            source.outputStream().use { word.write(it) }
        }
        val original = source.readBytes()
        val first = read(source, "read_file_part", "start_line" to "1", "end_line" to "1")
        assertTrue(first.error, first.success)
        var part = first.result as FilePartContentData
        val rebuilt = StringBuilder()
        while (true) {
            val row = part.content.lineSequence().first { it.trimStart().startsWith("1| ") }
            rebuilt.append(row.substringAfter("| "))
            val next = Regex("start_column=(\\d+)").find(part.content)?.groupValues?.get(1) ?: break
            assertEquals(rebuilt.length + 1, next.toInt())
            assertFalse(rebuilt.last().isHighSurrogate())
            part = read(source, "read_file_part", "start_line" to "1", "end_line" to "1",
                "start_column" to next).result as FilePartContentData
        }
        assertEquals(value, rebuilt.toString())
        assertArrayEquals(original, source.readBytes())
    }

    @Test fun brokenPdfAndTextOnlyStayDistinctFromOrdinaryText() {
        val broken = temp.newFile("bad.pdf").apply { writeText("broken") }
        val failed = read(broken)
        assertFalse(failed.success)
        assertTrue(failed.error.orEmpty().contains(broken.path))
        assertFalse(failed.error.orEmpty().contains("readFileFull"))
        val plain = temp.newFile("notes.txt").apply { writeText("a\nb\nc") }
        val part = read(plain, "read_file_part", "start_line" to "2", "end_line" to "2")
        assertEquals("2| b", (part.result as FilePartContentData).content)
        assertEquals(plain.readText(), (read(plain, "read_file_full").result as FileContentData).content)
    }

    @Test fun textEditsCannotWriteBackExtractedDocumentsOrGuessExistence(): Unit = runBlocking {
        val file = temp.newFile("report.pdf")
        pdf(file)
        val bytes = file.readBytes()
        val tools = object : StandardFileSystemTools(RuntimeEnvironment.getApplication() as Application) {
            var unknown = false
            var reads = 0
            var writes = 0
            override suspend fun fileExists(tool: AITool): ToolResult =
                if (unknown) ToolResult(tool.name, false, StringResultData(""), "offline") else super.fileExists(tool)
            override suspend fun readFileFull(tool: AITool): ToolResult {
                reads++
                assertTrue(tool.parameters.contains(ToolParameter("text_only", "true")))
                val result = super.readFileFull(tool)
                assertFalse(result.success)
                return result
            }
            override suspend fun writeFile(tool: AITool): ToolResult {
                writes++
                throw AssertionError("Unexpected write")
            }
        }
        fun input(type: String) = AITool("apply_file", listOf(ToolParameter("type", type),
            ToolParameter("path", file.absolutePath), ToolParameter("old", "Short"), ToolParameter("new", "New")))
        assertFalse(tools.applyFile(input("replace")).single().success)
        tools.unknown = true
        val receipt = tools.applyFile(input("create")).single()
        assertFalse(receipt.success)
        assertTrue(receipt.error.orEmpty().contains("offline"))
        assertEquals(1, tools.reads)
        assertEquals(0, tools.writes)
        assertEquals(false, (receipt.result as FileOperationData).changed)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun repositoryDestinationNeverFallsBackToTheLocalSource() {
        val source = temp.newFile("original").apply { writeText("KEEP-0123456789") }
        for (target in listOf("repo:missing-for-test", "unknown")) {
            val result = handler.executeTool(AITool("copy_file", listOf(
                ToolParameter("source", source.absolutePath),
                ToolParameter("destination", source.absolutePath),
                ToolParameter("source_environment", "android"),
                ToolParameter("dest_environment", target)
            )))
            assertFalse(result.success)
            assertEquals("KEEP-0123456789", source.readText())
        }
    }

    @Test fun archiveCannotOverwriteItsSourceOrEnterItsOwnTree() {
        val dir = temp.newFolder("files")
        val file = File(dir, "original").apply { writeText("KEEP-0123456789") }
        fun zip(source: File, destination: File) = handler.executeTool(AITool("zip_files", listOf(
            ToolParameter("source", source.absolutePath), ToolParameter("destination", destination.absolutePath)
        )))
        assertFalse(zip(file, file).success)
        assertEquals("KEEP-0123456789", file.readText())
        assertFalse(zip(dir, File(dir, "archive.zip")).success)
        assertEquals(1, dir.listFiles()!!.size)
        val other = File(temp.root, "valid.zip")
        assertTrue(zip(dir, other).success)
        java.util.zip.ZipFile(other).use {
            assertEquals("KEEP-0123456789", it.getInputStream(it.getEntry("files/original")).bufferedReader().readText())
        }
    }

    @Test fun exclusiveCreateKeepsExistingBytesAndAllowsANewEmptyFile() {
        val target = File(temp.root, "new.txt")
        fun create() = read(target, "write_file", "content" to "", "create_only" to "true")
        assertTrue(create().success)
        assertEquals(0L, target.length())
        target.writeText("KEEP-0123456789")
        assertFalse(create().success)
        assertEquals("KEEP-0123456789", target.readText())
        assertFalse(read(target, "write_file", "content" to "", "create_only" to "invalid").success)
        assertEquals("KEEP-0123456789", target.readText())
        assertTrue(read(target, "write_file", "content" to "").success)
        assertEquals(0L, target.length())
    }

    @Test fun editorValidatesTheWholeFileAndPreservesLiteralReplacementCharacters() {
        val file = temp.newFile("legacy.txt")
        val legacy = ByteArray(1200) { 65 } + byteArrayOf(-42, -48, -50, -60)
        file.writeBytes(legacy)
        val skipped = read(file, "read_file_full", "text_only" to "true")
        assertFalse(skipped.success)
        assertTrue(skipped.error.orEmpty().contains("UTF-8"))
        assertArrayEquals(legacy, file.readBytes())
        for (text in listOf("", "\ufeff中\ufffd\r\n📐  ", "a".repeat(511) + "中文")) {
            file.writeText(text)
            val result = read(file, "read_file_full", "text_only" to "true")
            assertTrue(result.error, result.success)
            assertEquals(text, (result.result as FileContentData).content)
        }
    }

    @Test fun textPreviewsRejectPdfPageArgumentsForBothSmallAndTruncatedFiles() {
        val file = temp.newFile("text.txt")
        for (length in listOf(8, 50000)) {
            file.writeText("x".repeat(length))
            for (option in listOf("start_page" to "0", "start_page" to "2", "end_page" to "3")) {
                val result = read(file, "read_file", option)
                assertTrue(result.mayCorrectInput)
                assertTrue(result.error.orEmpty().contains("PDF"))
            }
            assertTrue(read(file).success)
        }
    }

    @Test fun creationDoesNotClobberAWriterThatWinsAfterTheProbe(): Unit = runBlocking {
        val file = File(temp.root, "race")
        val tools = object : StandardFileSystemTools(RuntimeEnvironment.getApplication()) {
            override suspend fun fileExists(tool: AITool): ToolResult {
                val result = super.fileExists(tool)
                file.writeText("KEEP-0123456789")
                return result
            }
        }
        val result = tools.createFile(AITool("create_file", listOf(
            ToolParameter("path", file.absolutePath), ToolParameter("new", "new")
        )))
        assertFalse(result.success)
        assertEquals("KEEP-0123456789", file.readText())
    }

    @Test fun aliasesDoNotLoseUncertainOrPartialDispatchReceipts(): Unit = runBlocking {
        val path = File(temp.root, "out").absolutePath
        for (state in listOf("partial", "unknown")) {
            var writes = 0
            val tools = object : StandardFileSystemTools(RuntimeEnvironment.getApplication()) {
                override suspend fun writeFile(tool: AITool): ToolResult {
                    writes++
                    assertTrue(tool.parameters.contains(ToolParameter("create_only", "true")))
                    return ToolResult(tool.name, false, FileOperationData(operation = "write", path = path,
                        successful = false, details = "fixture", changed = if (state == "partial") true else null),
                        error = "fixture", executionStatus = state)
                }
            }
            val result = tools.createFile(AITool("create_file", listOf(
                ToolParameter("path", path), ToolParameter("new", "")
            )))
            assertEquals(1, writes)
            assertEquals(state, result.executionStatus)
            assertFalse(result.mayCorrectInput)
            if (state == "partial") assertEquals(true, (result.result as FileOperationData).changed)
        }
    }

    @Test fun malformedWriteInputsCannotBecomeTruncation() {
        val target = temp.newFile("existing.txt").apply { writeText("KEEP-0123456789") }
        for (bad in listOf("!", "!!!!", " ", "A", "Y?WJj", "YWJj==")) {
            assertTrue(read(target, "write_file_binary", "base64Content" to bad).mayCorrectInput)
            assertEquals("KEEP-0123456789", target.readText())
        }
        for (bad in listOf("1", "yes", "")) {
            assertTrue(read(target, "write_file", "content" to "new", "append" to bad).mayCorrectInput)
            assertEquals("KEEP-0123456789", target.readText())
        }
        assertTrue(read(target, "write_file", "content" to "new", "append" to "true ").success)
        assertEquals("KEEP-0123456789new", target.readText())
        assertTrue(read(target, "write_file_binary", "base64Content" to "WF\r\nla").success)
        assertEquals("XYZ", target.readText())
    }

    @Test fun omittedPayloadDoesNotEmptyAnExistingFileButExplicitEmptyIsValid() {
        val file = temp.newFile("existing")
        val original = "KEEP-0123456789".toByteArray()
        for ((tool, key) in listOf("write_file" to "content", "write_file_binary" to "base64Content")) {
            file.writeBytes(original)
            val rejected = read(file, tool)
            assertTrue(rejected.mayCorrectInput)
            assertTrue(rejected.error.orEmpty().contains(key))
            assertArrayEquals(original, file.readBytes())
            val empty = read(file, tool, key to "")
            assertTrue(empty.error, empty.success)
            assertEquals(0L, file.length())
        }
        val text = read(file, "write_file", "content" to "  ")
        assertTrue(text.error, text.success)
        assertEquals("  ", file.readText())
    }
}
