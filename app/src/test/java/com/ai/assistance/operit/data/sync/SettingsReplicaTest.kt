package com.ai.assistance.operit.data.sync

import android.app.Application
import com.ai.assistance.operit.api.chat.enhance.*
import com.ai.assistance.operit.core.companion.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SettingsReplicaTest {
    @Test fun partialCatalogWaitsWithoutLosingOrderHealthOrOtherSettings(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        var models = mapOf("local" to listOf("one"))
        val source = SettingsReplica(app, "sender") { models }
        val destination = SettingsReplica(app, "peer") { models }
        val primary = RouteTarget("remote", "two")
        val second = RouteTarget("local", "one")
        val target = RouteSetting(RouteMode.CUSTOM, listOf(primary, second))
        val peer = ModelRoutes(app, "peer")
        val original = RouteSetting(RouteMode.CUSTOM, listOf(second))
        peer.save(RouteUse.VOICE, original)
        peer.cool(second, 11L)
        ModelRoutes(app, "sender").save(RouteUse.VOICE, target)
        val key = "route:VOICE"
        val remote = requireNotNull(source.read(key))
        destination.apply(key, destination.read(key).toString(), remote)
        assertTrue(destination.hasPending())
        assertEquals(original, peer.read(RouteUse.VOICE))
        assertEquals(remote.toString(), destination.read(key).toString())
        val options = WanderOptions(online = true, hosts = setOf("b.org", "a.org"), minutes = 45,
            toolLimit = 0, modelLimit = 0, dailyCost = 2.75, selfSchedule = false)
        WanderSettings.save(app, "sender", options)
        destination.apply("wander", null, source.read("wander"))
        assertEquals(options, WanderSettings.read(app, "peer"))
        assertNull(SettingsReplica(app, "other").read("wander"))
        models = models + ("remote" to listOf("two"))
        SettingsReplica(app, "peer") { models }.retryPending()
        assertFalse(destination.hasPending())
        assertEquals(target, peer.read(RouteUse.VOICE))
        assertEquals(600011L, peer.until(second))
        assertFalse(remote.toString().contains("600011"))
    }

    @Test fun newerLocalChangeWinsOverAWaitingRouteAndRoomGrantsNeverTravel(): Unit = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        var models = emptyMap<String, List<String>>()
        val replica = SettingsReplica(app, "role") { models }
        val routes = ModelRoutes(app, "role")
        val setting = RouteSetting(RouteMode.OFF, emptyList())
        val row = JSONObject("""{"mode":"CUSTOM","targets":[{"config":"x","model":"y"}]}""")
        replica.apply("route:SCENE", null, row)
        routes.save(RouteUse.SCENE, setting)
        models = mapOf("x" to listOf("y"))
        replica.retryPending()
        assertEquals(setting, routes.read(RouteUse.SCENE))
        assertFalse(replica.hasPending())
        val store = CompanionStore(app)
        store.update("room:role") { it.put("title", "Room").put("ai_diary", true).put("locks", org.json.JSONArray()) }
        assertEquals("Room", requireNotNull(replica.read("room:title")).getString("title"))
        assertFalse(replica.keys().any { it.contains("ai_diary") || it.contains("locks") })
        assertTrue(runCatching { replica.apply("room:ai_diary", null, JSONObject().put("ai_diary", true)) }.isFailure)
    }
}
