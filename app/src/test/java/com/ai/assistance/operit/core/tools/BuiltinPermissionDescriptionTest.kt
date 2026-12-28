package com.ai.assistance.operit.core.tools

import android.app.Application
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.ui.permissions.ToolPermissionSystem
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.preferences.initAndroidPermissionPreferences
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class BuiltinPermissionDescriptionTest {
    @Test fun confirmationsShowTheSettingAndRequestedDocumentRange() {
        val context = RuntimeEnvironment.getApplication() as Application
        initAndroidPermissionPreferences(context)
        registerAllTools(AIToolHandler.getInstance(context), context)
        val permissions = ToolPermissionSystem.getInstance(context)
        for (name in listOf("get_system_setting", "modify_system_setting")) {
            val args = listOf(ToolParameter("key", "decoy"), ToolParameter("setting", "fixture_setting"),
                ToolParameter("namespace", "secure"), ToolParameter("value", "example"))
            val label = permissions.getOperationDescription(AITool(name, args))
            assertTrue(label, label.contains("secure/fixture_setting"))
            assertFalse(label.contains("decoy"))
            val defaults = permissions.getOperationDescription(AITool(name, args.filterNot { it.name == "namespace" }))
            assertTrue(defaults, defaults.contains("system/fixture_setting"))
        }
        for (name in listOf("read_file", "read_file_part")) {
            val args = listOf(ToolParameter("path", "/test.pdf"), ToolParameter("start_page", "11"),
                ToolParameter("end_page", "27"), ToolParameter("start_column", "55"))
            val label = permissions.getOperationDescription(AITool(name, args))
            assertTrue(label, label.contains("/test.pdf") && label.contains("11") && label.contains("27"))
            assertEquals(name == "read_file_part", label.contains("55"))
        }
    }
}
