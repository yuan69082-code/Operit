package com.ai.assistance.operit.core.tools.defaultTool.standard

import java.io.File
import javax.xml.parsers.SAXParserFactory
import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.openxml4j.opc.PackageAccess
import org.apache.poi.openxml4j.opc.PackagePart
import org.apache.poi.openxml4j.opc.TargetMode
import org.apache.poi.ss.usermodel.BuiltinFormats
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.util.CellReference
import org.xml.sax.Attributes
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/**
 * Android does not ship the StAX classes loaded by XWPF/XSSF's XMLBeans models.
 * Read the OPC relationships and text events instead. Keep POI's archive checks.
 */
internal object OfficeDocumentText {
    private const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val MAIN = "$REL/officeDocument"
    private const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val DRAWING = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private const val SHEET = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"

    private fun PackagePart.format() = when (contentType) {
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml" -> "docx"
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml" -> "xlsx"
        "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml" -> "pptx"
        else -> null
    }

    fun detect(file: File): String? = OPCPackage.open(file, PackageAccess.READ).use { pkg ->
        pkg.getPartsByRelationshipType(MAIN).singleOrNull()?.format()
    }

    fun read(file: File, format: String): String = OPCPackage.open(file, PackageAccess.READ).use { pkg ->
        val root = pkg.getPartsByRelationshipType(MAIN).single()
        require(root.format() == format)
        when (format) {
            "docx" -> word(root)
            "xlsx" -> workbook(root)
            "pptx" -> slides(root)
            else -> error("Unsupported Office part")
        }
    }

    private fun PackagePart.parse(handler: DefaultHandler) {
        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        reader.contentHandler = handler
        reader.setEntityResolver { _, _ -> throw SAXException("External entities are not document text") }
        inputStream.use { reader.parse(org.xml.sax.InputSource(it)) }
    }

    private fun PackagePart.related(type: String): List<PackagePart> =
        getRelationshipsByType("$REL/$type").filter { it.targetMode == TargetMode.INTERNAL }.map { getRelatedPart(it) }

    private fun PackagePart.byId(id: String): PackagePart {
        val rel = requireNotNull(getRelationship(id))
        require(rel.targetMode == TargetMode.INTERNAL)
        return getRelatedPart(rel)
    }

