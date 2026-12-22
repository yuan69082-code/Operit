package com.ai.assistance.operit.core.companion

import android.content.Context
import android.os.SystemClock
import com.ai.assistance.operit.data.sync.CloudChatSync
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Host-generated envelope metadata. Never build the notice from a tool's private text. */
internal data class SurpriseNotice(
    val id: String, val stage: String, val label: String, val at: Long, val end: Long = 0L
) {
    val appointment get() = stage == "reserved"
    val key get() = if (appointment) "$id-$at-$end" else "$id-$stage"
}

/** Host binding kept out of plugin input. Being told about an envelope never marks it opened. */
class NoticeDelivery internal constructor(
    internal val role: String, internal val entries: List<SurpriseNotice>, val text: String,
    internal val playIds: List<Long> = emptyList()
)

internal object SurpriseNotices {
    const val PREFIX = "surprise-notice:"
    private const val ARMED = "surprise_pending:"
    private const val MAX_BATCH = 8
    private data class Scan(val version: Long, val until: Long)
    private val scans = ConcurrentHashMap<String, Scan>()
    private val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private fun time(value: Long) = format.format(Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()))

    fun batch(role: String, notes: List<SurpriseNotice>, tools: Boolean): NoticeDelivery? {
        if (notes.isEmpty()) return null
        val selected = notes.take(MAX_BATCH)
        val text = buildString {
            append("\n[本轮新送达的惊喜提醒，来自应用，未代拆]\n")
            for (n in selected) {
                append(n.label)
                if (n.appointment) append(" ").append(time(n.at)).append(" 至 ").append(time(n.end)).append("，开始时揭晓")
                else {
                    if (n.at > 0 && n.stage != "ready") append("，约定时间 ").append(time(n.at))
                    if (tools) append("，信箱 id=").append(n.id)
                }
                append('\n')
            }
            if (selected.any { !it.appointment }) {
                append(if (tools) "在 companion_surprise 用 get 看信封，can_open 时可自行 open，can_contribute 时可参与。"
                    else "当前无法使用信箱工具，请勿声称已拆开。")
            }
            append("提醒只表示送达。自行决定是否拆开、参与或回应，不猜测未揭晓内容。\n")
        }
        return NoticeDelivery(role, selected, text)
    }

    private fun scope(role: String) = "surprise-notice-log:$role"

    private fun authorize(role: String) {
        SubjectStateBoundary.scope(role, "internal-state")
        SubjectStateBoundary.authorize(role, com.ai.assistance.operit.data.preferences.AssistantScope.callerId())
    }

    /** Every persisted letter change (including imports and withdrawals) recalculates the
     * need for dispatch. This flag is local and does not grant the second phone ownership. */
    fun mailboxChanged(context: Context, role: String, data: JSONObject) {
        try {
            val box = SurpriseMailbox(data, SurpriseSide.ASSISTANT, System.currentTimeMillis())
            val pending = box.hasFutureDelivery() || box.notices().isNotEmpty()
            val prefs = CompanionStore(context).preferences
            val wasPending = prefs.getBoolean(ARMED + role, false)
            if (wasPending == pending) return
            if (pending) prefs.edit().putBoolean(ARMED + role, true).apply()
            else prefs.edit().remove(ARMED + role).apply()
            if (InternalStateStore(context).enabled(role) && CloudChatSync.get(context).runsSharedWork(role)) {
                com.ai.assistance.operit.api.chat.AIForegroundService.refreshBackgroundKeepAlive(context)
            }
        } catch (e: Exception) {
            // Storage already committed. Do not report a failed send or delete the attachment.
            AppLogger.w("SurpriseNotices", "Background refresh failed: " + e.javaClass.simpleName)
        }
    }

    fun needsService(context: Context): Boolean {
        val prefs = CompanionStore(context).preferences
        return prefs.all.keys.any { key ->
            key.startsWith(ARMED) && key.removePrefix(ARMED).let { role ->
                prefs.getBoolean("internal_state:$role", false) && CloudChatSync.get(context).runsSharedWork(role)
            }
        }
    }

    fun prepare(context: Context, role: String, now: Long, tools: Boolean): NoticeDelivery? {
        authorize(role)
        val store = CompanionStore(context)
        val box = SurpriseMailbox(store.read("surprises:$role"), SurpriseSide.ASSISTANT, now)
        val mail = box.notices()
        val reservations = try {
            if (CloudChatSync.get(context).runsSharedWork(role)) {
                val upcoming = store.syncLocked(SubjectStateBoundary.scope(role, "internal-state")) {
                    store.syncArchive(role).use { it.upcomingSurprises(now) }
                }
                val seen = if (upcoming.isEmpty()) null else store.read(scope(role)).optJSONObject("seen")
                upcoming.filterNot { seen?.has(it.key) == true }
            } else emptyList()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // An unreadable calendar cannot invalidate an unrelated letter.
            AppLogger.w("SurpriseNotices", "Reservation lookup failed: " + e.javaClass.simpleName)
            emptyList()
        }
        return batch(role, reservations + mail, tools)
    }

    /** Reuse the ordinary host scheduler after inbox, sleep, active calls and calendar slots.
     * A preview never claims a notice. A lost connection gets bounded wake attempts and the
     * next private message can still carry the batch even while those attempts are paused. */
    fun next(context: Context, role: String, chat: String, now: Long): SubjectLife.Work? {
        if (!CloudChatSync.get(context).runsSharedWork(role)) return null
        val key = context.filesDir.absolutePath + ":" + role
        val revision = CompanionStore.privateChanges.get()
        val elapsed = SystemClock.elapsedRealtime()
        val last = scans[key]
        if (last != null && last.version == revision && elapsed < last.until) return null
        if (scans.size > 128) scans.clear()
        scans[key] = Scan(revision, elapsed + 10_000)
        val batch = prepare(context, role, now, tools = false) ?: return null
        if (!PrivateTime(context).canFitNotice(role, now)) return null
        val store = CompanionStore(context)
        val token = UUID.nameUUIDFromBytes(batch.entries.joinToString("|") { it.key }.toByteArray()).toString()
        val dispatch = scope(role)
        return store.syncLocked(dispatch) {
            val saved = store.read(dispatch)
            val attempts = if (token == saved.optString("token")) saved.optInt("attempts") else 0
            if (attempts >= 3) {
                // Nothing else is scheduled. Don't run a foreground service forever
                // solely for mail now waiting for a real conversation.
                if (store.preferences.getBoolean(ARMED + role, false)) {
                    val boxKey = "surprises:$role"
                    store.syncLocked(boxKey) {
                        val box = SurpriseMailbox(store.read(boxKey), SurpriseSide.ASSISTANT, now)
                        if (!box.hasFutureDelivery() && box.notices().take(MAX_BATCH).map { it.key } ==
                            batch.entries.filterNot { it.appointment }.map { it.key }) {
                            store.preferences.edit().remove(ARMED + role).apply()
                        }
                    }
                }
                return@syncLocked null
            }
            if (attempts > 0 && now < saved.optLong("retry_at")) return@syncLocked null
            store.update(dispatch) {
                it.put("token", token).put("attempts", attempts + 1)
                    .put("retry_at", now + if (attempts == 0) 120_000L else 600_000L)
            }
            SubjectLife.Work(role, chat, PREFIX + UUID.randomUUID(),
                "请留意本轮宿主资料中的新惊喜提醒。只按实际送达的信封或预留时间判断，不自动代拆。" +
                    "若已撤回、已处理或本轮没有提醒，不要猜测内容。自行决定发送消息或按本轮格式保持安静。")
        }
    }

    /** Delivery is acknowledged only after the final request retained this specific snapshot
     * and a real model turn finished. A concurrent addition, release or edit has a different key. */
    fun delivered(context: Context, batch: NoticeDelivery) {
        val store = CompanionStore(context)
        val now = System.currentTimeMillis()
        try {
            authorize(batch.role)
            if (batch.playIds.isNotEmpty()) CompanionPlayStore(context).surfaced(batch.role, batch.playIds)
            val calendar = batch.entries.filter { it.appointment }
            if (calendar.isNotEmpty()) store.update(scope(batch.role)) { data ->
                val seen = data.optJSONObject("seen") ?: JSONObject()
                seen.keys().asSequence().toList().filter { seen.optLong(it) <= now }.forEach { seen.remove(it) }
                for (n in calendar) seen.put(n.key, n.at)
                data.put("seen", seen)
            }
            val mail = batch.entries.filterNot { it.appointment }
            if (mail.isNotEmpty()) store.update("surprises:" + batch.role) { data ->
                SurpriseMailbox(data, SurpriseSide.ASSISTANT, now).acknowledge(mail)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            AppLogger.w("SurpriseNotices", "Delivery receipt not saved: " + e.javaClass.simpleName)
        }
    }
}
