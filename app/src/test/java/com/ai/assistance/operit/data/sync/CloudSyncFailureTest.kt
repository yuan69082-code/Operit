package com.ai.assistance.operit.data.sync

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudSyncFailureTest {
    @Test fun onlyUnchangedConnectionSettingsReuseTheTransport() {
        val clients = SyncConnection()
        val settings = JSONObject().put("subject", "owner").put("token", "first").put("endpoint", "https://localhost")
        val first = clients.client(settings)
        assertSame(first, clients.client(JSONObject(settings.toString())))
        settings.put("token", "second")
        val rotated = clients.client(settings)
        assertNotSame(first, rotated)
        settings.put("certificate", "invalid")
        assertTrue(runCatching { clients.client(settings) }.isFailure)
        settings.remove("certificate")
        assertSame(rotated, clients.client(settings))
    }

    @Test fun diagnosticsShowSourceLocationWithoutLeakingExceptionContent() {
        val error = IllegalStateException("private chat and bearer secret")
        error.stackTrace = arrayOf(StackTraceElement("com.ai.assistance.operit.data.sync.CloudSyncStore", "local", "CloudSyncStore.kt", 114))
        val code = syncFailureCode(error)
        assertEquals("IllegalStateException:CloudSyncStore.local:114", code)
        assertFalse(code.contains("private")); assertFalse(code.contains("secret"))
    }

    @Test fun expectedFailuresHaveSpecificSafeCodes() {
        assertEquals("attachment_copy_commit_failed", syncFailureCode(SyncDataError("attachment_copy_commit_failed")))
        assertEquals("protocol_mismatch", syncFailureCode(SyncHttpError("protocol_mismatch")))
    }
}
