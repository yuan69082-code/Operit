package com.ai.assistance.operit.core.tools.packTool

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.ToolExecutor
import com.ai.assistance.operit.core.tools.mcp.MCPToolExecutor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PackageActivationReceiptTest {
    @Test(timeout = 30_000)
    fun missingAndUnconfiguredPackagesReturnFailureWhileAnEmptyPackageIsValid() {
        val app = RuntimeEnvironment.getApplication()
        val packages = setOf("fixture_empty", "fixture_needs_env")
        val assets = Mockito.mock(AssetManager::class.java) { call ->
            when (call.method.name) {
                "list" -> packages.map { "$it.js" }.toTypedArray()
                "open" -> {
                    val name = call.arguments.first().toString().substringAfterLast('/').removeSuffix(".js")
                    val env = if (name == "fixture_needs_env") """["OPERIT_FIXTURE_REQUIRED_ONLY"]""" else "[]"
                    val script = """/* METADATA
                        {"name":"$name","description":"Activation fixture","tools":[],"env":$env}
                    */""".trimIndent()
                    ByteArrayInputStream(script.toByteArray())
                }
                else -> Mockito.RETURNS_DEFAULTS.answer(call)
            }
        }
        val context = object : ContextWrapper(app) { override fun getAssets() = assets }
        val manager = PackageManager::class.java
            .getDeclaredConstructor(Context::class.java, AIToolHandler::class.java)
            .apply { isAccessible = true }.newInstance(context, AIToolHandler.getInstance(app))
        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.submit(Callable {
                assertTrue(manager.getAvailablePackages().keys.containsAll(packages))
                for (name in packages) manager.enablePackage(name)
                val missing = manager.executeUsePackageTool("use_package", "fixture_not_installed")
                assertFalse(missing.success)
                assertTrue(missing.error.orEmpty().contains("fixture_not_installed"))
                assertEquals("", missing.result.toString())
                val unconfigured = manager.executeUsePackageTool("use_package", "fixture_needs_env")
                assertFalse(unconfigured.success)
                assertTrue(unconfigured.error.orEmpty().contains("OPERIT_FIXTURE_REQUIRED_ONLY"))
                val empty = manager.executeUsePackageTool("use_package", "fixture_empty")
                assertTrue(empty.error, empty.success)
                assertTrue(empty.result.toString().contains("Using package: fixture_empty"))
            }).get(25, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun replacingAnMcpCatalogueLeavesOtherExecutorsAndOtherServersAvailable() {
        val handler = AIToolHandler.getInstance(RuntimeEnvironment.getApplication())
        val mcp = Mockito.mock(MCPToolExecutor::class.java)
        val local = Mockito.mock(ToolExecutor::class.java)
        handler.registerTool("fixture:old", executor = mcp)
        handler.registerTool("fixture:local", executor = local)
        handler.registerTool("fixture2:old", executor = mcp)

        handler.replaceMcpTools("fixture", setOf("fixture:new")) {
            handler.registerTool("fixture:new", executor = mcp)
        }
        assertNull(handler.getToolExecutor("fixture:old"))
        assertSame(mcp, handler.getToolExecutor("fixture:new"))
        handler.replaceMcpTools("fixture", emptySet()) {}
        assertNull(handler.getToolExecutor("fixture:new"))
        assertSame(local, handler.getToolExecutor("fixture:local"))
        assertSame(mcp, handler.getToolExecutor("fixture2:old"))
    }
}
