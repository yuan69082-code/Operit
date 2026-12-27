package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ToolDefinitionOrderTest {
    private val use = ToolPrompt("use_package", "激活")
    private val proxy = ToolPrompt("package_proxy", "代理", parametersStructured = listOf(
        ToolParameterSchema("tool_name", description = "目标"),
        ToolParameterSchema("params", type = "object", description = "参数")
    ))
    private val read = ToolPrompt("read_file", "读文件")
    private val source = listOf(use, proxy, read)

    @Test fun ordinaryDeclarationsAreIndependentOfDiscoveryOrder() {
        val expected = listOf(proxy, read, use)
        for (first in source) {
            val rest = source - first
            for (tail in listOf(rest, rest.reversed())) {
                val tools = listOf(first) + tail
                val result = ToolDefinitionOrder.declarations(tools)
                assertEquals(expected, result)
                assertSame(proxy, result.first())
                assertSame(first, tools.first())
            }
        }
    }

    @Test fun aPreferenceOnlyRanksPresentToolsAndSortsTheRestByName() {
        val request = ToolDefinitionOrder.preserve(source, listOf("absent", "read_file"))
        assertEquals(source, request)
        assertEquals(listOf(read, proxy, use), ToolDefinitionOrder.declarations(request))
        val priority = listOf("use_package")
        for (first in source) {
            val rest = source - first
            for (tail in listOf(rest, rest.reversed())) {
                val ranked = ToolDefinitionOrder.preserve(listOf(first) + tail, priority)
                assertEquals(listOf(use, proxy, read), ToolDefinitionOrder.declarations(ranked))
            }
        }
        assertEquals(listOf(use, read, proxy), ToolDefinitionOrder.declarations(
            ToolDefinitionOrder.preserve(source, listOf("use_package", "read_file", "package_proxy"))))
    }

    @Test fun aPreferenceForUnavailableToolsDoesNotAffectTheVisibleSet() {
        val request = ToolDefinitionOrder.preserve(source, listOf("removed", "forbidden"))
        assertEquals(ToolDefinitionOrder.declarations(source), ToolDefinitionOrder.declarations(request))
    }

    @Test fun cliOrHookOrderAndAmbiguousNamesArePreserved() {
        assertEquals(source, ToolDefinitionOrder.declarations(ToolDefinitionOrder.preserve(source)))
        val duplicate = source + use.copy(description = "另一来源")
        assertSame(duplicate, ToolDefinitionOrder.declarations(duplicate))
        assertEquals(duplicate, ToolDefinitionOrder.declarations(
            ToolDefinitionOrder.preserve(duplicate, listOf("read_file"))))
    }

    @Test fun changedPermissionsAndSchemasRemainDistinctBetweenRequests() {
        val full = ToolDefinitionOrder.declarations(source)
        assertEquals(listOf(read), ToolDefinitionOrder.declarations(listOf(read)))
        assertNotEquals(full, ToolDefinitionOrder.declarations(listOf(use, proxy, read.copy(description = "更改"))))
        assertEquals(full, ToolDefinitionOrder.declarations(source))
    }
}
