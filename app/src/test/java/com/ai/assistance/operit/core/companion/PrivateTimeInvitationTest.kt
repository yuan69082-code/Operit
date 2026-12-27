package com.ai.assistance.operit.core.companion

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.core.companion.PrivateTimePolicy.objects
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PrivateTimeInvitationTest {
    private lateinit var time: PrivateTime
    private lateinit var role: String
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day = LocalDate.now(zone).plusDays(2)
    private val at = day.atTime(9, 1).atZone(zone).toInstant().toEpochMilli()
    private val invitation = "一分钟后唤醒一次"

    @Before fun setup(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        for (manager in listOf(CharacterCardManager::class.java, ChatHistoryManager::class.java)) {
            manager.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
        }
        role = CharacterCardManager.getInstance(context).createCharacterCard(CharacterCard("", "邀请"))
        InternalStateStore(context).configure(role, true)
        time = PrivateTime(context)
        time.configure(role, JSONObject().put("expected_version", 0).put("enabled", true)
            .put("start", "00:00").put("end", "00:00").put("zone", zone.id))
    }

    private fun invite() = time.reserve(role, at, "用户希望一分钟后醒来看看；可联系，也可保持安静。",
        "other", "invitation", source = "contact", userMessage = invitation)
    private fun plan() = time.status(role, day.toString(), false).getJSONObject("plan")
    private fun JSONObject.slot(id: String) = getJSONArray("items").objects().single { it.getString("id") == id }

    @Test fun cancellingOwnContactDoesNotDecideForAnInvitation() {
        invite()
        time.reserve(role, at + 1_800_000, "自己的提醒", "other", "mine", source = "contact")
        time.reserve(role, at + 3_600_000, "阅读", "explore", "read", source = "exploration")
        val original = plan().slot("invitation")
        assertEquals("user", original.getString("author"))
        assertEquals(1, time.cancelReservations(role, "contact").getInt("cancelled"))
        val saved = plan()
        assertEquals("cancelled", saved.slot("mine").getString("status"))
        assertEquals("planned", saved.slot("read").getString("status"))
        assertEquals(original.toString(), saved.slot("invitation").toString())
        assertEquals(0, time.cancelReservations(role, "contact").getInt("cancelled"))
        assertEquals(saved.getInt("version"), plan().getInt("version"))

        val notice = requireNotNull(PrivateTimePolicy.due(plan(), at, invitationsOnly = true))
        assertEquals("invitation", notice.slotId)
        assertTrue(notice.text.contains(invitation))
        val declined = time.progress(role, JSONObject().put("date", day.toString())
            .put("expected_version", saved.getInt("version")).put("slot_id", "invitation")
            .put("status", "declined").put("note", "想继续休息"))
        assertEquals("declined", declined.slot("invitation").getString("status"))
        assertEquals(invitation, declined.slot("invitation").getString("message"))
        assertNull(PrivateTimePolicy.due(plan(), at, invitationsOnly = true))
        assertEquals(1, time.cancelReservations(role, "exploration").getInt("cancelled"))
        assertEquals("declined", plan().slot("invitation").getString("status"))
    }

    @Test fun invitationAloneDoesNotCreateACancellationOrARevision() {
        invite()
        val before = plan()
        val result = time.cancelReservations(role, "contact")
        assertEquals(0, result.getInt("cancelled"))
        assertFalse(result.has("generation"))
        assertEquals(before.toString(), plan().toString())
    }
}
