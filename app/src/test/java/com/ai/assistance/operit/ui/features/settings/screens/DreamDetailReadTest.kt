package com.ai.assistance.operit.ui.features.settings.screens

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamDetailReadTest {
    @Test fun failedPollRetainsTheAlreadyLoadedPageAndSuccessfulRetryClearsTheError() {
        val first = JSONObject().put("text", "既有片段")
        val updated = JSONObject().put("text", "重新读取的片段")
        val opening = DreamDetailRead()
        val visible = opening.complete(opening, Result.success(first))
        val failed = visible.complete(visible, Result.failure(IllegalStateException("synthetic read failure")))

        assertSame(first, failed.record)
        assertEquals("暂时无法读取这条梦境。", failed.error)
        val retry = failed.start()
        assertSame(first, retry.record)
        assertTrue(retry.loading)

        val recovered = retry.complete(retry, Result.success(updated))
        assertSame(updated, recovered.record)
        assertNull(recovered.error)
        assertFalse(recovered.loading)
    }

    @Test fun anOlderFailureCannotObscureTheCurrentSuccessfulRead() {
        val old = DreamDetailRead()
        val newer = old.start()
        val current = newer.complete(newer, Result.success(JSONObject().put("text", "当前")))

        assertSame(current, current.complete(old, Result.failure(IllegalStateException("late failure"))))
        assertNull(current.error)
    }

    @Test fun aResponseFromAnotherReadCannotFillTheCurrentBlankPage() {
        val old = DreamDetailRead()
        val currentPage = DreamDetailRead()
        val current = currentPage.complete(old, Result.success(JSONObject().put("text", "错页")))

        assertSame(currentPage, current)
        assertNull(current.record)
        assertTrue(current.loading)
    }

    @Test fun missingRecordDropsThePreviouslyLoadedBody() {
        val opening = DreamDetailRead()
        val visible = opening.complete(opening, Result.success(JSONObject().put("text", "此前可读")))
        val request = visible.start()
        val missing = request.complete(request, Result.success(null))

        assertNull(missing.record)
        assertEquals("这条梦境记录已不可用。", missing.error)
        assertFalse(missing.loading)
    }
}
