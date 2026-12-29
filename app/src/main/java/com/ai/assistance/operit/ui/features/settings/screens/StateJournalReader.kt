package com.ai.assistance.operit.ui.features.settings.screens

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.core.companion.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The ordinary episode directory is sorted by id. Read a bounded batch of actual
 * revisions and the last saved episode per displayed category, never the whole archive. */
private suspend fun readJournal(context: Context, role: String, identity: Boolean, selected: String?): StateJournal {
    val chat = journalWindowForRead(selected, AssistantWindowRouter.chat(context, role))
    val store = InternalStateStore(context)
    require(!store.requireRecipient(role, chat))
    val data = store.snapshot(role, chat, persist = false)
    val archive = CompanionStore(context)
    val scope = SubjectStateBoundary.scope(role, "internal-state")
    fun projected(row: JSONObject): JSONObject? = if (journalProjectedForRole(role, row) && journalVisibleRow(role, chat, row))
        PrivateStateView.project(row).takeIf { journalProjectedForRole(role, it) } else null
    val records = InnerRows(data, false)
    if (identity) {
        val pending = InnerRows(data, true)
        val recent = InternalStateEngine.rows(data, "inner_history").asReversed()
        val history = recent.take(8).toMutableList()
        if (history.size < 8) history += archive.archivedInnerHistory(scope, 0,
            recent.map { it.getString("id") }.toSet()).take(8 - history.size)
        return StateJournal(
            identity = true,
            adopted = records.page(0, parent = "identity").mapNotNull { projected(it)?.let { row -> journalIdentity(row, false) } },
            proposals = pending.page(0).mapNotNull { projected(it)?.let { row -> journalIdentity(row, true) } },
            moreAdopted = records.count("identity") > 8,
            moreProposals = pending.count() > 8,
            changes = journalTimeline(history.mapNotNull { change ->
                if (listOfNotNull(change.optJSONObject("before"), change.optJSONObject("after"))
                        .any { !journalProjectedForRole(role, it) || !journalVisibleRow(role, chat, it) }) null
                else projected(change)?.let(::journalTransition)
            }),
        ).also { check(AssistantWindowRouter.chat(context, role) == chat) }
    }

    val now = System.currentTimeMillis()
    val drives = jsonRows(InnerFoundations.page(data, "drive", 0, now).getJSONArray("items"))
    val hidden = drives.filter { it.optBoolean("subject_private_material") }.map { it.getString("id") }.toSet()
    val personal = records.familyPage("emotion", 0).mapNotNull(::projected)
        .filter { it.getJSONObject("content").optString("status") == "active" }
        .associate { it.getString("id") to it.getJSONObject("content").getString("kind") }
    val categories = InnerFoundations.kinds.filter { it.family == "emotion" }.associate { it.id to it.name } + personal
    val missingId = "foundation:sentiment:missing"
    // Use the same role lock as ordinary archive reads. No activity or migration is started.
    val (recent, latest) = archive.syncLocked(scope) {
        archive.syncArchive(role).use { source ->
            source.page("category_versions", 0, 20, emptySet()).filter {
                it.optString("storage_kind") in setOf("episode", "foundation_change", "inner_record")
            } to (categories.keys + missingId).mapNotNull { source.latestCategoryRow("episode", it) }
        }
    }
    val paused = !store.enabled(role)
    val changes = recent.mapNotNull { raw ->
        val row = projected(if (raw.optString("storage_kind") == "inner_record") raw.getJSONObject("value") else raw)
            ?: return@mapNotNull null
        when (raw.getString("storage_kind")) {
            "episode" -> {
                val category = row.getString("parent")
                val name = InnerFoundations.find(category)?.name ?: personal[category]
                    ?: innerFamilyNames[row.optString("category_family")] ?: "一件心事"
                journalEpisode(row, name, history = true)
            }
            "foundation_change" -> {
                if (row.getString("id") in hidden) return@mapNotNull null
                journalChange(row, InnerFoundations.find(row.getString("id"))?.name ?: "基础状态")
            }
            else -> journalAdoption(row)
        }
    }
    val heads = latest.mapNotNull { row ->
        if (!journalProjectedForRole(role, row)) return@mapNotNull null
        projected(if (paused) row else CategoryEvents.timeView(data, row, now))
    }
    return StateJournal(
        drives = drives.filterNot { it.getString("id") in hidden }.map { journalDrive(PrivateStateView.project(it)) },
        moods = heads.sortedByDescending { it.optLong("at") }.mapNotNull { row ->
            categories[row.getString("parent")]?.let { journalEpisode(row, it) }
        },
        missing = heads.firstOrNull { it.optString("parent") == missingId }?.let { journalEpisode(it, "思念") },
        changes = journalTimeline(changes),
        paused = paused,
    ).also { check(AssistantWindowRouter.chat(context, role) == chat) }
}

@Composable
internal fun rememberJournalWindow(role: String): String? {
    val context = LocalContext.current.applicationContext
    val preferences = remember(context) { CompanionStore(context).preferences }
    var chat by remember(context, role) { mutableStateOf(AssistantWindowRouter.chat(context, role)) }
    DisposableEffect(preferences, role) {
        // Listen to the selected destination only. Changing recent-window order or
        // saving a setting must not invalidate a visible form or start a new read.
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "assistant_window:$role") chat = AssistantWindowRouter.chat(context, role)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        chat = AssistantWindowRouter.chat(context, role)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return chat
}

@Composable
internal fun StateJournalPanel(role: String, identity: Boolean, revision: Int) {
    val selected = rememberJournalWindow(role)
    key(role, selected, identity) { StateJournalReadout(role, identity, revision, selected) }
}

@Composable
private fun StateJournalReadout(role: String, identity: Boolean, revision: Int, selected: String?) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var state by remember(role, identity, revision, refresh) { mutableStateOf<StateJournal?>(null) }
    var error by remember(role, identity, revision, refresh) { mutableStateOf(false) }
    var opened by remember(role, identity, revision, refresh) { mutableStateOf<StateJournalEntry?>(null) }
    var evidence by remember(role, identity, revision, refresh) { mutableStateOf<StateJournalEntry?>(null) }
    LaunchedEffect(role, identity, revision, refresh) {
        try { state = withContext(Dispatchers.IO) { readJournal(context, role, identity, selected) } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = true }
    }
    val page = state
    when {
        error -> Text("暂时读不到这位助手的记录，请检查私聊窗口后重试。", color = MaterialTheme.colorScheme.error)
        page == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        else -> StateJournalBoard(page, onOpen = { opened = it }, onSource = { evidence = it })
    }
    if (page != null || error) TextButton(onClick = { refresh++ }) {
        Text(if (error) "重新读取" else "刷新这页")
    }
    opened?.let { entry ->
        PrivateRecordDialog(role, entry.kind, entry.row, entry.history) { opened = null }
    }
    evidence?.let { entry -> StateJournalSourceDialog(role, entry) { evidence = null } }
}
