package com.ai.assistance.operit.ui.permissions

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.data.model.AITool
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ToolPermissionRequestIsolationTest {
    private data class Window(
        val reply: (PermissionRequestResult) -> Unit,
        val dismissed: AtomicBoolean
    )

    @Test(timeout = 30_000)
    fun overlappingIdenticalPromptsKeepTheirOwnCancellationAndAnswer() = runBlocking {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            withTimeout(20_000) {
                val shown = Channel<Window>(Channel.UNLIMITED)
                val requested = Channel<Unit>(Channel.UNLIMITED)
                val system = ToolPermissionSystem(ApplicationProvider.getApplicationContext()) {
                    val overlay = mock<PermissionRequestOverlay>()
                    val dismissed = AtomicBoolean()
                    whenever(overlay.hasOverlayPermission()).thenReturn(true)
                    doAnswer { call ->
                        shown.trySend(Window(call.getArgument(2), dismissed))
                        Unit
                    }.whenever(overlay).show(any(), any(), any())
                    doAnswer { dismissed.set(true) }.whenever(overlay).dismiss()
                    overlay
                }
                val tool = AITool("synthetic_permission_fixture")
                system.registerOperationDescription(tool.name) {
                    requested.trySend(Unit)
                    "Fixture request"
                }

                val first = async { system.checkToolPermission(tool) }
                requested.receive()
                val firstWindow = shown.receive()
                val cancelledWaiter = async { system.checkToolPermission(tool) }
                requested.receive()
                val last = async { system.checkToolPermission(tool) }
                requested.receive()
                cancelledWaiter.cancelAndJoin()
                assertTrue(shown.tryReceive().isFailure)
                assertEquals(tool, system.getCurrentPermissionRequest()?.first)

                first.cancelAndJoin()
                val lastWindow = shown.receive()
                assertTrue(firstWindow.dismissed.get())
                withContext(main) {
                    firstWindow.reply(PermissionRequestResult.DENY)
                    firstWindow.reply(PermissionRequestResult.ALWAYS_ALLOW)
                    assertFalse(lastWindow.dismissed.get())
                    assertFalse(last.isCompleted)
                    lastWindow.reply(PermissionRequestResult.ALLOW)
                }
                assertEquals(ToolPermissionCheckResult.GRANTED, last.await())
                assertTrue(lastWindow.dismissed.get())
                assertFalse(system.hasActivePermissionRequest())
                assertNull(system.getToolPermissionOverride(tool.name))
            }
        } finally {
            Dispatchers.resetMain()
            main.close()
        }
    }
}
