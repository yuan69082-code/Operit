package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.util.SpeechCueText
import com.ai.assistance.operit.util.VoiceCallMessageText.Recording

@Composable
internal fun VoiceNoteBubble(
    player: VoiceNotePlayer, at: Long, recording: Recording?, speech: String?,
    bubble: Color, ink: Color, enabled: Boolean, analysisFailed: Boolean,
) {
    val mine = recording != null
    val words = remember(recording, speech) { recording?.transcript ?: SpeechCueText.clean(speech.orEmpty()) }
    var expanded by rememberSaveable(at) { mutableStateOf(true) }
    val state = if (player.current == at) player.state else VoiceNotePlayer.State.IDLE
    val unread = !mine && !player.heard(at)
    val seconds = recording?.bytes?.takeIf { it > 44 }?.let { (it - 44 + 31_999) / 32_000 }
    val label = when (state) {
        VoiceNotePlayer.State.LOADING -> "取消加载"
        VoiceNotePlayer.State.PLAYING -> "暂停"
        VoiceNotePlayer.State.PAUSED -> "继续"
        else -> if (seconds != null) "$seconds″" else "语音"
    }
    val foreground = if (player.green) Color(0xff17251d) else ink
    val fill = if (player.green) (if (mine) Color(0xff95ec69) else Color.White) else bubble
    val shape = RoundedCornerShape(
        topStart = if (mine) 16.dp else 4.dp, topEnd = if (mine) 4.dp else 16.dp,
        bottomStart = 16.dp, bottomEnd = 16.dp)
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (mine) SpeedButton(player, enabled)
            Surface(onClick = { player.toggle(at, recording, speech) }, enabled = enabled,
                shape = shape, color = fill, contentColor = foreground, shadowElevation = 1.dp,
                modifier = Modifier.widthIn(min = 118.dp).weight(1f, fill = false)) {
                Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (state) {
                        VoiceNotePlayer.State.LOADING -> CircularProgressIndicator(Modifier.size(18.dp),
                            color = foreground, strokeWidth = 2.dp)
                        VoiceNotePlayer.State.PLAYING -> Icon(Icons.Default.Pause, "暂停播放")
                        VoiceNotePlayer.State.PAUSED -> Icon(Icons.Default.PlayArrow, "继续播放")
                        else -> Icon(Icons.AutoMirrored.Rounded.VolumeUp, "播放语音")
                    }
                    val bars = 6 + (seconds ?: (words.length / 4).toLong()).coerceIn(0L, 18L).toInt()
                    Canvas(Modifier.width((bars * 4).dp).height(20.dp)) {
                        repeat(bars) { i ->
                            val x = (i + .5f) * size.width / bars
                            val h = size.height * (.12f + (i * 7 % 11) * .032f)
                            drawLine(foreground, Offset(x, center.y - h), Offset(x, center.y + h),
                                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                        }
                    }
                    Text(label, style = MaterialTheme.typography.labelLarge)
                }
            }
            if (unread) Box(Modifier.padding(start = 8.dp).size(9.dp).background(Color(0xffef4444), CircleShape)
                .semantics { contentDescription = "未听" })
            if (!mine) SpeedButton(player, enabled)
        }
        if (words.isNotBlank()) {
            if (expanded) Surface(modifier = Modifier.padding(top = 5.dp).widthIn(max = 310.dp),
                shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Text(words, Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    style = MaterialTheme.typography.bodyMedium)
            }
            TextButton(onClick = { expanded = !expanded }, enabled = enabled) {
                Text(if (expanded) "收起文字" else "查看文字", style = MaterialTheme.typography.labelMedium)
            }
        } else Text("没有可确认的转写", style = MaterialTheme.typography.labelMedium)
        if (analysisFailed) Text("本地声学分析失败", style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun SpeedButton(player: VoiceNotePlayer, enabled: Boolean) {
    TextButton(onClick = player::cycleSpeed, enabled = enabled) {
        Text(player.speed.toString().removeSuffix(".0") + "×")
    }
}
