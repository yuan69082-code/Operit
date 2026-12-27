@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.ai.assistance.operit.ui.features.settings.screens

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.ActivityNotes
import com.ai.assistance.operit.core.companion.DREAM_ARCHIVE_PAGE_SIZE
import com.ai.assistance.operit.core.companion.DreamArchive
import com.ai.assistance.operit.core.companion.DreamArchiveBrowse
import com.ai.assistance.operit.core.companion.DreamContinuation
import com.ai.assistance.operit.core.companion.PrivateStateView
import com.ai.assistance.operit.core.companion.SubjectLife
import com.ai.assistance.operit.ui.components.VioDatePill
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val DREAM_SEGMENTS_PER_PAGE = 20

internal class DreamDetailRead(
    val record: JSONObject? = null,
    val error: String? = null,
    val loading: Boolean = true,
) {
    fun start() = DreamDetailRead(record)

    // A result belongs to the exact read that was current when it started.
    fun complete(request: DreamDetailRead, result: Result<JSONObject?>): DreamDetailRead {
        if (this !== request) return this
        return result.fold(
            onSuccess = { loaded ->
                if (loaded == null) DreamDetailRead(error = "这条梦境记录已不可用。", loading = false)
                else DreamDetailRead(record = loaded, loading = false)
            },
            onFailure = { DreamDetailRead(record, "暂时无法读取这条梦境。", loading = false) },
        )
    }
}

private data class DreamEntry(val row: JSONObject, val day: LocalDate?) {
    val kind: String get() = row.getString("kind")
    val id: String get() = row.getString("id")
    val title: String get() = row.getJSONObject("content").getString("title")
}

private data class DreamPage(
    val browse: DreamArchiveBrowse,
    val offset: Int,
    val nextOffset: Int?,
    val entries: List<DreamEntry>,
)

private data class OpenDream(val page: DreamPage, val index: Int) {
    val entry: DreamEntry get() = page.entries[index]
}

private suspend fun readDreamPage(context: Context, browse: DreamArchiveBrowse, offset: Int, zone: ZoneId): DreamPage =
    withContext(Dispatchers.IO) {
        val result = DreamArchive(context).userBrowsePage(browse, offset)
        val entries = jsonRows(result.getJSONArray("items")).map { row ->
            DreamEntry(row, row.getLong("at").takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() })
        }
        DreamPage(browse, offset, (result.opt("next_offset") as? Number)?.toInt(), entries)
    }

@Composable
internal fun DreamArchivePanel(role: String) {
    PrivateFold("完整梦境 · 档案") { key(role) { DreamArchiveList(role) } }
}

