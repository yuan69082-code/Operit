package com.ai.assistance.operit.core.companion

import org.junit.Assert.*
import org.junit.Test

class WanderOptionsTest {
    @Test fun specifiedHostsDoNotGrantGenericRequestsOrUnlistedRedirects() {
        val offline = WanderOptions()
        assertEquals(30, offline.minutes)
        assertNull(offline.denial("companion_reading", "get"))
        assertNotNull(offline.denial("companion_reading", "refresh"))
        val limited = offline.copy(online = true, hosts = setOf("read.example.org"))
        assertTrue(limited.acceptsHost("READ.EXAMPLE.ORG"))
        assertFalse(limited.acceptsHost("read.example.org.extra.net"))
        assertFalse(limited.acceptsHost("evilread.example.org"))
        assertNull(limited.denial("companion_reading", "fetch"))
        assertNotNull(limited.denial("visit_web", null))
        assertNotNull(limited.denial("http_request", null))
        val open = limited.copy(hosts = emptySet())
        assertNull(open.denial("visit_web", null))
        assertNotNull(open.denial("execute_shell", null))
        assertNotNull(open.copy(enabled = false).denial("visit_web", null))
    }

    @Test fun localOnlyDoesNotCloseTheNotebookAndUnboundedIsExplicit() {
        val options = WanderOptions(thoughts = false, toolLimit = 0, modelLimit = 0)
        assertNotNull(options.denial("companion_todo", "thought"))
        assertNotNull(options.denial("companion_todo", "thoughts"))
        assertNotNull(options.denial("companion_internal_state", "get", "thought"))
        assertFalse(options.allowSection("category_versions", "thought:old"))
        assertFalse(options.allowSection("recall_history", "thought:old"))
        assertTrue(options.allowSection("category_versions", "episode:old"))
        assertFalse(options.background.contains("念头池"))
        assertEquals("现在有一段属于你的自由时间，没有规定的任务。\n你可以随兴趣看看世界，继续之前没有想明白的事情，可以回看待办和念头池找感兴趣的做，也可以临时改变方向。", WanderOptions().background)
        assertNotNull(options.copy(share = false).denial("companion_study", "reply"))
        assertNull(options.copy(share = false).denial("companion_study", "read"))
        assertNotNull(options.copy(share = false).denial("companion_study", "write"))
        assertTrue(options.copy(share = false).allowItemVisibility("private"))
        assertFalse(options.copy(share = false).allowItemVisibility("shared"))
        assertTrue(options.allowItemVisibility("shared"))
        assertNull(options.denial("companion_todo", "list"))
        assertTrue(options.description().contains("不限"))
        assertThrows(IllegalArgumentException::class.java) { options.copy(minutes = 0) }
        assertThrows(IllegalArgumentException::class.java) { options.copy(dailyCost = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { options.copy(hosts = setOf("https://example.org")) }
    }
}
