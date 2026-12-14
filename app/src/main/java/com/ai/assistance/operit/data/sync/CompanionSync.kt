package com.ai.assistance.operit.data.sync

import android.content.Context
import com.ai.assistance.operit.core.companion.EstablishedWindowReceipt
import com.ai.assistance.operit.util.AppLogger
import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Runs in its own child of the saved connection. Never acquire the chat send mutex here. */
internal class CompanionSync(private val context: Context, saved: JSONObject, private val client: CompanionWire) : Closeable {
    private val role = saved.getString("role")
    private val device = saved.getString("device")
    private val first = saved.getBoolean("first")
    private val subject = saved.getString("subject")
    private val ledger = CompanionLedger(context, role, subject)
    private val files = CompanionFiles(context, client, role)
    private val sources = listOf(StudySource(context, role), SubjectSource(context, role, "calendar"),
        SubjectSource(context, role, "state"), DailySource(context, role))
    private var legacy: LegacySource? = null
    private val scans = mutableMapOf<String, Scan>()
    private val clean = mutableMapOf<String, Long>()
    private class Scan(val generation: Long, val keys: List<String>, var index: Int = 0)

    suspend fun tick(report: (String,String) -> Unit): Int {
        for (domain in listOf("calendar", "study", "daily", "state", "legacy")) {
            try {
                val source = if (domain == "legacy") {
                    val profile = LegacySource.profile(context, role)
                    if (profile == null) {
                        report(domain, "private_only")
                        continue
                    }
                    // A profile switch is not a deletion of all notes in the previous profile.
                    val prefs = context.getSharedPreferences("companion_cloud_binding", Context.MODE_PRIVATE)
                    val key = signature("$subject\u0000$role")
                    if (!prefs.contains(key)) check(prefs.edit().putString(key, profile).commit())
                    if (profile != prefs.getString(key, null)) {
                        report(domain, "profile_changed")
                        continue
                    }
                    legacy ?: LegacySource(context, profile).also { legacy = it }
                } else sources.single { it.domain == domain }
                val complete = exchange(source)
                val result = when {
                    !complete -> "more"
                    domain != "daily" -> "ok"
                    source.read("route") == null -> "unconfigured"
                    com.ai.assistance.operit.core.memory.DailyMemoryCloud(context).status(role)
                        .optString("state") in setOf("local","connecting","waiting") -> "memory_waiting"
                    else -> "ok"
                }
                report(domain, result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                val code = syncFailureCode(error)
                AppLogger.w("CompanionSync", "$domain $code")
                report(domain, code)
            }
        }
        return ledger.copies()
    }

    private suspend fun request(d: String, rows: JSONArray = JSONArray(), finish: Boolean = false) =
        client.post("/v1/companion", JSONObject().put("device", device).put("domain", d)
            .put("after", ledger.cursor(d)).put("finish", finish).put("rows", rows))

    private suspend fun receive(source: CompanionSource, record: JSONObject) {
        val d = source.domain
        val key = record.getString("key")
        val revision = record.getLong("revision")
        val head = ledger.head(d,key)
        if (head.revision >= revision) return
        val packet = record.optJSONObject("value")
        require(packet != null || (d == "legacy" && record.isNull("value")))
        if (ledger.acknowledged(d,key,revision,packet,checkWire = true)) return
        val remote = packet?.let { files.decode(d,it) }
        // Previously published clients sent a different observation time on every read.
        // Compare the same representation on both sides before detecting conflicts.
        if (d == "state" && key == "internal-state") EstablishedWindowReceipt.projectForSync(requireNotNull(remote))
        val local = source.read(key)
        val expected = local?.toString()
        // A phone predating the switch can echo just the hour. Keep the already synced
        // choice without bouncing the missing field between versions on every poll.
        if (d == "daily" && key == "route" && remote != null && !remote.has("pool") && signature(expected) == head.hash)
            local?.optJSONObject("pool")?.let { remote.put("pool", it) }
        val remoteText = remote?.toString()
        val decision = if (signature(expected) == head.hash)
            CompanionMerge.Result(remote,false)
        else CompanionMerge.merge(key,ledger.ancestor(key,head),local,remote)
        if (decision.preserve) ledger.preserve(d,key,expected)
        // Recheck the local snapshot under its native file/SQL/ObjectBox lock, after all downloads.
        if (decision.value?.toString() != expected || key.startsWith("book:") && d == "study")
            source.apply(key,expected,decision.value)
        ledger.received(d,key,revision,remoteText)
        clean.remove(d)
    }

    internal suspend fun exchange(source: CompanionSource): Boolean {
        val d = source.domain
        val page = request(d)
        val records = page.getJSONArray("records")
        for (i in 0 until records.length()) {
            currentCoroutineContext().ensureActive()
            val record = records.getJSONObject(i)
            receive(source,record)
            ledger.advance(d,record.getLong("revision"))
        }
        if (page.getBoolean("more")) return false
        val ready = page.getBoolean("ready")
        val generation = source.generation()
        if (ready && clean[d] == generation && d !in scans) return true
        val scan = scans.getOrPut(d) {
            val keys = source.keys()
            Scan(generation, if (d == "legacy") (keys + ledger.live(d)).distinct() else keys)
        }
        val rows = JSONArray()
        var size = 0
        var next = scan.index
        while (next < scan.keys.size && rows.length() < 100 && size < 1024 * 1024) {
            currentCoroutineContext().ensureActive()
            val key = scan.keys[next++]
            val head = ledger.head(d,key)
            if (d == "study" && key.startsWith("chapter:") && head.revision > 0) continue
            val local = source.read(key)
            if (local == null && d != "legacy") continue
            val text = local?.toString()
            if (signature(text) == head.hash) continue
            if (d == "study" && key.startsWith("book:")) {
                // A writer might have added a new chapter between listing versions and reading this book.
                // Send the manifest on the next pass after every body has its own durable cloud revision.
                val book = requireNotNull(local)
                if (!(source as StudySource).committed(book) { ledger.head(d,it).revision > 0 }) {
                    next--
                    if (rows.length() == 0) scans.remove(d)
                    break
                }
            }
            val packet = text?.let { files.encode(d,it) }
            val row = JSONObject().put("key",key).put("base",head.revision).put("value",packet ?: JSONObject.NULL)
            size += row.toString().toByteArray().size
            ledger.stage(d,key,text,packet)
            rows.put(row)
        }
        if (rows.length() > 0) {
            val accepted = request(d,rows).getJSONArray("accepted")
            for (i in 0 until accepted.length()) {
                val ack = accepted.getJSONObject(i)
                check(ledger.acknowledged(d,ack.getString("key"),ack.getLong("revision")))
            }
            if (accepted.length() != rows.length()) {
                scans.remove(d)
                source.rescan()
                clean.remove(d)
                return false
            }
        }
        scan.index = next
        if (next < scan.keys.size) return false
        scans.remove(d)
        if (!ready && first) check(request(d,finish = true).getBoolean("ready"))
        clean[d] = scan.generation
        return scan.generation == source.generation()
    }

    override fun close() {
        legacy?.close()
        sources.forEach { it.close() }
        ledger.close()
    }
}