    // Read actual text runs, never field instructions, link targets or deleted revisions.
    private fun PackagePart.textRuns(): String = buildString {
        parse(object : DefaultHandler() {
            private var reading = false
            private var removed = 0
            override fun startElement(uri: String, name: String, qName: String, attrs: Attributes) {
                if (uri != WORD && uri != DRAWING) return
                if (name == "del" || name == "moveFrom") removed++
                if (removed != 0) return
                when (name) {
                    "t" -> reading = true
                    "br", "cr" -> append('\n')
                    "tab" -> append('\t')
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (reading && removed == 0) append(ch, start, length)
            }
            override fun endElement(uri: String, name: String, qName: String) {
                if (uri != WORD && uri != DRAWING) return
                if (name == "del" || name == "moveFrom") removed--
                if (removed != 0) return
                when (name) {
                    "t" -> reading = false
                    "p" -> append('\n')
                    "tc" -> if (lastOrNull() == '\n') set(lastIndex, '\t')
                    "tr" -> if (lastOrNull() == '\t') set(lastIndex, '\n')
                }
            }
        })
    }.trimEnd('\r', '\n')

    private fun word(root: PackagePart): String {
        val parts = root.related("header") + root + root.related("footnotes") +
            root.related("endnotes") + root.related("footer")
        return parts.map { it.textRuns() }.filter { it.isNotBlank() }.joinToString("\n")
    }

    private fun slides(presentation: PackagePart): String {
        val ids = mutableListOf<String>()
        presentation.parse(object : DefaultHandler() {
            override fun startElement(uri: String, name: String, qName: String, attrs: Attributes) {
                if (name == "sldId") ids += requireNotNull(attrs.getValue(REL, "id"))
            }
        })
        return buildString {
            ids.forEachIndexed { index, id ->
                val body = presentation.byId(id).textRuns()
                if (body.isNotBlank()) appendLine("[PPTX ${index + 1}/${ids.size}]").appendLine(body)
            }
        }.trimEnd()
    }

    // Shared strings are indexed, including empty strings. Rich-text runs form one cell.
    private fun sharedStrings(root: PackagePart): List<String> {
        val values = mutableListOf<String>()
        root.related("sharedStrings").singleOrNull()?.parse(object : DefaultHandler() {
            val value = StringBuilder()
            var reading = false
            var phonetic = false
            override fun startElement(uri: String, name: String, qName: String, attrs: Attributes) {
                if (uri != SHEET) return
                when (name) {
                    "si" -> value.setLength(0)
                    "rPh" -> phonetic = true
                    "t" -> reading = !phonetic
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (reading) value.append(ch, start, length)
            }
            override fun endElement(uri: String, name: String, qName: String) {
                if (uri != SHEET) return
                when (name) {
                    "si" -> values += value.toString()
                    "t" -> reading = false
                    "rPh" -> phonetic = false
                }
            }
        })
        return values
    }

    private class CellFormats(root: PackagePart) : DefaultHandler() {
        private val custom = mutableMapOf<Int, String>()
        private val styleIds = mutableListOf<Int>()
        private val formatter = DataFormatter()
        private var inStyles = false
        init { root.related("styles").singleOrNull()?.parse(this) }
        override fun startElement(uri: String, name: String, qName: String, attrs: Attributes) {
            if (uri != SHEET) return
            when (name) {
                "numFmt" -> custom[attrs.getValue("numFmtId").toInt()] = attrs.getValue("formatCode")
                "cellXfs" -> inStyles = true
                "xf" -> if (inStyles) styleIds += attrs.getValue("numFmtId")?.toInt() ?: 0
            }
        }
        override fun endElement(uri: String, name: String, qName: String) {
            if (uri == SHEET && name == "cellXfs") inStyles = false
        }
        fun display(raw: String, style: Int, date1904: Boolean): String {
            val id = styleIds.getOrNull(style) ?: 0
            if (id == 0) return raw
            val code = custom[id] ?: BuiltinFormats.getBuiltinFormat(id) ?: return raw
            return formatter.formatRawCellContents(raw.toDouble(), id, code, date1904)
        }
    }

    private fun workbook(root: PackagePart): String {
        val sheets = mutableListOf<Pair<String, String>>()
        var date1904 = false
        root.parse(object : DefaultHandler() {
            override fun startElement(uri: String, name: String, qName: String, attrs: Attributes) {
                if (uri != SHEET) return
                when (name) {
                    "workbookPr" -> date1904 = attrs.getValue("date1904") in listOf("1", "true")
                    "sheet" -> sheets += attrs.getValue("name") to requireNotNull(attrs.getValue(REL, "id"))
                }
            }
        })
        val strings = sharedStrings(root)
        val formats = CellFormats(root)
        return buildString {
            for ((title, id) in sheets) {
                root.byId(id).parse(object : DefaultHandler() {
                    private val value = StringBuilder()
                    private var reading = false
                    private var first = true
                    private var row = 0
                    private var column = 0
                    private var address = ""
                    private var style = 0
                    private var type = ""
                    override fun startElement(uri: String, name: String, qName: String, attrs: Attributes) {
                        if (uri != SHEET) return
                        when (name) {
                            "row" -> {
                                row = attrs.getValue("r")?.toInt() ?: row + 1
                                column = 0
                            }
                            "c" -> {
                                value.setLength(0)
                                address = attrs.getValue("r") ?: CellReference.convertNumToColString(column) + row
                                column = CellReference(address).col + 1
                                style = attrs.getValue("s")?.toInt() ?: 0
                                type = attrs.getValue("t") ?: "n"
                            }
                            "v" -> reading = true
                            "t" -> reading = type == "inlineStr"
                        }
                    }
                    override fun characters(ch: CharArray, start: Int, length: Int) {
                        if (reading) value.append(ch, start, length)
                    }
                    override fun endElement(uri: String, name: String, qName: String) {
                        if (uri != SHEET) return
                        when (name) {
                            "v", "t" -> reading = false
                            "row" -> if (isNotEmpty() && last() != '\n') append('\n')
                            "c" -> {
                                if (value.isBlank()) return
                                val raw = value.toString()
                                val cell = when (type) {
                                    "s" -> strings[raw.toInt()]
                                    "b" -> if (raw == "1" || raw == "true") "TRUE" else "FALSE"
                                    "n" -> formats.display(raw, style, date1904)
                                    else -> raw
                                }
                                if (cell.isBlank()) return
                                if (first) appendLine("[$title]")
                                first = false
                                if (last() != '\n') append('\t')
                                append(address).append('=').append(cell)
                            }
                        }
                    }
                })
            }
        }.trimEnd()
    }
}
