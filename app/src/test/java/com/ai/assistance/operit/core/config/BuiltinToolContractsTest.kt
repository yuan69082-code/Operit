package com.ai.assistance.operit.core.config

import com.ai.assistance.operit.core.tools.ToolExecutionLimits
import com.ai.assistance.operit.core.tools.ToolInputs
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import org.junit.Assert.*
import org.junit.Test

class BuiltinToolContractsTest {
    @Test fun documentRangesSurviveBothLanguageAndRecognitionSettings() {
        for (recognition in listOf(false, true)) {
            val catalogs = listOf(SystemToolPrompts.getAllCategoriesEn(hasBackendImageRecognition = recognition),
                SystemToolPrompts.getAllCategoriesCn(hasBackendImageRecognition = recognition))
            for (catalog in catalogs) {
                val tools = catalog.flatMap { it.tools }.associateBy { it.name }
                for (name in listOf("read_file", "read_file_part")) {
                    val tool = tools.getValue(name)
                    val fields = requireNotNull(tool.parametersStructured).associateBy { it.name }
                    for (key in listOf("start_page", "end_page")) {
                        assertEquals("integer", fields.getValue(key).type)
                        assertFalse(fields.getValue(key).required)
                    }
                    assertTrue(tool.description.contains("PDF"))
                    assertTrue(fields.getValue("path").required)
                    if (name == "read_file") {
                        assertEquals(recognition, fields.containsKey("intent"))
                        assertFalse(fields.containsKey("start_column"))
                    } else {
                        assertFalse(fields.getValue("start_column").required)
                        assertEquals("start_line + ${ToolExecutionLimits.DEFAULT_FILE_READ_PART_LINES - 1}",
                            fields.getValue("end_line").default)
                    }
                }
                val full = requireNotNull(tools.getValue("read_file_full").parametersStructured).associateBy { it.name }
                assertFalse(full.containsKey("start_page"))
                assertEquals("false", full.getValue("text_only").default)
            }
        }
    }

    @Test fun optionalDocumentRangesCanBeBlankWithoutChangingRequiredOrNonblankInput() {
        val blank = listOf(ToolParameter("start_page", ""), ToolParameter("end_page", " "),
            ToolParameter("path", ""), ToolParameter("environment", "repo:fixture"))
        val nonblank = listOf(ToolParameter("start_line", "2"), ToolParameter("start_column", "18"),
            ToolParameter("end_page", "invalid"))
        assertEquals(blank.drop(2), ToolInputs.normalize(AITool("read_file", blank)).parameters)
        assertEquals(blank.drop(2) + nonblank, ToolInputs.normalize(AITool("read_file_part",
            blank + ToolParameter("start_column", "") + ToolParameter("end_line", " ") + nonblank)).parameters)
        assertEquals(blank, ToolInputs.normalize(AITool("read_file_full", blank)).parameters)
    }

    @Test fun copyArchiveAndHttpDefaultsAgreeAcrossHandbooks() {
        val catalogs = listOf(SystemToolPrompts.getAllCategoriesEn(), SystemToolPrompts.getAllCategoriesCn())
        for (catalog in catalogs) {
            val tools = catalog.flatMap { it.tools }.associateBy { it.name }
            fun field(tool: String, key: String) = tools.getValue(tool).parametersStructured!!.single { it.name == key }
            for (tool in listOf("copy_file","move_file","file_exists","file_info","open_file","share_file","zip_files","unzip_files"))
                assertFalse(field(tool,"environment").required)
            assertEquals("true", field("copy_file","recursive").default)
            assertEquals("true", field("zip_files","include_root_directory").default)
            for ((tool, method) in mapOf("http_request" to "GET", "multipart_request" to "POST")) {
                assertFalse(field(tool,"method").required)
                assertEquals(method, field(tool,"method").default)
                assertTrue(field(tool,"url").required)
            }
            assertFalse(field("multipart_request","files").required)
            assertTrue(field("multipart_request","files").description.contains("file_path"))
        }
    }
}
