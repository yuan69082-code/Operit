package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ModelRoutes
import com.ai.assistance.operit.api.chat.enhance.RouteMode
import com.ai.assistance.operit.api.chat.enhance.RouteSetting
import com.ai.assistance.operit.api.chat.enhance.RouteTarget
import com.ai.assistance.operit.api.chat.enhance.RouteUse
import com.ai.assistance.operit.core.companion.CompanionStore
import com.ai.assistance.operit.core.companion.DreamSettings
import com.ai.assistance.operit.core.companion.RoomPolicy
import com.ai.assistance.operit.core.companion.WanderOptions
import com.ai.assistance.operit.core.companion.WanderSettings
import com.ai.assistance.operit.data.model.getModelList
import com.ai.assistance.operit.data.preferences.AssistantScope
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** Only explicit preferences travel. Model configuration, API credentials, health,
 * runtime selections and grants remain under the control of the receiving phone. */
internal class SettingsReplica(
    private val context: Context, private val role: String,
    private val catalog: suspend () -> Map<String, List<String>> = {
        ModelConfigManager(context).getAllConfigSummaries().associate { it.id to getModelList(it.modelName) }
    }
) : CompanionSource {
    override val domain = "settings"
    private val store = CompanionStore(context)
    private val room = "room:$role"
    private val roomKeys = setOf("title", "subtitle", "widgets", "dates", "summary_user_address")
    private val routes = ModelRoutes(context, role)
    private val dream = DreamSettings(context)
    private val owner = URLEncoder.encode(role, "UTF-8")
    private val state = context.getSharedPreferences("replica_models_$owner", Context.MODE_PRIVATE)
    private val roaming = context.getSharedPreferences("private_wander_$owner", Context.MODE_PRIVATE)
    private val orders = context.getSharedPreferences("ordered_model_routes", Context.MODE_PRIVATE)
    private val modelKeys = RouteUse.values().map { "route:${it.name}" } + "dream"
    private var models = emptyMap<String, List<String>>()

    private fun host() = check(role.isNotBlank() && AssistantScope.callerId() == null)
    override fun keys() = listOf("wander") + roomKeys.map { "room:$it" } + modelKeys
    override fun generation(): Long {
        val order = RouteUse.values().fold(0L) { total, use ->
            total * 31 + orders.getString("order:${use.name}:$role", null).hashCode()
        }
        return (((order * 31 + roaming.all.hashCode()) * 31 + CompanionStore.mindChanges.get()) * 31 +
            state.all.hashCode()) * 31 + models.hashCode()
    }

    private fun local(key: String): JSONObject? {
        host()
        return when {
            key == "wander" -> if (!roaming.contains("enabled")) null else with(WanderSettings.read(context, role)) {
                JSONObject().put("enabled", enabled).put("self", selfSchedule).put("minutes", minutes)
                    .put("extend", allowExtend).put("thoughts", thoughts).put("share", share)
                    .put("online", online).put("hosts", JSONArray(hosts.sorted())).put("tools", toolLimit)
                    .put("models", modelLimit).put("cost", dailyCost)
            }
            key.startsWith("room:") -> {
                val field = key.substringAfter(':')
                require(field in roomKeys)
                val data = store.read(room)
                if (data.has(field)) JSONObject().put(field, data.get(field)) else null
            }
            key == "dream" -> {
                val binding = dream.read(role)
                if (binding == null) return if (state.contains("dreamSeen")) JSONObject().put("clear", true) else null
                // The same model can have a different position on the other phone.
                val name = models[binding.configId]?.getOrNull(binding.index) ?: return null
                JSONObject().put("config", binding.configId).put("model", name)
            }
            else -> {
                require(key in modelKeys)
                val use = RouteUse.valueOf(key.substringAfter(':'))
                if (!orders.contains("order:${use.name}:$role")) return null
                val setting = routes.read(use)
                JSONObject().put("mode", setting.mode.name).put("targets", JSONArray(setting.targets.map {
                    JSONObject().put("config", it.configId).put("model", it.model)
                }))
            }
        }
    }

    private fun pending(key: String) = state.getString(key, null)?.let { JSONObject(it) }
    fun hasPending() = modelKeys.any { state.contains(it) }

    // Preserve a received order as one unit. A partial list could route a private
    // request to the wrong provider. Never send the old local order back over it.
    override fun read(key: String): JSONObject? {
        val current = local(key)
        val waiting = pending(key)
        return if (waiting != null && waiting.getString("before") == signature(current?.toString()))
            waiting.getJSONObject("value") else current
    }

    override suspend fun unpack(key: String, row: JSONObject): JSONObject {
        if (key in modelKeys) models = catalog()
        return row
    }

    override suspend fun pack(key: String, row: JSONObject): JSONObject {
        if (key == "dream") check(state.edit().putBoolean("dreamSeen", true).commit())
        return row
    }

    suspend fun retryPending() {
        host()
        if (!hasPending() && dream.read(role) == null) return
        models = catalog()
        for (key in modelKeys) {
            val waiting = pending(key) ?: continue
            val current = local(key)?.toString()
            if (waiting.getString("before") != signature(current) || install(key, waiting.getJSONObject("value")))
                check(state.edit().remove(key).commit())
        }
    }

    private suspend fun install(key: String, row: JSONObject): Boolean {
        if (key == "dream") {
            val binding = if (row.optBoolean("clear")) null else {
                val id = row.getString("config")
                val index = models[id].orEmpty().indexOf(row.getString("model"))
                if (index < 0) return false
                DreamSettings.Binding(id, index)
            }
            dream.save(role, binding)
            check(state.edit().putBoolean("dreamSeen", true).commit())
        } else {
            val targets = row.getJSONArray("targets")
            val order = List(targets.length()) { i ->
                val item = targets.getJSONObject(i)
                RouteTarget(item.getString("config"), item.getString("model"))
            }
            if (order.any { it.model !in models[it.configId].orEmpty() }) return false
            routes.save(RouteUse.valueOf(key.substringAfter(':')), RouteSetting(RouteMode.valueOf(row.getString("mode")), order))
        }
        return true
    }

    override suspend fun apply(key: String, expected: String?, row: JSONObject?) {
        host()
        requireNotNull(row)
        if (key in modelKeys) models = catalog()
        check(read(key)?.toString() == expected) { "companion_changed_locally" }
        when {
            key == "wander" -> {
                val hosts = row.getJSONArray("hosts")
                WanderSettings.save(context, role, WanderOptions(
                    enabled = row.getBoolean("enabled"), selfSchedule = row.getBoolean("self"),
                    minutes = row.getInt("minutes"), allowExtend = row.getBoolean("extend"),
                    thoughts = row.getBoolean("thoughts"), share = row.getBoolean("share"),
                    online = row.getBoolean("online"), hosts = List(hosts.length()) { hosts.getString(it) }.toSet(),
                    toolLimit = row.getInt("tools"), modelLimit = row.getInt("models"), dailyCost = row.getDouble("cost")
                ))
            }
            key.startsWith("room:") -> {
                val field = key.substringAfter(':')
                require(field in roomKeys && row.length() == 1)
                if (field == "summary_user_address") {
                    val name = row.getString(field)
                    require(name.isNotBlank() && name.length <= 80 && '\n' !in name && '\r' !in name)
                } else RoomPolicy.validate(row)
                store.syncLocked(room) {
                    check(read(key)?.toString() == expected) { "companion_changed_locally" }
                    store.update(room) { it.put(field, row.get(field)) }
                }
            }
            else -> {
                require(key in modelKeys)
                val before = signature(local(key)?.toString())
                val edit = state.edit()
                if (install(key, row)) edit.remove(key)
                else edit.putString(key, JSONObject().put("before", before).put("value", row).toString())
                check(edit.commit())
            }
        }
    }
}
