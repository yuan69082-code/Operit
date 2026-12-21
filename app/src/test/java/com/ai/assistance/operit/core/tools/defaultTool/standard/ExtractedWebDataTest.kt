package com.ai.assistance.operit.core.tools.defaultTool.standard

import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ExtractedWebDataTest {
    @Test fun javascriptStringKeepsLineBreaksLiteralSlashesAndQuotesDistinct() {
        val body = "一\n二\\n三\t\"四\""
        val page = ExtractedWebData("标题", "https://example.org/", body)
        val wrapped = Json.encodeToString(Json.encodeToString(page))
        assertEquals(page, ExtractedWebData.decode(wrapped))
    }

    @Test fun scriptFailureDoesNotTurnIntoMissingFieldsOrPageContent() {
        val wrapped = Json.encodeToString("""{"error":"读取失败"}""")
        val failure = assertThrows(IllegalStateException::class.java) { ExtractedWebData.decode(wrapped) }
        assertEquals("读取失败", failure.message)
    }

    @Test fun incompletePayloadIsNotAVisitResult() {
        val wrapped = Json.encodeToString("""{"title":"缺少正文"}""")
        assertThrows(SerializationException::class.java) { ExtractedWebData.decode(wrapped) }
    }
}