@Composable
private fun DreamArchiveList(role: String) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    val scope = rememberCoroutineScope()
    var browse by remember(role) { mutableStateOf<DreamArchiveBrowse?>(null) }
    var offset by remember(role) { mutableIntStateOf(0) }
    var refresh by remember(role) { mutableIntStateOf(0) }
    var page by remember(role, offset) { mutableStateOf<DreamPage?>(null) }
    var error by remember(role, offset) { mutableStateOf(false) }
    var loading by remember(role, offset) { mutableStateOf(true) }
    var open by remember(role) { mutableStateOf<OpenDream?>(null) }
    var openingAdjacent by remember(role) { mutableStateOf(false) }
    var adjacentError by remember(role) { mutableStateOf("") }
    LaunchedEffect(role, offset, refresh) {
        error = false
        loading = true
        try {
            val snapshot = browse ?: withContext(Dispatchers.IO) { DreamArchive(context).openUserBrowse(role) }
                .also { browse = it }
            page = readDreamPage(context, snapshot, offset, zone)
            error = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = true
        } finally {
            loading = false
        }
    }
    Text("查看已留存的梦境。刷新可看后来新增的梦。", style = MaterialTheme.typography.bodySmall)
    if (error) Text("暂时无法读取梦境档案。", color = MaterialTheme.colorScheme.error)
    val shown = page
    when {
        loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
        shown != null && shown.entries.isEmpty() && !error -> Text(
            if (offset == 0 && shown.nextOffset == null) "还没有已留存的梦境。" else "这一页没有可读取的梦境记录。"
        )
    }
    if (shown != null) shown.entries.forEachIndexed { index, entry ->
        if (index == 0 || entry.day != shown.entries[index - 1].day) {
            VioDatePill(entry.day?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) ?: "日期未留存")
        }
        key(entry.kind, entry.id) {
            OutlinedCard(
                onClick = {
                    adjacentError = ""
                    open = OpenDream(shown, index)
                },
                enabled = !loading,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(entry.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    DreamArchiveMetadata(entry.row, zone, includeDate = false)
                }
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(enabled = !loading && offset > 0, onClick = { offset = (offset - DREAM_ARCHIVE_PAGE_SIZE).coerceAtLeast(0) }) { Text("上一页") }
        TextButton(enabled = !loading && shown?.nextOffset != null,
            onClick = { shown?.nextOffset?.let { offset = it } }) { Text("下一页") }
        TextButton(enabled = !loading, onClick = {
            if (!error) {
                browse = null
                offset = 0
                page = null
            }
            refresh++
        }) { Text(if (error) "重新读取" else "刷新") }
    }

    open?.let { selection ->
        fun adjacent(direction: Int) {
            if (openingAdjacent) return
            adjacentError = ""
            val adjacentIndex = selection.index + direction
            if (adjacentIndex in selection.page.entries.indices) {
                open = selection.copy(index = adjacentIndex)
                return
            }
            fun jumpFrom(page: DreamPage): Int? = if (direction < 0) {
                (page.offset - DREAM_ARCHIVE_PAGE_SIZE).takeIf { it >= 0 }
            } else page.nextOffset
            val firstOffset = jumpFrom(selection.page) ?: return
            openingAdjacent = true
            scope.launch {
                try {
                    var nextOffset: Int? = firstOffset
                    while (nextOffset != null) {
                        val target = readDreamPage(context, selection.page.browse, nextOffset, zone)
                        if (open !== selection) return@launch
                        if (target.entries.isNotEmpty()) {
                            open = OpenDream(target, if (direction < 0) target.entries.lastIndex else 0)
                            return@launch
                        }
                        nextOffset = jumpFrom(target)
                    }
                    if (open === selection) adjacentError = "没有读取到相邻篇，当前梦境仍可查看。"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (open === selection) adjacentError = "暂时无法打开相邻篇。"
                } finally {
                    openingAdjacent = false
                }
            }
        }
        key(role, selection.entry.kind, selection.entry.id) {
            DreamArchiveDetail(role, selection.entry, zone,
                hasPrevious = selection.index > 0 || selection.page.offset > 0,
                hasNext = selection.index < selection.page.entries.lastIndex || selection.page.nextOffset != null,
                openingAdjacent = openingAdjacent,
                adjacentError = adjacentError,
                onPrevious = { adjacent(-1) },
                onNext = { adjacent(1) },
                onClose = { open = null },
            )
        }
    }
}

