package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.ImageLoader
import coil.compose.SubcomposeAsyncImage
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.companion.ReadingRoom
import com.ai.assistance.operit.ui.components.VioBottomActions
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal val BookInk = Color(0xFF263E36)
internal val BookPaper = Color(0xFFFAF4E8)
private val BookGold = Color(0xFFBA955B)
internal val ReadingHandwriting = FontFamily(Font(R.font.reading_handwriting))

@Composable
internal fun ReadingTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = lightColorScheme(primary = BookInk, onPrimary = BookPaper,
        surface = BookPaper, onSurface = BookInk, surfaceVariant = Color(0xFFEDE5D5),
        onSurfaceVariant = Color(0xFF6A7064), outline = Color(0xFF9A9C88)), content = content)
}

/** Books are real records. The background is decoration and never contributes article content. */
@Composable
internal fun BookshelfLayer(label: String, entries: List<JSONObject>, empty: String, diary: Boolean = false,
                            detailOpen: Boolean = false, open: (JSONObject) -> Unit) {
    var listOpen by remember(label) { mutableStateOf(false) }
    val listScroll = key(label) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontFamily = FontFamily.Serif, fontSize = 23.sp, color = BookInk)
            Text("${entries.size} 本", Modifier.padding(start = 10.dp), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.weight(1f))
            if (entries.isNotEmpty()) TextButton(onClick = { listOpen = true }) { Text("查看标题") }
        }
        if (entries.isEmpty()) {
            Text(empty, Modifier.padding(start = 18.dp, end = 18.dp, bottom = 12.dp),
                color = BookInk, style = MaterialTheme.typography.bodySmall)
        } else {
            Box(Modifier.fillMaxWidth().height(236.dp)) {
                Image(painterResource(R.drawable.reading_shelf), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                LazyRow(Modifier.fillMaxWidth().height(208.dp).align(Alignment.TopStart),
                    contentPadding = PaddingValues(start = 32.dp, end = 32.dp, top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Bottom) {
                    itemsIndexed(entries, key = { _, entry -> entry.getString("id") }) { index, entry ->
                        BookSpine(entry, index, diary) { open(entry) }
                    }
                }
            }
        }
    }
    if (listOpen && !detailOpen) Dialog(onDismissRequest = { listOpen = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ReadingTheme {
            Surface(Modifier.fillMaxSize(), color = BookPaper) {
                Column(Modifier.safeDrawingPadding().padding(horizontal = 18.dp)) {
                    SpaceHeader("$label · 本页标题", { listOpen = false })
                    LazyColumn(Modifier.weight(1f).semantics { contentDescription = "$label · 标题列表" },
                        state = listScroll, verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 16.dp)) {
                        items(entries, key = { it.getString("id") }) { item ->
                            OutlinedCard(onClick = { open(item) }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(item.getString("title"), style = MaterialTheme.typography.titleMedium)
                                    if (diary) Text(item.getString("date"), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                    val threshold = with(LocalDensity.current) { 160.dp.roundToPx() }
                    val scrolled by remember(listScroll, threshold) {
                        derivedStateOf { listScroll.firstVisibleItemIndex > 0 || listScroll.firstVisibleItemScrollOffset >= threshold }
                    }
                    VioBottomActions(scrolled, onGoUp = { scope.launch { listScroll.scrollToItem(0) } },
                        onClose = { listOpen = false }, closeLabel = "关闭标题列表")
                }
            }
        }
    }
}

@Composable
private fun BookSpine(entry: JSONObject, index: Int, diary: Boolean, open: () -> Unit) {
    val title = entry.getString("title")
    val palette = listOf(Color(0xFF263F4D), Color(0xFF495B44), Color(0xFFCFBE9C), Color(0xFF6D8791), Color(0xFF695349))
    val color = palette[Math.floorMod(entry.getString("id").hashCode(), palette.size)]
    val ink = if (color == palette[2]) BookInk else BookPaper
    val glyphs = title.codePoints().toArray().map { String(Character.toChars(it)) }
    val spineTitle = (if (glyphs.size > 6) glyphs.take(5) + "⋮" else glyphs).joinToString("\n")
    val shape = RoundedCornerShape(topStart = 5.dp, topEnd = 7.dp, bottomEnd = 2.dp, bottomStart = 3.dp)
    Box(Modifier.width(62.dp).height((180 + index % 3 * 6).dp)
        .shadow(5.dp, shape).clip(shape)
        .background(Brush.horizontalGradient(listOf(color.copy(alpha = .85f), color, color, color.copy(alpha = .86f))))
        .border(.6.dp, ink.copy(alpha = .3f), shape)
        .semantics(mergeDescendants = true) { contentDescription = "${if (diary) entry.optString("date") + "，" else ""}$title，打开书页" }
        .clickable(onClick = open)) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.horizontalGradient(listOf(Color.Black.copy(alpha = .26f), Color.Transparent, Color.White.copy(alpha = .12f))), size = size.copy(width = 9.dp.toPx()))
            val gold = BookGold.copy(alpha = .65f)
            listOf(8f, 12f, size.height / density - 13f).forEach { y -> drawLine(gold, Offset(9.dp.toPx(), y.dp.toPx()), Offset(size.width - 6.dp.toPx(), y.dp.toPx()), .7.dp.toPx()) }
            // Fine cloth grain and a botanical foil mark make each binding tactile without network assets.
            for (x in 12..60 step 3) drawLine(ink.copy(alpha = .045f), Offset(x.dp.toPx(), 0f), Offset(x.dp.toPx(), size.height), .5.dp.toPx())
        }
        Column(Modifier.fillMaxSize().padding(top = 20.dp, bottom = 18.dp, start = 8.dp, end = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(spineTitle, color = ink, fontFamily = FontFamily.Serif, fontSize = 17.sp, lineHeight = 20.sp, textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f), maxLines = 6)
            Text(if (diary) entry.optString("date").replaceFirst("-", "\n").replace('-', '/') else "✧",
                color = ink.copy(alpha = .85f), fontSize = 10.sp, lineHeight = 11.sp, textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun ReadingBookDialog(
    title: String, subtitle: String, dismiss: () -> Unit, navigationKey: Any = Unit,
    backLabel: String = "返回书架", scrollState: ScrollState? = null,
    footer: @Composable () -> Unit = {}, content: @Composable ColumnScope.(Int) -> Unit,
) {
    var textSize by rememberSaveable { mutableIntStateOf(18) }
    var sizing by remember { mutableStateOf(false) }
    val readerScroll = scrollState ?: key(navigationKey) { rememberScrollState() }
    val scope = rememberCoroutineScope()
    val canReturnToTop by remember(readerScroll) { derivedStateOf { readerScroll.value > 0 } }
    val threshold = with(LocalDensity.current) { 160.dp.roundToPx() }
    val showBottomActions by remember(readerScroll, threshold) { derivedStateOf { readerScroll.value >= threshold } }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ReadingTheme {
            Surface(Modifier.fillMaxSize(), color = Color(0xFFE0D6C1)) {
                Box(Modifier.safeDrawingPadding().imePadding().padding(start = 7.dp, end = 7.dp, bottom = 7.dp)) {
                    Box(Modifier.matchParentSize().offset(y = 4.dp).clip(RoundedCornerShape(6.dp, 20.dp, 24.dp, 6.dp)).background(Color(0xFFC8B898)))
                    Column(Modifier.fillMaxSize().shadow(4.dp, RoundedCornerShape(6.dp, 20.dp, 24.dp, 6.dp))
                        .background(Brush.horizontalGradient(listOf(Color(0xFFE7DCC6), BookPaper, BookPaper, Color(0xFFF3EAD8))))) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = dismiss) { Icon(Icons.AutoMirrored.Filled.ArrowBack, backLabel) }
                            Text(backLabel, Modifier.weight(1f), fontFamily = FontFamily.Serif)
                            IconButton(enabled = canReturnToTop, onClick = { scope.launch { readerScroll.scrollTo(0) } }) {
                                Icon(Icons.Default.KeyboardArrowUp, "回到顶部")
                            }
                            IconButton(onClick = { sizing = !sizing }) { Icon(Icons.Default.TextFields, "调整阅读字号") }
                        }
                        if (sizing) Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { textSize -= 2 }, enabled = textSize > 14) { Text("缩小") }
                            Text("${textSize}号", Modifier.weight(1f), textAlign = TextAlign.Center)
                            TextButton(onClick = { textSize += 2 }, enabled = textSize < 28) { Text("放大") }
                        }
                        Column(Modifier.weight(1f).verticalScroll(readerScroll).padding(horizontal = 23.dp).padding(top = 12.dp, bottom = 36.dp),
                            verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            SelectionContainer { Text(title, fontFamily = FontFamily.Serif, fontSize = 30.sp, lineHeight = 39.sp, color = BookInk) }
                            Text(subtitle, color = Color(0xFF697366), fontSize = 12.sp, lineHeight = 19.sp)
                            content(textSize)
                        }
                        footer()
                        VioBottomActions(showBottomActions, onGoUp = { scope.launch { readerScroll.scrollTo(0) } },
                            onClose = dismiss, closeLabel = backLabel)
                    }
                }
            }
        }
    }
}

