package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONObject
import kotlin.random.Random

/** Only published memory may be drawn automatically. Other sources require a hand-picked excerpt. */
internal object DreamMaterials {
    suspend fun opening(context: Context, role: String, chat: String, design: JSONObject, random: Random): List<JSONObject> {
        val anchor = design.optJSONObject("anchor")
        val kinds = anchor?.optJSONArray("source_kinds")
        if (kinds != null && (0 until kinds.length()).none { kinds.getString(it) == "memory" }) return emptyList()
        if (anchor?.optJSONArray("selected").objects().any { it.optString("kind") == "memory" }) return emptyList()
        check(!InternalStateStore(context).requireRecipient(role, chat)) { "梦境素材只能取自本助手私域" }
        return DreamMaterialCatalog(context, role).sample(setOf("memory"), random)
    }
}