@Composable
private fun DreamArchiveMetadata(row: JSONObject, zone: ZoneId, includeDate: Boolean) {
    val time = row.optLong("at").takeIf { it > 0 }?.let { at ->
        val format = if (includeDate) DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            else DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
        Instant.ofEpochMilli(at).atZone(zone).format(format)
    }
    val kind = row.getString("kind")
    val status = dreamArchiveStatus(kind, row.optString("status"), row.optString("end_reason"))
    val planned = row.optInt("planned_turns")
    val turns = row.optInt("subject_turns")
    val participation = if (kind == "dream_process" && planned > 0 && turns in 0..planned) "主体参与 $turns/$planned 次" else null
    val description = listOfNotNull(time, status, participation)
    if (description.isNotEmpty()) Text(description.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun DreamArchiveDetail(
    role: String,
    entry: DreamEntry,
    zone: ZoneId,
    hasPrevious: Boolean,
    hasNext: Boolean,
    openingAdjacent: Boolean,
    adjacentError: String,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var segmentOffset by remember { mutableIntStateOf(0) }
    var read by remember(segmentOffset) { mutableStateOf(DreamDetailRead()) }
    var refresh by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var choiceError by remember { mutableStateOf("") }
    var choiceNotice by remember { mutableStateOf("") }
    var showWakingNotes by remember { mutableStateOf(false) }

    val pageOffset = segmentOffset
    LaunchedEffect(role, entry.kind, entry.id, segmentOffset, refresh, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var request = read.start()
            read = request
            while (read === request && segmentOffset == pageOffset) {
                val result = try {
                    Result.success(withContext(Dispatchers.IO) {
                        DreamArchive(context).detail(role, entry.kind, entry.id, pageOffset)
                    })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                if (segmentOffset != pageOffset) break
                val current = read
                val completed = current.complete(request, result)
                if (completed === current) break
                read = completed
                val loaded = completed.record
                if (entry.kind != "dream_process" || completed.error != null || loaded == null || !dreamProcessMayChange(loaded)) break
                request = completed
                delay(3_000)
            }
        }
    }

    fun reread() {
        read = read.start()
        refresh++
    }

    val canClose = !saving && !openingAdjacent
    Dialog(onDismissRequest = { if (canClose) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 20.dp)) {
                TextButton(enabled = canClose, onClick = onClose) { Text("‹ 返回梦境档案") }
                Text(entry.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() },
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                DreamArchiveMetadata(read.record ?: entry.row, zone, includeDate = true)
                FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !showWakingNotes, onClick = { showWakingNotes = false }, label = { Text("梦中画面与经过") })
                    FilterChip(selected = showWakingNotes, onClick = { showWakingNotes = true }, label = { Text("梦醒随记") })
                }
                val listState = key(showWakingNotes, segmentOffset) { rememberLazyListState() }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState,
                    verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
                    if (showWakingNotes) {
                        item { RelatedDreamWakingNotes(role, entry, zone) }
                    } else {
                        val detail = read.record
                        val segments = detail?.optJSONArray("segments")
                        if (choiceNotice.isNotBlank() || choiceError.isNotBlank()) item {
                            if (choiceNotice.isNotBlank()) Text(choiceNotice, style = MaterialTheme.typography.bodySmall)
                            if (choiceError.isNotBlank()) Text(choiceError, color = MaterialTheme.colorScheme.error)
                        }
                        read.error?.let { error -> item {
                            Text(error, color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { if (!read.loading) reread() }) { Text("重新读取") }
                        } }
                        if (read.loading) item { Text("正在读取梦境…") }
                        if (detail != null) {
                            if (entry.kind == "dream_process") item {
                                DreamProcessActions(detail, zone, saving, canClose && !read.loading && read.error == null) { resume ->
                                    if (saving || read.loading || read.error != null) return@DreamProcessActions
                                    saving = true
                                    choiceError = ""
                                    choiceNotice = ""
                                    scope.launch {
                                        try {
                                            withContext(Dispatchers.IO) {
                                                SubjectLife(context).dreamChoice(role, entry.id, if (resume) "resume" else "end",
                                                    if (resume) "用户选择从未完成步骤续梦" else "用户选择保留片段并停止续梦")
                                            }
                                            choiceNotice = if (resume) "续梦请求已保存。" else "已结束续梦。"
                                            reread()
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            choiceError = "未能保存续梦选择，请重新读取进度后核对。"
                                            reread()
                                        } finally {
                                            saving = false
                                        }
                                    }
                                }
                            }
                            if (segmentOffset == 0) dreamWindowExcerpt(entry.kind, segments)?.let { text -> item {
                                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("片段摘录", style = MaterialTheme.typography.labelMedium)
                                        Text(text, style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            } }
                            if (segments?.length() == 0) item { Text(if (segmentOffset == 0) "还没有已保存的梦中片段。" else "这一页没有梦中片段。") }
                            jsonRows(segments).forEach { segment ->
                                val label = when (segment.optString("actor")) {
                                    "environment" -> "梦中场景"
                                    "subject" -> "主体在梦中"
                                    else -> "梦境原文"
                                }
                                item { Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() }) }
                                segment.getString("text").chunked(2500).forEach { part ->
                                    item { SelectionContainer { Text(part, style = MaterialTheme.typography.bodyLarge) } }
                                }
                            }
                        }
                        val next = (detail?.opt("next_segment_offset") as? Number)?.toInt()
                        if (next != null || segmentOffset > 0) item {
                            FlowRow {
                                TextButton(enabled = !saving && segmentOffset > 0,
                                    onClick = { segmentOffset = (segmentOffset - DREAM_SEGMENTS_PER_PAGE).coerceAtLeast(0) }) {
                                    Text("前面的片段")
                                }
                                TextButton(enabled = !saving && !read.loading && next != null,
                                    onClick = { next?.let { segmentOffset = it } }) { Text("后面的片段") }
                            }
                        }
                    }
                }
                HorizontalDivider()
                if (adjacentError.isNotBlank()) Text(adjacentError, color = MaterialTheme.colorScheme.error)
                if (openingAdjacent) LinearProgressIndicator(Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = canClose && hasPrevious, onClick = onPrevious) { Text("‹ 上一篇") }
                    TextButton(enabled = canClose && hasNext, onClick = onNext) { Text("下一篇 ›") }
                }
            }
        }
    }
}

private val activeDreamStatuses = setOf("running", "resume_authorized", "resume_claimed")

private fun dreamRetryAt(detail: JSONObject): Long? = detail.optLong("next_retry_at").takeIf {
    it > 0 && detail.optBoolean("can_resume") && detail.optInt("retry_count") < DreamContinuation.MAX_RETRIES
}

private fun dreamProcessMayChange(record: JSONObject): Boolean =
    record.optString("status") in activeDreamStatuses || dreamRetryAt(record) != null

