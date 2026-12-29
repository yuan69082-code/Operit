package com.ai.assistance.operit.core.companion

import android.content.Context
import android.content.SharedPreferences
import com.ai.assistance.operit.data.preferences.AssistantScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId

/** Plain notifications, without contents. Only open rooms retain a subscription. */
internal object RoomLifeChanges {
    private val listeners = mutableMapOf<String, MutableSet<Channel<Unit>>>()
    private val calendar = setOf("private_time_plan", "private_time_config")
    private val privateKinds = setOf("rest", "attention_index", "episode", "inner_time")

    fun register(role: String, channel: Channel<Unit>) = synchronized(listeners) {
        listeners.getOrPut(role) { mutableSetOf() }.add(channel)
    }

    fun unregister(role: String, channel: Channel<Unit>) = synchronized(listeners) {
        listeners[role]?.let { channels ->
            channels.remove(channel)
            if (channels.isEmpty()) listeners.remove(role)
        }
    }

    fun committed(scope: String, changes: Set<String>) {
        if (!scope.startsWith("internal-state:")) return
        val role = scope.removePrefix("internal-state:")
        val channels = synchronized(listeners) { listeners[role]?.toList() } ?: return
        if (changes.any { it.substringBefore(':') in calendar || it.substringBefore(':') in privateKinds })
            channels.forEach { it.trySend(Unit) }
    }

    // Category reports become durable before their SQL index is materialized on the next read.
    fun document(scope: String, before: org.json.JSONObject?, data: org.json.JSONObject) {
        if (!scope.startsWith("internal-state:")) return
        val journal = data.optJSONObject("category_commit") ?: return
        if (journal.optString("id") == before?.optJSONObject("category_commit")?.optString("id")) return
        val rows = journal.optJSONArray("rows") ?: return
        for (i in 0 until rows.length()) {
            val kind = rows.optJSONObject(i)?.optString("storage_kind") ?: continue
            if (kind in privateKinds) {
                committed(scope, setOf(kind))
                return
            }
        }
    }
}

/** This stream performs only user-side reads. It is cold, and has no background worker or model traffic. */
internal class RoomLife(private val context: Context) {
    private val store = CompanionStore(context)

    suspend fun current(role: String, chat: String): RoomMoment? {
        check(AssistantScope.callerId() == null)
        return withContext(Dispatchers.IO) {
            val state = InternalStateStore(context)
            suspend fun valid() = AssistantWindowRouter.wakeChat(context, role) == chat
            if (!valid()) return@withContext null
            val result = store.syncLocked(SubjectStateBoundary.scope(role, "internal-state")) {
                val enabled = state.enabled(role)
                val clock = if (enabled) store.readPrivateCategories(role, includeEpisodeClock = true) else null
                val config = store.activityRead(role, "private_time_config", "current")
                    ?.takeIf { it.optString("owner") == role && it.optBoolean("enabled") }
                val zone = if (config != null) ZoneId.of(config.getString("zone")) else ZoneId.systemDefault()
                val now = System.currentTimeMillis()
                store.roomMoment(role, chat, now, zone, clock, config != null,
                    config != null && WanderSettings.read(context, role).enabled)
            }
            if (valid()) result else null
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observe(role: String, chat: String): Flow<RoomMoment?> =
        AssistantWindowRouter.privateOwner(context, role, chat).flatMapLatest { matches ->
            if (matches) observeChanges(role, chat) else flowOf(null)
        }

    private fun observeChanges(role: String, chat: String): Flow<RoomMoment?> = flow {
        val updates = Channel<Unit>(Channel.CONFLATED)
        val preferences = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "internal_state:$role" || key == "assistant_window:$role" || key == null) updates.trySend(Unit)
        }
        val wander = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "enabled" || key == null) updates.trySend(Unit)
        }
        val wanderPrefs = WanderSettings.prefs(context, role)
        RoomLifeChanges.register(role, updates)
        try {
            store.preferences.registerOnSharedPreferenceChangeListener(preferences)
            wanderPrefs.registerOnSharedPreferenceChangeListener(wander)
            while (true) {
                val moment = current(role, chat)
                emit(moment)
                // Wake the view at a real appointment boundary, never a scheduled assistant turn.
                if (moment == null) updates.receive()
                else withTimeoutOrNull((moment.nextBoundaryAt - System.currentTimeMillis()).coerceAtLeast(1)) { updates.receive() }
            }
        } finally {
            store.preferences.unregisterOnSharedPreferenceChangeListener(preferences)
            wanderPrefs.unregisterOnSharedPreferenceChangeListener(wander)
            RoomLifeChanges.unregister(role, updates)
            updates.close()
        }
    }
}
