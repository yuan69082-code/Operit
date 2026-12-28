package com.ai.assistance.operit.ui.features.workflow.screens

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.data.model.ExecuteNode
import com.ai.assistance.operit.data.model.Workflow
import com.ai.assistance.operit.data.preferences.initAndroidPermissionPreferences
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class WorkflowNodePackagePreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test(timeout = 120_000)
    fun cancellingAfterSchemaLoadPreservesPackageChoicesAndExplicitActivationStillWorks() {
        val context = compose.activity
        // This fixture uses a plain Application. NodeDialog registers real tools.
        initAndroidPermissionPreferences(context.applicationContext)
        val packageName = "workflow_preview_fixture"
        val action = "$packageName:inspect"
        val description = "Fixture tool from the matching state"
        val directory = File(context.getExternalFilesDir(null), "packages").apply { mkdirs() }
        File(directory, "$packageName.js").writeText(
            """
            /* METADATA
            {
              "name": "$packageName", "description": "Preview fixture", "tools": [],
              "enabledByDefault": false,
              "states": [{
                "id": "android", "condition": "platform.android", "tools": [{
                  "name": "inspect", "description": "$description",
                  "parameters": [{"name":"fixture_path","description":"Fixture path","type":"string"}]
                }]
              }]
            }
            */
            exports.inspect = function () { return "fixture"; };
            """.trimIndent()
        )
        val handler = AIToolHandler.getInstance(context)
        val packages = handler.getOrCreatePackageManager()
        val node = ExecuteNode(actionType = action)
        val workflow = Workflow(id = "fixture", nodes = listOf(node))
        val open = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                if (open.value) {
                    NodeDialog(
                        node,
                        workflow,
                        onDismiss = { open.value = false },
                        onConfirm = { error("The editor should have been cancelled") }
                    )
                }
            }
        }
        fun awaitSchema() {
            compose.waitUntil(40_000) {
                compose.onAllNodesWithText(description).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("fixture_path").assertExists()
        }
        fun cancel() {
            compose.onNodeWithText(context.getString(R.string.cancel_action)).performClick()
            compose.waitForIdle()
            assertFalse(open.value)
        }

        compose.waitUntil(40_000) {
            compose.runOnIdle { packages.getPackageTools(packageName) != null }
        }
        compose.runOnIdle {
            packages.enablePackage(packageName)
            packages.disablePackage(packageName)
            assertFalse(packages.isPackageEnabled(packageName))
            open.value = true
        }
        awaitSchema()
        cancel()
        assertFalse(packages.isPackageEnabled(packageName))
        assertFalse(action in handler.getAllToolNames())
        assertNull(packages.getActivePackageStateId(packageName))

        compose.runOnIdle { open.value = true }
        awaitSchema()
        packages.enablePackage(packageName)
        cancel()
        assertTrue(packages.isPackageEnabled(packageName))
        assertFalse(action in handler.getAllToolNames())
        assertNull(packages.getActivePackageStateId(packageName))

        packages.usePackage(packageName)
        assertTrue(action in handler.getAllToolNames())
        assertEquals("android", packages.getActivePackageStateId(packageName))
    }
}
