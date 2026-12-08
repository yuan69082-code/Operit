package com.ai.assistance.operit.data.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudSyncRefreshBusTest {
    @Test fun busyChatUiDoesNotBlockIncomingCommitsAndEventuallyShowsLatestData() = runBlocking {
        val bus = CloudSyncRefreshBus()
        val uiBusy = CompletableDeferred<Unit>()
        val releaseUi = CompletableDeferred<Unit>()
        val refreshed = CompletableDeferred<Int>()
        var committed = 0
        val ui = launch(start = CoroutineStart.UNDISPATCHED) {
            bus.updates.collect {
                if (!uiBusy.isCompleted) {
                    uiBusy.complete(Unit)
                    releaseUi.await()
                } else refreshed.complete(committed)
            }
        }
        try {
            bus.notifyChanged()
            withTimeout(2000) { uiBusy.await() }
            // More updates than the old buffer could hold while the UI awaits a model reply.
            withTimeout(2000) {
                repeat(100) { committed++; bus.notifyChanged() }
            }
            releaseUi.complete(Unit)
            assertEquals(100, withTimeout(2000) { refreshed.await() })
        } finally {
            ui.cancelAndJoin()
        }
    }
}