@Composable
private fun DreamProcessActions(
    detail: JSONObject,
    zone: ZoneId,
    saving: Boolean,
    actionsEnabled: Boolean,
    onChoice: (Boolean) -> Unit,
) {
    val design = detail.optJSONObject("design")
    val length = when (design?.optString("rhythm")) {
        "short" -> "短梦"
        "medium" -> "中梦"
        "long" -> "长梦"
        "custom" -> "自定次数"
        else -> null
    }
    val intensity = when (design?.optString("intensity")) {
        "heavy" -> "重度"
        "normal" -> "正常"
        else -> null
    }
    val plan = listOfNotNull(length, intensity)
    if (plan.isNotEmpty()) Text(plan.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
    val status = detail.optString("status")
    val reason = detail.optString("end_reason")
    if (status !in activeDreamStatuses && reason.isNotBlank() && reason != "not_completed") {
        // The core returns the input when it does not recognize a reason. Only show its known labels.
        DreamContinuation.reasonLabel(reason).takeIf { it != reason }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    if (detail.optInt("manual_resume_count") > 0 || detail.optInt("retry_count") > 0) {
        Text("手动续梦 ${detail.optInt("manual_resume_count")} 次 · 自动重试 ${detail.optInt("retry_count")} / ${DreamContinuation.MAX_RETRIES} 次",
            style = MaterialTheme.typography.bodySmall)
    }
    val canResume = detail.optBoolean("can_resume")
    if (canResume) {
        dreamRetryAt(detail)?.let { retryAt ->
            Text("下次自动续梦 · " +
                Instant.ofEpochMilli(retryAt).atZone(zone).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)))
        }
        FlowRow {
            TextButton(enabled = actionsEnabled, onClick = { onChoice(true) }) { Text("现在续梦") }
            TextButton(enabled = actionsEnabled, onClick = { onChoice(false) }) { Text("结束续梦") }
        }
    } else if (status in DreamContinuation.paused) {
        Text("这场梦目前无法在这里续接。", style = MaterialTheme.typography.bodySmall)
    }
    if (saving) Text("正在保存续梦选择…", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun RelatedDreamWakingNotes(role: String, entry: DreamEntry, zone: ZoneId) {
    val context = LocalContext.current
    var offset by remember(role, entry.kind, entry.id) { mutableIntStateOf(0) }
    var refresh by remember(role, entry.kind, entry.id) { mutableIntStateOf(0) }
    var notes by remember(role, entry.kind, entry.id, offset) { mutableStateOf<List<Pair<Long, DreamWakingExcerpt>>?>(null) }
    var nextOffset by remember(role, entry.kind, entry.id, offset) { mutableStateOf<Int?>(null) }
    var error by remember(role, entry.kind, entry.id, offset) { mutableStateOf(false) }
    LaunchedEffect(role, entry.kind, entry.id, offset, refresh) {
        error = false
        try {
            val (visibleNotes, next) = withContext(Dispatchers.IO) {
                val page = PrivateStateView.project(ActivityNotes.page(context, role, "waking_note", null, offset))
                val visible = jsonRows(page.getJSONArray("items")).mapNotNull { note ->
                    archivedDreamWakingExcerpt(note, role, entry.kind, entry.id)?.let { note.optLong("at") to it }
                }
                visible to (page.opt("next_offset") as? Number)?.toInt()
            }
            notes = visibleNotes
            nextOffset = next
            error = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = true
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("从醒来时愿意在私域里展示的随记中查找。随记可能同时涉及几场梦。", style = MaterialTheme.typography.bodySmall)
        when {
            error -> {
                Text("暂时无法读取梦醒随记。", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { refresh++ }) { Text("重新读取") }
            }
            notes == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            notes?.isEmpty() == true -> Text("这一页没有标明这场梦为来源的随记。")
        }
        if (!error) notes.orEmpty().forEach { (at, excerpt) ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (at > 0) Text(Instant.ofEpochMilli(at).atZone(zone).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)),
                        style = MaterialTheme.typography.labelMedium)
                    Text("这则随记引用 " + excerpt.citedVersions.joinToString("、") { "第 $it 版" },
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SelectionContainer { Text(excerpt.text) }
                }
            }
        }
        if (offset > 0 || nextOffset != null) FlowRow {
            TextButton(enabled = offset > 0, onClick = { offset = (offset - DREAM_ARCHIVE_PAGE_SIZE).coerceAtLeast(0) }) { Text("上一页随记") }
            TextButton(enabled = nextOffset != null && !error, onClick = { offset = requireNotNull(nextOffset) }) { Text("下一页随记") }
        }
    }
}
