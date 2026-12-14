package com.ai.assistance.operit.core.companion.games

import android.content.Context
import com.ai.assistance.operit.core.companion.InternalStateStore
import com.ai.assistance.operit.core.memory.DailyMemoryStore
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.data.sync.CloudChatSync
import com.ai.assistance.operit.data.sync.SyncHttpError
import com.ai.assistance.operit.util.AppLogger
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal class GameHouse(context: Context) {
    companion object {
        val catalog = GameRound.catalog
        fun category(kind: String) = GameRound.sections.entries.first { kind in it.value }.key
        private val updates = MutableStateFlow(0L)
        val revision = updates.asStateFlow()
        private val locks = ConcurrentHashMap<String,Mutex>()
        private val thinking = ConcurrentHashMap<String,Long>()
        private val failures = ConcurrentHashMap<String,Pair<Long,String>>()
        @Synchronized private fun changed() { updates.value += 1 }
    }
    private val app = context.applicationContext
    private val db get() = GameLedger.get(app)
    private val cloud get() = CloudChatSync.get(app)
    private inner class Table(val role: String, val subject: String?) {
        val scope = JSONArray().put(role).put(subject ?: JSONObject.NULL).toString()
        val lock = locks.computeIfAbsent(scope) { Mutex() }
        fun state() = db.current(scope)
        suspend fun request(action: String, after: Long, packet: JSONObject? = null, claim: String? = null): JSONObject {
            try {
                return cloud.gameRequest(role,requireNotNull(subject),JSONObject().put("action",action)
                    .put("after",after).put("packet",packet).put("claim",claim))
            } catch (e: SyncHttpError) {
                throw IllegalStateException(when (e.code) {
                    "game_changed" -> "另一台手机已更新对局，请先同步后核对这一步。"
                    "not_found" -> "双机同步服务需要升级后才能对局。"
                    else -> "对局同步未确认，请核对最新记录。" + e.code
                },e)
            }
        }
        fun append(packets: JSONArray) {
            if (packets.length() == 0) return
            db.append(scope,packets)
            failures.remove(scope)
            changed()
        }
        suspend fun pull() {
            if (subject == null) return
            do {
                val response = request("pull",state().getLong("revision"))
                val packets = response.getJSONArray("packets")
                require(!response.getBoolean("more") || packets.length() > 0)
                append(packets)
            } while (response.getBoolean("more"))
        }
        suspend fun save(packet: JSONObject, claim: String? = null) {
            val seq = packet.getJSONObject("state").getLong("revision")
            require(seq == state().getLong("revision")+1) { "对局已有新进度，请核对后继续" }
            if (subject != null) {
                val ack = request("commit",seq-1,packet,claim)
                check(ack.getBoolean("saved") && ack.getLong("revision") == seq)
            }
            append(JSONArray().put(packet))
            deliver()
        }
        // Delivery has its own durable cursor. Failure here must never cause a
        // successful move to be issued twice. No private commands enter memory.
        fun deliver() {
            repeat(8) {
                val seq = db.nextExperience(scope) ?: return
                try {
                    val s = db.snapshot(scope,seq)
                    val chat = s.getString("origin")
                    val id = "game:" + s.getString("id") + ":result"
                    val text = "双人游戏屋 · " + s.getString("title") + "，" + s.getInt("step") +
                        " 步，" + s.getString("result") + "。对局编号 " + s.getString("id") + "，按需查阅双方公开记录。"
                    InternalStateStore(app).event(role,chat,id,"assistant_action",text,author=role)
                    val memory = DailyMemoryStore(app)
                    if (memory.enabled(role) && memory.poolEnabled(role)) memory.putSource(role,JSONObject().put("id",id).put("chat",chat)
                        .put("message",0L).put("generation",1L).put("variant",0).put("author","game_result")
                        .put("at",s.getLong("at")).put("start",0).put("text",text))
                    db.acknowledged(scope,seq)
                } catch (e: Exception) {
                    AppLogger.w("GameHouse","Game result delivery pending: " + e.javaClass.simpleName)
                    return
                }
            }
        }
        fun render(s: JSONObject, seat: Int): JSONObject {
            val seq = s.getLong("revision")
            val events = db.records(scope,s.getString("id"),seat,0,"",seq,if (seat == 1) 10 else 24,true).getJSONArray("rows")
            return GameRound.view(s,seat,events).put("busy",thinking[scope] == seq)
                .put("error",failures[scope]?.takeIf { it.first == seq }?.second.orEmpty())
        }
        fun transition(state: JSONObject, chat: String, actor: Int, action: String, value: String,
                       say: String = "", minutes: Int? = null): JSONObject {
            val packet = GameRound.transition(state,actor,action,value,say,minutes,System.currentTimeMillis()) { db.snapshot(scope,it) }
            if (action == "invite" || action == "again") packet.getJSONObject("state").put("origin",chat)
            return packet
        }
    }

    private suspend fun table(role: String): Table {
        require(role.isNotBlank())
        return Table(role,cloud.memoryBinding(role)?.getString("subject"))
    }
    private suspend fun privateTable(role: String, chat: String): Table {
        val meta = ChatHistoryManager.getInstance(app).getChatMetadata(chat)
        require(meta != null && meta.characterCardId == role && meta.characterGroupId.isNullOrBlank()) { "请从本人的私聊进入游戏屋" }
        return table(role)
    }
    suspend fun synchronize(role: String) = withContext(Dispatchers.IO) {
        val t = table(role)
        t.lock.withLock { t.pull(); t.deliver() }
    }
    /** One replaceable reference in normal private chat. No board, hands or
     * conversation log is appended to chat history as moves accumulate. */
    suspend fun hint(role: String): String {
        val t = table(role)
        val s = t.state()
        val status = s.getString("status")
        if (status == "idle") return ""
        return "双人游戏屋 · " + s.getString("title") + " · " + status + " · 第" +
            s.getInt("step") + "步 " + s.getString("result") +
            "。需要时用 companion_play game_status 查公开局面，game_history 查原话和步数。"
    }

    suspend fun tool(role: String, chat: String, action: String, id: String?, details: JSONObject, offset: Int): JSONObject =
        withContext(Dispatchers.IO) {
            val t = privateTable(role,chat)
            val current = t.state()
            when (action) {
                "game_catalog" -> JSONObject(catalog)
                "game_archives" -> db.archives(t.scope,offset)
                "game_history" -> db.records(t.scope,id ?: current.getString("id"),-1,offset,details.optString("query"),limit=5)
                "game_replay" -> {
                    val s = db.snapshot(t.scope,details.getLong("seq"))
                    require(s.getString("id") == (id ?: current.getString("id"))) { "事件不属于这局" }
                    GameRound.publicView(s)
                }
                "game_status" -> GameRound.publicView(current)
                "game_action" -> t.lock.withLock {
                    val s = t.state()
                    val cmd = details.getString("action")
                    require(cmd in setOf("invite","again","accept","decline","cancel","move","say","minutes","pause",
                        "resume","resign","undo","approve","reject","draw","agreeDraw","denyDraw"))
                    require(s.getLong("revision") == details.getLong("revision")) { "已有新进度，请用 game_status 核对" }
                    require(cmd != "move" || s.getString("kind") in GameRound.sections.getValue("棋类")) { "请从局内私密视角行动" }
                    val value = details.optString("value")
                    val minutes = if (cmd == "minutes") value.toIntOrNull() else null
                    val packet = t.transition(s,chat,1,cmd,value,details.optString("say"),minutes)
                    t.save(packet)
                    val saved = packet.getJSONObject("state")
                    JSONObject().put("saved",true).put("id",saved.getString("id")).put("revision",saved.getLong("revision"))
                        .put("status",saved.getString("status")).put("result",saved.getString("result"))
                }
                else -> error("未知游戏屋操作")
            }
        }
    suspend fun view(role: String, chat: String) = withContext(Dispatchers.IO) {
        val t = privateTable(role,chat)
        t.render(t.state(),0)
    }
    suspend fun archives(role: String, offset: Int) = withContext(Dispatchers.IO) { db.archives(table(role).scope,offset) }
    suspend fun history(role: String, id: String, offset: Int, query: String) = withContext(Dispatchers.IO) {
        db.records(table(role).scope,id,0,offset,query)
    }
    suspend fun replay(role: String, id: String, seq: Int) = withContext(Dispatchers.IO) {
        val t = table(role)
        val s = db.snapshot(t.scope,seq.toLong())
        require(s.getString("id") == id) { "事件不在这局内" }
        t.render(s,0)
    }
    suspend fun act(role: String, chat: String, action: String, value: String, revision: Long) = withContext(Dispatchers.IO) {
        val t = privateTable(role,chat)
        t.lock.withLock {
            val state = t.state()
            require(state.getLong("revision") == revision) { "对局已更新，请查看最新进度" }
            if (action == "retry") {
                t.pull()
                failures.remove(t.scope)
                changed()
            } else {
                require(action != "none")
                val minutes = if (action == "minutes") value.toIntOrNull() else null
                t.save(t.transition(state,chat,0,action,value,minutes=minutes))
            }
            t.render(t.state(),0)
        }
    }

    /** Only the visible game page owns this coroutine. Canceling the page
     * cancels the in-flight response, without losing a committed invitation. */
    suspend fun observe(role: String, chat: String) = withContext(Dispatchers.IO) {
        val t = privateTable(role,chat)
        t.lock.withLock { t.pull(); t.deliver() }
        var lastRefresh = System.currentTimeMillis()
        while (isActive) {
            val now = System.currentTimeMillis()
            if (t.subject != null && now - lastRefresh >= 5000L) {
                t.lock.withLock { t.pull() }
                lastRefresh = now
            }
            val state = t.state()
            val trigger = GameRound.due(state,now)
            val seq = state.getLong("revision")
            if (trigger.isNotEmpty() && failures[t.scope]?.first != seq && thinking.putIfAbsent(t.scope,seq) == null) {
                try {
                    val claim = UUID.randomUUID().toString()
                    if (t.subject == null || t.request("claim",seq,claim=claim).getBoolean("claimed")) {
                        changed()
                        try {
                            respond(t,chat,state,trigger,claim)
                        } finally {
                            // Do not strand the other phone for a full claim TTL on navigation.
                            if (t.subject != null && seq == t.state().getLong("revision")) {
                                withContext(NonCancellable) {
                                    try { withTimeoutOrNull(3000L) { t.request("release",seq,claim=claim) } }
                                    catch (e: Exception) { AppLogger.w("GameHouse","Game claim release: " + e.javaClass.simpleName) }
                                }
                            }
                        }
                    } else delay(3000L)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) {
                    if (seq == t.state().getLong("revision")) {
                        failures[t.scope] = seq to (e.message?.take(240) ?: "助手回合中断，局面已保留")
                    }
                } finally { thinking.remove(t.scope,seq); changed() }
            }
            delay(1000L)
        }
    }

    private suspend fun respond(t: Table, chat: String, s: JSONObject, trigger: String, claim: String) {
        val seq = s.getLong("revision")
        val input = t.render(s,1).put("trigger",trigger)
        val subject = GameSubject(app)
        var lookedUp = false
        var corrected = false
        while (true) {
            if (seq != t.state().getLong("revision")) return
            val answer = subject.respond(t.role,chat,input)
            currentCoroutineContext().ensureActive()
            val action = answer.getString("action")
            val value = answer.optString("value")
            if (action == "lookup") {
                require(!lookedUp)
                lookedUp = true
                input.put("trigger","lookup").put("lookupResults",
                    db.records(t.scope,s.getString("id"),1,0,value,seq,6).getJSONArray("rows"))
                continue
            }
            if (trigger == "idle") require(action == "none" || action == "pause") { "等待对方时不可代下" }
            val packet = try {
                t.transition(s,chat,1,action,value,answer.optString("say"),
                    if (answer.has("minutes")) answer.getInt("minutes") else null)
            } catch (e: IllegalArgumentException) {
                if (corrected || action != "move") throw e
                corrected = true
                input.put("trigger","correction").put("previousError","上一步未执行。"+e.message?.take(150))
                continue
            }
            t.lock.withLock {
                if (seq != t.state().getLong("revision")) return
                currentCoroutineContext().ensureActive()
                t.save(packet,claim)
            }
            return
        }
    }
}
