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
    private val pair = ReplicaPair(context, subject, role, first)
    private val additional = mutableMapOf<String, CompanionSource>()
    private fun replica(domain: String) = additional.getOrPut(domain) {
        when (domain) {
            "work" -> WorkReplica(context, role, first)
            "private" -> PrivateReplica(context, role, client, first)
            "mind" -> MindReplica(context, role, first)
            "calls" -> CallReplica(context, role, client)
            "wallet" -> WalletReplica(context)
            "diagnostics" -> DiagnosticsReplica(context, role)
            "settings" -> SettingsReplica(context, role)
            else -> error("unknown_replica")
        }
    }
    private val sources = listOf(StudySource(context, role, pair), SubjectSource(context, role, "calendar", first),
        SubjectSource(context, role, "state"), DailySource(context, role))
    private var legacy: LegacySource? = null
    private val scans = mutableMapOf<String, Scan>()
    private val clean = mutableMapOf<String, Long>()
    private class Scan(val generation: Long, val keys: List<String>, var index: Int = 0)

    suspend fun tick(report: (String,String) -> Unit): Int {
        var dailyPending: String? = "more"
        for (domain in listOf("calendar", "study", "daily", "state", "legacy") + ReplicaKeys.domains) {
            try {
                val source = if (domain in ReplicaKeys.domains) {
                    if (!pair.ready) {
                        report(domain, "wait_peer")
                        continue
                    }
                    if (dailyPending != null) {
                        report(domain, dailyPending)
                        continue
                    }
                    replica(domain)
                } else if (domain == "legacy") {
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
                if (domain == "daily" && complete) dailyPending = null
                val result = when {
                    !complete -> "more"
                    source is SettingsReplica && source.hasPending() -> "model_pending"
                    domain != "daily" -> "ok"
                    source.read("route") == null -> "unconfigured"
                    com.ai.assistance.operit.core.memory.DailyMemoryCloud(context).status(role)
                        .optString("state") in setOf("local","connecting","waiting") -> "memory_waiting"
                    else -> "ok"
                }
                report(domain, result)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                // All modules share this TLS endpoint. End this pass on a failed
                // handshake and let the service reconnect once on its normal timer.
                if (error is javax.net.ssl.SSLHandshakeException) throw error
                val code = syncFailureCode(error)
                // A failed daily pull is not pagination. Reporting "more" here used
                // to force every dependent replica onto the fast 1.5 second poll.
                if (domain == "daily") dailyPending = code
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
        val decoded = packet?.let { files.decode(d, it) }
        val remote = decoded?.let { source.unpack(key, it) }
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
        // A restored peer can replay a withdrawn envelope or a retired seal. Even when
        // the local snapshot is clean, its irreversible receipts still participate.
        val irreversible = d == "private" && (key.startsWith("mail:") || key.startsWith("sealed:")) ||
            d == "study" && key.startsWith("book:")
        val cleanSnapshot = signature(expected) == head.hash
        // A larger transport revision can carry a restored, older text even on a clean device.
        val decision = (if (d == "legacy") LegacyYearMerge.decide(key, local, remote, head.hash, head.revision) else null)
            ?: if (!irreversible && cleanSnapshot) CompanionMerge.Result(remote, false)
            else source.merge(key, if (cleanSnapshot) local else ledger.ancestor(key, head), local, remote)
        if (decision.preserve) ledger.preserve(d,key,expected)
        // Recheck the local snapshot under its native file/SQL/ObjectBox lock, after all downloads.
        val hasMailFiles = d == "private" && key.startsWith("mail:") &&
            requireNotNull(decoded).getJSONObject("media").length() > 0
        // Recheck matching receipts after restoring an old local article or diary.
        // A changed annotation switch must never shadow a peer's removal receipts.
        if (key == "settings" && d == "study" && source is StudySource)
            remote?.optJSONArray("room_removals_v1")?.let(source::receiveRemovals)
        if (decision.value?.toString() != expected || hasMailFiles || key.startsWith("book:") && d == "study")
            source.applyIncoming(key, expected, decision.value, decoded)
        ledger.received(d,key,revision,remoteText)
        if (decision.value?.toString() != remoteText || (d == "study" && key == "settings")) {
            source.rescan()
            scans.remove(d)
        }
        clean.remove(d)
    }

    internal suspend fun exchange(source: CompanionSource): Boolean {
        val d = source.domain
        val extension = d in ReplicaKeys.domains
        val ready = if (extension) {
            // A failed file download in one collection never advances its receipt
            // or holds up unrelated collections. Discard only after durable apply.
            var count = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val record = ledger.next(d) ?: break
                if (count++ >= 80) return false
                receive(source,record)
                ledger.consumed(d,record.getLong("revision"))
            }
            true
        } else {
            val page = request(d)
            val records = page.getJSONArray("records")
            for (i in 0 until records.length()) {
                currentCoroutineContext().ensureActive()
                val record = records.getJSONObject(i)
                val revision = record.getLong("revision")
                val nested = if (d == "daily") ReplicaKeys.split(record.getString("key")) else null
                if (nested != null) ledger.enqueue(nested.first, nested.second, revision, record.getJSONObject("value"))
                else receive(source,record)
                ledger.advance(d,revision)
            }
            if (page.getBoolean("more")) return false
            page.getBoolean("ready")
        }
        if (source is SettingsReplica) source.retryPending()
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
            val packet = text?.let {
                files.encode(d, if (extension) source.pack(key, JSONObject(it)).toString() else it)
            }
            val wireKey = if (extension) ReplicaKeys.key(d,key) else key
            val row = JSONObject().put("key",wireKey).put("base",head.revision).put("value",packet ?: JSONObject.NULL)
            size += row.toString().toByteArray().size
            ledger.stage(d,key,text,packet)
            rows.put(row)
        }
        if (rows.length() > 0) {
            val accepted = request(if (extension) "daily" else d, rows).getJSONArray("accepted")
            for (i in 0 until accepted.length()) {
                val ack = accepted.getJSONObject(i)
                val wireKey = ack.getString("key")
                val key = if (extension) requireNotNull(ReplicaKeys.split(wireKey)).also { check(it.first == d) }.second else wireKey
                check(ledger.acknowledged(d,key,ack.getLong("revision")))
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
        additional.values.forEach { it.close() }
        ledger.close()
    }
}
