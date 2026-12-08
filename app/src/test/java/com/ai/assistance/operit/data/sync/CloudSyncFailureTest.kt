package com.ai.assistance.operit.data.sync

import org.junit.Assert.*
import org.junit.Test

class CloudSyncFailureTest {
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
