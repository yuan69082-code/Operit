package com.ai.assistance.operit.core.companion

import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.ToolRuntimeContext
import org.junit.Assert.assertThrows
import org.junit.Test

class BugNotebookToolsTest {
    @Test fun toolArgumentsCannotForgeAnotherAssistantOrWindow() {
        val runtime = ToolRuntimeContext(callerCardId = "self", callerChatId = "current")
        BugNotebookTools.requireCaller("self", "current", runtime)
        assertThrows(IllegalArgumentException::class.java) { BugNotebookTools.requireCaller("other", "current", runtime) }
        assertThrows(IllegalArgumentException::class.java) { BugNotebookTools.requireCaller("self", "other-window", runtime) }
        assertThrows(IllegalArgumentException::class.java) { BugNotebookTools.requireCaller("self", "current", null) }
    }
}
