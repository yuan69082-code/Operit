package com.ai.assistance.operit.core.companion

import android.content.Context
import com.ai.assistance.operit.data.preferences.AssistantScope
import org.json.JSONObject

/** Contact context belongs to one assistant in one chat. Reassigning the same chat
 * changes neither the author of a private note nor the author of a past contact. */
internal object ContactLedger {
    private fun key(role: String, chat: String): String {
        require(role.isNotBlank() && chat.isNotBlank() && !role.startsWith("group:") && !role.startsWith("unassigned:"))
        SubjectStateBoundary.authorize(role, AssistantScope.callerId())
        return "contact-ledger:${role.length}:$role:$chat"
    }

    private fun owns(data: JSONObject, role: String, chat: String) =
        data.opt("owner") == role && data.opt("source_chat") == chat

    fun read(context: Context, role: String?, chat: String): JSONObject {
        if (role.isNullOrBlank() || chat.isBlank() || role.startsWith("group:") || role.startsWith("unassigned:")) return JSONObject()
        val data = CompanionStore(context).read(key(role, chat))
        check(data.length() == 0 || owns(data, role, chat)) { "联系记录与助手或会话不符" }
        return data
    }

    fun update(context: Context, role: String, chat: String, change: (JSONObject) -> Unit): JSONObject =
        CompanionStore(context).update(key(role, chat)) { data ->
            if (data.length() == 0) data.put("owner", role).put("source_chat", chat)
            check(owns(data, role, chat)) { "联系记录与助手或会话不符" }
            change(data)
            check(owns(data, role, chat)) { "联系记录的归属不能改变" }
        }

    // Only a saved input to this recipient answers their previous contacts.
    // A later reader of reassigned chat history cannot infer the addressee.
    fun userMessageSaved(context: Context, role: String, chat: String, at: Long) {
        if (read(context, role, chat).length() == 0) return
        update(context, role, chat) { data ->
            if (at > data.optLong("last_user_at") && at >= data.optLong("last_contact_at")) {
                data.put("last_user_at", at).put("unanswered", 0).put("quiet_streak", 0)
            }
        }
    }

    /** Older files cannot prove authorship. Keep them intact and separately inspectable
     * by the user. Never introduce their contents into another assistant's prompt. */
    fun legacyForUser(context: Context, chat: String): JSONObject {
        check(AssistantScope.callerId() == null)
        return CompanionStore(context).read("ledger:$chat")
    }
}