internal fun readingTextNeedsFold(text: String): Boolean =
    text.length >= 1_200 || text.lineSequence().take(9).count() >= 9

@Composable
internal fun ReadingArticle(item: JSONObject, name: String, textSize: Int, fetch: () -> Unit, source: () -> Unit, saveNote: (String) -> Unit, skip: () -> Unit) {
    val context = LocalContext.current
    // Same public-source DNS policy as article fetch; arbitrary inline non-web resources are never executed.
    val imageLoader = remember(context) { ImageLoader.Builder(context).okHttpClient(ReadingRoom.client).build() }
    DisposableEffect(imageLoader) { onDispose { imageLoader.shutdown() } }
    var userNote by rememberSaveable(item.getString("id"), item.optString("user_note")) { mutableStateOf(item.optString("user_note")) }
    var annotate by rememberSaveable(item.getString("id")) { mutableStateOf(false) }
    var bodyExpanded by rememberSaveable(item.getString("id")) { mutableStateOf(true) }
    var noteExpanded by rememberSaveable(item.getString("id")) { mutableStateOf(true) }
    val blocks = item.optJSONArray("page_blocks")
    val text = if (item.has("body")) item.getString("body") else item.optString("summary")
    val material = if (item.has("body") || blocks != null) "正文" else "摘要"
    val canFold = readingTextNeedsFold(text) || (blocks?.length() ?: 0) >= 12
    if (canFold) TextButton(onClick = { bodyExpanded = !bodyExpanded }) {
        Text(if (bodyExpanded) "收起$material" else "展开$material")
    }
    if ((bodyExpanded || !canFold) && blocks != null) {
        for (i in 0 until blocks.length()) {
            val block = blocks.getJSONObject(i)
            if (block.getString("type") == "text") BookParagraph(block.getString("text"), textSize)
            else if (block.getString("type") == "image") {
                SubcomposeAsyncImage(model = block.getString("url"), imageLoader = imageLoader, contentDescription = block.optString("alt"),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 300.dp).clip(RoundedCornerShape(12.dp)),
                    contentScale = ContentScale.Fit,
                    loading = { Box(Modifier.height(140.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) } },
                    error = { Text("这张原文配图暂时未能载入，可到来源查看。", Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall) })
                if (block.optString("alt").isNotBlank()) Text(block.getString("alt"), fontSize = 12.sp, color = Color(0xFF697366))
            }
        }
    } else if (bodyExpanded || !canFold) {
        // Published records did not contain display blocks. Render their stored text without rewriting them.
        if (text.isBlank()) Text("这里只留了链接，还没有取得可阅读的文字。") else BookParagraph(text, textSize)
    }
    if (bodyExpanded && canFold) TextButton(onClick = { bodyExpanded = false }) { Text("收起上方$material") }
    if (!item.getString("url").startsWith("hy:")) {
        Button(onClick = source, shape = RoundedCornerShape(12.dp)) { Text("到来源继续阅读 ↗") }
        TextButton(onClick = fetch) { Text(if (item.has("body")) "重新读取网页可用正文" else "读取网页可用正文") }
    } else Text("这是一条 hy 论坛线索，正文由助手通过论坛工具读取。")
    HorizontalDivider(color = BookGold.copy(alpha = .35f))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("$name 的随记", fontSize = 13.sp)
        if (item.has("ai_note_at")) Text(bookDate(item.getLong("ai_note_at")), fontSize = 12.sp)
    }
    val note = item.optString("note")
    val canFoldNote = readingTextNeedsFold(note)
    if (canFoldNote) TextButton(onClick = { noteExpanded = !noteExpanded }) {
        Text(if (noteExpanded) "收起助手随记" else "展开助手随记")
    }
    if (note.isBlank()) Text("这一页还没有留下随记。", color = Color(0xFF697366), fontSize = 14.sp)
    else if (noteExpanded || !canFoldNote) {
        SelectionContainer { Text(note, fontFamily = ReadingHandwriting, fontSize = (textSize + 6).sp, lineHeight = (textSize + 17).sp, color = BookInk) }
        Text(name, Modifier.fillMaxWidth(), fontFamily = ReadingHandwriting, fontSize = 26.sp, textAlign = TextAlign.End)
        if (canFoldNote) TextButton(onClick = { noteExpanded = false }) { Text("收起上方助手随记") }
    }
    HorizontalDivider(color = BookGold.copy(alpha = .35f))
    TextButton(onClick = { annotate = !annotate }) { Text(if (annotate) "收起我的批注" else "我的批注${if (item.optString("user_note").isBlank()) "" else " · 已保存"}") }
    if (annotate) {
        OutlinedTextField(userNote, { userNote = it }, label = { Text("留下你的话") }, minLines = 3, modifier = Modifier.fillMaxWidth())
        Button(onClick = { saveNote(userNote) }, enabled = userNote != item.optString("user_note")) { Text("保存批注") }
        if (userNote == item.optString("user_note") && userNote.isNotEmpty()) Text("批注已保存", style = MaterialTheme.typography.labelSmall)
    }
    if (item.optString("state") == "queued") TextButton(onClick = skip) { Text("从待读移开") }
}

@Composable
internal fun BookParagraph(text: String, textSize: Int) {
    SelectionContainer { Text(text, fontFamily = FontFamily.Serif, fontSize = textSize.sp, lineHeight = (textSize * 1.85).sp, color = BookInk) }
}

internal fun bookDate(timestamp: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(timestamp))
