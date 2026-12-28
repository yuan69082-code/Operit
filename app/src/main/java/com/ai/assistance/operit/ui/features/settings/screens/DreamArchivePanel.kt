@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.ai.assistance.operit.ui.features.settings.screens

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.core.companion.VisibleActivityArchive
import com.ai.assistance.operit.core.companion.VisibleActivityBrowse
import com.ai.assistance.operit.core.companion.VisibleActivitySource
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
import java.time.ZoneOffset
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
            DreamEntry(row, row.optLong("at").takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() })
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
    var filteredBrowse by remember(role) { mutableStateOf<Pair<LocalDate, DreamArchiveBrowse>?>(null) }
    var selectedDay by remember(role) { mutableStateOf<LocalDate?>(null) }
    var showDatePicker by remember(role) { mutableStateOf(false) }
    var unfilteredOffset by remember(role) { mutableIntStateOf(0) }
    var offset by remember(role) { mutableIntStateOf(0) }
    var refresh by remember(role) { mutableIntStateOf(0) }
    var page by remember(role) { mutableStateOf<DreamPage?>(null) }
    var error by remember(role, offset) { mutableStateOf(false) }
    var loading by remember(role, offset) { mutableStateOf(true) }
    var open by remember(role) { mutableStateOf<OpenDream?>(null) }
    var returnTo by remember(role) { mutableStateOf<Pair<String, String>?>(null) }
    var openingAdjacent by remember(role) { mutableStateOf(false) }
    var adjacentError by remember(role) { mutableStateOf("") }
    val day = selectedDay
    val pageOffset = offset
    LaunchedEffect(role, day, pageOffset, refresh) {
        error = false
        loading = true
        try {
            val archive = DreamArchive(context)
            val snapshot = browse ?: withContext(Dispatchers.IO) { archive.openUserBrowse(role) }
                .also { browse = it }
            val selection = if (day == null) snapshot else {
                filteredBrowse?.takeIf { it.first == day }?.second ?: dreamArchiveDayBounds(day, zone).let { bounds ->
                    archive.filterUserBrowse(snapshot, bounds.startInclusive, bounds.endExclusive)
                        .also { filteredBrowse = day to it }
                }
            }
            page = readDreamPage(context, selection, pageOffset, zone)
            error = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = true
        } finally {
            loading = false
        }
    }
    fun selectDay(next: LocalDate?) {
        if (loading || day == next) return
        if (day == null) unfilteredOffset = offset
        page = null
        offset = if (next == null) unfilteredOffset else 0
        selectedDay = next
        loading = true
    }

    val dateFormat = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
    Text("查看已留存的梦境。刷新可看后来新增的梦。", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(enabled = !loading, onClick = { showDatePicker = true }) {
            Text(day?.let { "日期：${it.format(dateFormat)}" } ?: "筛选日期")
        }
        if (day != null) TextButton(enabled = !loading, onClick = { selectDay(null) }) { Text("清除日期筛选") }
    }
    if (showDatePicker) DreamArchiveDatePicker(day ?: LocalDate.now(zone),
        onDismiss = { showDatePicker = false },
        onSelect = {
            showDatePicker = false
            selectDay(it)
        },
    )
    if (error) Text("暂时无法读取梦境档案。", color = MaterialTheme.colorScheme.error)
    val shown = page?.takeIf { it.offset == offset }
    when {
        loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
        shown != null && shown.entries.isEmpty() && !error -> Text(when {
            offset > 0 || shown.nextOffset != null -> "这一页没有可读取的梦境记录。"
            day != null -> "这一天没有已留存的梦境。"
            else -> "还没有已留存的梦境。"
        })
    }
    if (shown != null) shown.entries.forEachIndexed { index, entry ->
        if (index == 0 || entry.day != shown.entries[index - 1].day) {
            val entryDay = entry.day
            if (entryDay == null) VioDatePill("日期未留存")
            else FilterChip(
                selected = day == entryDay,
                enabled = !loading,
                onClick = { selectDay(if (day == entryDay) null else entryDay) },
                label = { Text(entryDay.format(dateFormat)) },
                modifier = Modifier.semantics { heading() },
            )
        }
        key(entry.kind, entry.id) {
            val requester = remember { BringIntoViewRequester() }
            val entryKey = entry.kind to entry.id
            if (returnTo == entryKey) LaunchedEffect(entryKey) {
                withFrameNanos { }
                requester.bringIntoView()
                if (returnTo == entryKey) returnTo = null
            }
            OutlinedCard(
                onClick = {
                    adjacentError = ""
                    open = OpenDream(shown, index)
                },
                enabled = !loading,
                modifier = Modifier.fillMaxWidth().bringIntoViewRequester(requester),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(entry.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    DreamArchiveMetadata(entry.row, zone, includeDate = false)
                    dreamSceneExcerpt(entry.row.opt("first_scene"))?.let { excerpt ->
                        Text(excerpt, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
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
                filteredBrowse = null
                unfilteredOffset = 0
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
                onClose = {
                    page = selection.page
                    offset = selection.page.offset
                    returnTo = selection.entry.kind to selection.entry.id
                    open = null
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DreamArchiveDatePicker(initial: LocalDate, onDismiss: () -> Unit, onSelect: (LocalDate) -> Unit) {
    val picker = rememberDatePickerState(initialSelectedDateMillis = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = picker.selectedDateMillis != null, onClick = {
                picker.selectedDateMillis?.let { onSelect(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) }
            }) { Text("查看当天") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) { DatePicker(picker) }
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
    var wakingBrowse by remember { mutableStateOf(DreamWakingBrowse()) }
    var wakingSnapshot by remember { mutableStateOf<VisibleActivityBrowse?>(null) }
    var wakingGeneration by remember { mutableIntStateOf(0) }
    var wakingActive by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val wakingArchive = remember(context) { VisibleActivityArchive(context) }
    val wakingRevision by VisibleActivityArchive.changes.collectAsState()
    var verifiedWakingRevision by remember { mutableLongStateOf(-1L) }

    fun clearWakingBrowse() {
        wakingBrowse = DreamWakingBrowse()
        wakingSnapshot = null
        verifiedWakingRevision = -1L
        wakingGeneration++
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    clearWakingBrowse()
                    wakingActive = true
                }
                Lifecycle.Event.ON_PAUSE -> {
                    wakingActive = false
                    clearWakingBrowse()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val wakingRequest = wakingBrowse.request
    val wakingRead = wakingGeneration
    val requestedRevision = wakingRevision
    LaunchedEffect(showWakingNotes, wakingActive, wakingRead, wakingRequest, requestedRevision) {
        if (!showWakingNotes || !wakingActive) return@LaunchedEffect
        if (wakingRequest == null) {
            if (verifiedWakingRevision != requestedRevision) {
                if (wakingBrowse.pages.isEmpty()) verifiedWakingRevision = requestedRevision
                else wakingBrowse = wakingBrowse.revalidate()
            }
            return@LaunchedEffect
        }
        fun isCurrent() = showWakingNotes && wakingActive && wakingRead == wakingGeneration &&
            wakingBrowse.request == wakingRequest && VisibleActivityArchive.changes.value == requestedRevision
        try {
            val retained = wakingSnapshot
            val snapshot = retained ?: withContext(Dispatchers.IO) {
                wakingArchive.open(role, VisibleActivitySource.WAKING_NOTES)
            }
            if (!isCurrent()) return@LaunchedEffect
            wakingSnapshot = snapshot
            val browse = wakingBrowse
            val result = withContext(Dispatchers.IO) {
                readDreamWakingBrowse(browse) { offset ->
                    val page = PrivateStateView.project(wakingArchive.page(snapshot, offset))
                    archivedDreamWakingPage(page, role, entry.kind, entry.id)
                }
            }
            if (isCurrent()) {
                wakingBrowse = result
                verifiedWakingRevision = requestedRevision
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isCurrent()) {
                wakingBrowse = wakingBrowse.copy(notes = emptyList(), request = null, retry = wakingRequest)
                verifiedWakingRevision = requestedRevision
            }
        }
    }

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
                    FilterChip(selected = !showWakingNotes, onClick = {
                        if (showWakingNotes) {
                            showWakingNotes = false
                            clearWakingBrowse()
                        }
                    }, label = { Text("梦中画面与经过") })
                    FilterChip(selected = showWakingNotes, onClick = {
                        if (!showWakingNotes) {
                            clearWakingBrowse()
                            showWakingNotes = true
                        }
                    }, label = { Text("梦醒随记") })
                }
                val sceneListState = key(segmentOffset) { rememberLazyListState() }
                val wakingListState = rememberLazyListState()
                val listState = if (showWakingNotes) wakingListState else sceneListState
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState,
                    verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
                    if (showWakingNotes) {
                        item {
                            RelatedDreamWakingNotes(wakingBrowse, zone,
                                revalidating = !wakingActive || verifiedWakingRevision != wakingRevision,
                                onChange = { wakingBrowse = it })
                        }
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
                                dreamTextChunks(segment.getString("text")).forEach { part ->
                                    item { SelectionContainer { Text(part, style = MaterialTheme.typography.bodyLarge) } }
                                }
                            }
                        }
                    }
                }
                val nextSegment = dreamNextSegmentOffset(read.record?.opt("next_segment_offset"), segmentOffset)
                if (!showWakingNotes && (nextSegment != null || segmentOffset > 0)) {
                    HorizontalDivider()
                    FlowRow {
                        TextButton(enabled = !saving && segmentOffset > 0,
                            onClick = { segmentOffset = (segmentOffset - DREAM_SEGMENTS_PER_PAGE).coerceAtLeast(0) }) {
                            Text("前面的片段")
                        }
                        TextButton(enabled = !saving && !read.loading && nextSegment != null,
                            onClick = { nextSegment?.let { segmentOffset = it } }) { Text("后面的片段") }
                    }
                }
                HorizontalDivider()
                if (adjacentError.isNotBlank()) Text(adjacentError, color = MaterialTheme.colorScheme.error)
                if (openingAdjacent) LinearProgressIndicator(Modifier.fillMaxWidth())
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = canClose && hasPrevious, onClick = onPrevious) { Text("‹ 上一篇") }
                    TextButton(enabled = canClose && hasNext, onClick = onNext) { Text("下一篇 ›") }
                    TextButton(enabled = listState.canScrollBackward,
                        onClick = { scope.launch { listState.animateScrollToItem(0) } }) { Text("回到顶部") }
                    TextButton(enabled = canClose, onClick = onClose) { Text("返回档案") }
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
private fun RelatedDreamWakingNotes(
    browse: DreamWakingBrowse, zone: ZoneId, revalidating: Boolean, onChange: (DreamWakingBrowse) -> Unit,
) {
    val searching = browse.request != null || revalidating && browse.pages.isNotEmpty()
    val notes = if (!revalidating) browse.notes else emptyList()
    val canContinue = browse.nextOffset != null
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("从醒来时愿意在私域里展示的随记中查找。随记可能同时涉及几场梦。", style = MaterialTheme.typography.bodySmall)
        when {
            searching -> {
                Text("正在查找引用这场梦的随记…", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            browse.retry != null -> {
                Text("暂时无法读取梦醒随记。", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { onChange(browse.retryRequest()) }) { Text("重新读取随记") }
            }
            browse.atLastPage && browse.incomplete -> Text(
                if (notes.isEmpty()) "目前未找到，随记尚未查完。" else "更早的随记尚未查完。"
            )
            notes.isEmpty() && browse.pages.isNotEmpty() -> Text("这一页没有仍可显示的相关随记。")
            notes.isEmpty() && !canContinue -> Text("已查完，没有标明这场梦为来源的随记。")
        }
        notes.forEach { note ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (note.at > 0) Text(Instant.ofEpochMilli(note.at).atZone(zone).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)),
                        style = MaterialTheme.typography.labelMedium)
                    Text("这则随记引用 " + note.excerpt.citedVersions.joinToString("、") { "第 $it 版" },
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SelectionContainer { Text(note.excerpt.text) }
                }
            }
        }
        if (browse.pageIndex > 0 || !browse.atLastPage || canContinue && !searching) FlowRow {
            if (browse.pageIndex > 0) TextButton(enabled = !searching,
                onClick = { onChange(browse.requestPage(browse.pageIndex - 1)) }) { Text("上一页随记") }
            if (!browse.atLastPage) TextButton(enabled = !searching,
                onClick = { onChange(browse.requestPage(browse.pageIndex + 1)) }) { Text("下一页随记") }
            else if (canContinue && !searching && browse.retry == null) TextButton(onClick = { onChange(browse.requestNext()) }) {
                Text(if (browse.incomplete) "继续查找随记" else "查找更早的随记")
            }
        }
    }
}
