package com.ai.assistance.operit.ui.features.settings.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import com.ai.assistance.operit.core.companion.SurpriseMedia
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import kotlin.math.roundToInt

@Composable
internal fun SurpriseAttachment(role: String, id: String, onChange: ((String) -> Unit)?) {
    val context = LocalContext.current.applicationContext
    val media = remember(role) { lazy { SurpriseMedia(context, role) } }
    if (id.isNotBlank()) key(role, id) {
        var attachment by remember { mutableStateOf<Pair<File, Boolean>?>(null) }
        var failed by remember { mutableStateOf(false) }
        var preview by remember { mutableStateOf(false) }
        LaunchedEffect(role, id) {
            try {
                attachment = withContext(Dispatchers.IO) { media.value.file(id) to media.value.isAudio(id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
        when {
            failed -> Text("无法打开这份附件。", color = MaterialTheme.colorScheme.error)
            attachment == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> {
                val (file, audio) = requireNotNull(attachment)
                if (audio) {
                    FilledTonalButton(onClick = { preview = true }) {
                        Icon(Icons.Default.PlayArrow, null)
                        Text("播放音频")
                    }
                    if (preview) Listen(file) { preview = false }
                } else {
                    AsyncImage(model = file, contentDescription = "图片附件，点按放大",
                        modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 300.dp).clickable { preview = true },
                        onError = { failed = true })
                    if (preview) Dialog(onDismissRequest = { preview = false }) {
                        AsyncImage(model = file, contentDescription = "图片附件，点按关闭",
                            modifier = Modifier.fillMaxWidth().clickable { preview = false })
                    }
                }
            }
        }
    }
    if (onChange != null) {
        val scope = rememberCoroutineScope()
        val changed by rememberUpdatedState(onChange)
        var drawing by remember { mutableStateOf(false) }
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        fun save(action: (SurpriseMedia) -> String) {
            if (loading) return
            loading = true
            error = ""
            scope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) { action(media.value) }
                    drawing = false
                    changed(saved)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: IllegalArgumentException) {
                    error = failure.message.orEmpty()
                } catch (_: Exception) {
                    error = "无法加入附件，请确认文件格式、大小和读取权限。"
                } finally {
                    loading = false
                }
            }
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) save { it.importFile(uri) }
        }
        if (id.isNotBlank()) {
            TextButton(onClick = { changed("") }) { Text("移除附件") }
        } else {
            Text("可以附一张图、一段音频或一幅手绘。文件不超过 10 MB。", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { picker.launch(arrayOf("image/*", "audio/*")) }) { Text("选图片或音频") }
                OutlinedButton(onClick = { error = ""; drawing = true }) { Text("画一幅") }
            }
        }
        if (drawing) {
            Sketch(error, { drawing = false; error = "" }) { lines ->
                save { it.draw(toStrokes(lines)) }
            }
        } else if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        if (loading) AlertDialog(onDismissRequest = {}, title = { Text("正在保存附件") },
            text = { LinearProgressIndicator(Modifier.fillMaxWidth()) }, confirmButton = {})
    }
}

private fun toStrokes(lines: List<List<Offset>>): JSONArray = JSONArray().apply {
    lines.forEach { line ->
        val stroke = JSONArray()
        line.forEach { point ->
            stroke.put(JSONArray().put((point.x * 800).roundToInt()).put((point.y * 500).roundToInt()))
        }
        put(stroke)
    }
}

@Composable
private fun Sketch(error: String, cancel: () -> Unit, save: (List<List<Offset>>) -> Unit) {
    var lines by remember { mutableStateOf(emptyList<List<Offset>>()) }
    var full by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = cancel, title = { Text("画一幅小画") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("在画板上拖动手指。已画 ${lines.size} / 200 笔。")
                StudyDrawing(lines, Color(0xFF313C4F)) { strokes ->
                    full = strokes.sumOf { it.size } > 20_000
                    if (!full) lines = strokes
                }
                if (full) Text("笔迹太多了，最后一笔未添加。可撤销一笔再画。")
                TextButton(enabled = lines.isNotEmpty(), onClick = { lines = lines.dropLast(1); full = false }) { Text("撤销一笔") }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = lines.isNotEmpty(), onClick = { save(lines) }) { Text("附上这幅画") } },
        dismissButton = { TextButton(onClick = cancel) { Text("取消") } })
}

@Composable
private fun Listen(file: File, dismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = remember(file, lifecycle) { ExoPlayer.Builder(context).build() }
    var playing by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) player.pause() }
        lifecycle.addObserver(observer)
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { playing = playWhenReady }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) player.pause()
            }
            override fun onPlayerError(error: PlaybackException) { failed = true }
        })
        player.setHandleAudioBecomingNoisy(true)
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.prepare()
        player.play()
        onDispose {
            lifecycle.removeObserver(observer)
            player.release()
        }
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text("音频附件") },
        text = { Text(when { failed -> "这段音频无法播放。"; playing -> "正在播放"; else -> "播放已停止" }) },
        confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } },
        dismissButton = {
            if (!failed) TextButton(onClick = {
                if (playing) player.pause()
                else {
                    if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                    player.play()
                }
            }) { Text(if (playing) "暂停" else "播放") }
        })
}
