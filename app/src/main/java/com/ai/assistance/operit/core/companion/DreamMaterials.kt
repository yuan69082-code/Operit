package com.ai.assistance.operit.core.companion

import android.content.Context
import org.json.JSONObject
import kotlin.random.Random

/** Existing assistant-owned stores only: no external scan, source mutation or additional model call. */
internal object DreamMaterials {
    suspend fun sample(context: Context, role: String, chat: String, random: Random = Random.Default,
                       kinds: Set<String> = DreamMaterialCatalog.kinds.keys): List<JSONObject> {
        check(!InternalStateStore(context).requireRecipient(role, chat)) { "梦境素材只能取自本助手私域" }
        return DreamMaterialCatalog(context, role).sample(kinds, random)
    }
}
