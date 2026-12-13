package com.ai.assistance.operit.core.memory

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DailyMemoryOwnerTest {
    private val version = 1_797_000_012_345_678L
    private fun reply(owner: String, generation: Long = version) =
        JSONObject().put("protocol", 2).put("owner", owner).put("generation", generation)

    private fun selected(generation: Long, start: Long, token: String) = DailyMemoryOwner.read(
        reply("this_device", generation).put("token", token).put("valid_for_seconds", 90), start)

    @Test fun pollsNeverChooseAndChangesRequireTheVersionTheUserSaw() {
        val status = DailyMemoryOwner.request("phone", "status", null)
        assertTrue(status.has("expected_generation") && status.isNull("expected_generation"))
        for (action in listOf("select", "release", "rotate")) {
            assertThrows(IllegalArgumentException::class.java) { DailyMemoryOwner.request("phone", action, null) }
            val request = DailyMemoryOwner.request("phone", action, version)
            assertEquals(version, JSONObject(request.toString()).getLong("expected_generation"))
        }
        assertThrows(IllegalArgumentException::class.java) { DailyMemoryOwner.request("phone", "claim", version) }
    }

    @Test fun renewingAnExpiredProofKeepsTheSameAssignmentButHandoverInvalidatesOldTurns() {
        val original = selected(version, 0L, "first")
        val snapshot = original.fingerprint
        assertEquals("writer", original.state(true))
        assertEquals("paused", original.state(false))
        assertTrue(original.accepts(snapshot, 87_999L))
        assertFalse(original.accepts(snapshot, 88_000L))
        val renewed = selected(version, 200_000L, "first")
        assertTrue(renewed.accepts(snapshot, 200_001L))
        assertFalse(selected(version + 2, 200_000L, "back").accepts(snapshot, 200_001L))
        assertFalse(selected(version, 200_000L, "rotated").accepts(snapshot, 200_001L))
    }

    @Test fun readersAndUnassignedDevicesNeverReceiveProofs() {
        for ((owner, state) in listOf("other_device" to "reader", "unassigned" to "unassigned")) {
            val current = DailyMemoryOwner.read(reply(owner), 0L)
            assertNull(current.fence)
            assertEquals(state, current.state(true))
            assertFalse(current.accepts(current.fingerprint, 0L))
            assertThrows(IllegalArgumentException::class.java) {
                DailyMemoryOwner.read(reply(owner).put("token", "wrong"), 0L)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DailyMemoryOwner.read(reply("this_device").put("protocol", 1), 0L)
        }
    }
}
