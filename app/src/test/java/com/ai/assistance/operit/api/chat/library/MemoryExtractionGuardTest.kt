package com.ai.assistance.operit.api.chat.library

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MemoryExtractionGuardTest {
    @Test fun unreadLongOriginalCannotBeOverwrittenAndChangedVersionsRequireANewRead() {
        val long = MemoryExtractionGuard.Snapshot("long", 3, "长记录", "原文".repeat(4000))
        val small = MemoryExtractionGuard.Snapshot("small", 2, "已读记录", "当时喜欢，后来吃腻，现在偶尔想吃")
        val selected = MemoryExtractionGuard.select(listOf(long, small))
        assertEquals(mapOf("small" to 2), selected.versions)
        MemoryExtractionGuard.validate(selected.versions, listOf(small))
        assertThrows(IllegalArgumentException::class.java) { MemoryExtractionGuard.validate(selected.versions, listOf(long)) }
        assertThrows(IllegalArgumentException::class.java) { MemoryExtractionGuard.validate(selected.versions, listOf(small.copy(version = 3))) }
        assertThrows(IllegalArgumentException::class.java) { MemoryExtractionGuard.validate(selected.versions, listOf(small, small)) }
        assertTrue(selected.prompt.contains("full_content_supplied"))
        assertFalse(selected.prompt.contains(long.content))
        assertTrue(selected.prompt.contains(small.content))
    }
}
