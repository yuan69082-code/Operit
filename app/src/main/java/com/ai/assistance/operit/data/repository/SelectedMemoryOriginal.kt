package com.ai.assistance.operit.data.repository

import com.ai.assistance.operit.data.model.ChatMessage
import org.json.JSONException
import org.json.JSONObject

/** Identity verified against the group chat at selection time. Store the existing
 * history key in the local task envelope, never a second copy of the message. */
@ConsistentCopyVisibility
internal data class SelectedMemoryOriginal private constructor(
    val messageId: Long, val at: Long, val variant: Int, val sourceKey: String
) {
    init {
        require(messageId > 0 && at > 0 && variant >= 0 && sourceKey.isNotBlank())
    }

    fun encode(binding: MemoryTaskBinding): String {
        require(binding.group != null && sourceKey.startsWith("${binding.chat}:$at:$variant:"))
        return JSONObject(binding.encode()).put("selection", JSONObject()
            .put("id", messageId).put("at", at).put("variant", variant).put("key", sourceKey)).toString()
    }

    fun matches(id: Long, chat: String, message: ChatMessage): Boolean =
        messageId == id && at == message.timestamp && message.sender == "user" &&
            variant == message.selectedVariantIndex && key(chat, message) == sourceKey

    companion object {
        private fun key(chat: String, message: ChatMessage) = MemoryHistory.SourceMessage(
            message.timestamp, message.sender, message.selectedVariantIndex, message.content
        ).key(chat)

        fun capture(messageId: Long, chat: String, message: ChatMessage): SelectedMemoryOriginal {
            require(chat.isNotBlank() && message.sender == "user" && message.content.isNotBlank())
            return SelectedMemoryOriginal(messageId, message.timestamp, message.selectedVariantIndex, key(chat, message))
        }

        fun decode(raw: String?): SelectedMemoryOriginal? {
            if (raw.isNullOrBlank()) return null
            return try {
                val selection = JSONObject(raw).getJSONObject("selection")
                val id = selection.get("id")
                val at = selection.get("at")
                if ((id !is Int && id !is Long) || (at !is Int && at !is Long)) return null
                SelectedMemoryOriginal((id as Number).toLong(), (at as Number).toLong(),
                    selection.get("variant") as? Int ?: return null, selection.get("key") as? String ?: return null)
            } catch (_: JSONException) { null }
              catch (_: IllegalArgumentException) { null }
        }
    }
}
