package com.ai.assistance.operit.ui.features.settings.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject

private val wood = Color(0xFFF1DAAB)
private val ink = Color(0xFF253537)
private val redPiece = Color(0xFFA1382D)
private val bluePiece = Color(0xFF205895)
private val cellEdge = Color(0x55846330)

private fun JSONArray.labels() = List(length()) { getString(it) }

/** Both live tables and replay use the same projection, never the full deck. */
@Composable
internal fun GameScene(kind: String, scene: JSONObject, move: ((String) -> Unit)? = null) {
    val text = scene.optString("text")
    val guide = scene.optString("guide")
    val grid = scene.optJSONArray("grid")
    val hand = scene.optJSONArray("hand")
    var command by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    if (text.isNotBlank()) Surface(color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = .55f),
        shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
    }
    val painting = scene.optBoolean("paint")
    if (kind == "draw" && scene.has("ink")) {
        GameDrawing(scene.getString("ink"), if (painting) move else null)
    }
    if (grid != null && grid.length() > 0) {
        val pair = scene.optString("mode") == "pair"
        GameBoard(kind, grid, scene.optJSONArray("terrain"), scene.optJSONArray("legal"),
            command, move != null) { square ->
            command = when {
                command == square -> ""
                pair && command.matches(Regex("[A-Z][0-9]+")) -> "$command-$square"
                else -> square
            }
        }
    }
    if (hand != null) {
        val cards = remember(hand) { hand.labels() }
        val canSelect = move != null && scene.optJSONArray("moves")?.labels()?.any { "{牌}" in it } == true
        GameHand(cards, selected, canSelect) { i ->
            selected = when {
                i in selected -> selected - i
                kind == "mahjong" -> setOf(i)
                else -> selected + i
            }
        }
    }
    if (guide.isNotBlank()) {
        if (grid != null || hand != null) SpaceExplanation("本局规则与操作", guide)
        else Text(guide, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
    if (move != null) {
        val choices = scene.optJSONArray("moves")
        if (choices != null) MoveChoices(choices.labels(), selected, move)
        if (painting) return
        var manually by remember { mutableStateOf(grid == null && hand == null) }
        if (!manually && command.isBlank()) {
            TextButton(onClick = { manually = true }) { Text("输入动作指令") }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = command, onValueChange = { command = it.take(900) },
                    modifier = Modifier.weight(1f), shape = RoundedCornerShape(16.dp), maxLines = 4,
                    label = { Text(if (grid != null) "坐标或动作" else "本局动作") })
                Button(onClick = { move(command.trim()) }, enabled = command.isNotBlank() &&
                    !(scene.optString("mode") == "pair" && '-' !in command)) { Text("确认") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MoveChoices(choices: List<String>, selected: Set<Int>, move: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        choices.forEach { template ->
            val needsCards = template.contains("{牌}")
            val command = template.replace("{牌}", selected.sorted().joinToString(","))
            FilledTonalButton(onClick = { move(command) }, enabled = !needsCards || selected.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 14.dp)) {
                Text(if (needsCards && selected.isEmpty()) template.replace("{牌}", "选中牌") else command)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GameHand(hand: List<String>, selected: Set<Int>, playing: Boolean, toggle: (Int) -> Unit) {
    Text("手牌 · ${hand.size} 张" + if (selected.isEmpty()) "" else "    已选 ${selected.size} 张",
        style = MaterialTheme.typography.labelLarge)
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        hand.forEachIndexed { index, label ->
            val active = index + 1 in selected
            val shape = RoundedCornerShape(9.dp)
            val colors = MaterialTheme.colorScheme
            Column(Modifier.widthIn(min = 42.dp).heightIn(min = 60.dp).clip(shape)
                .background(if (active) colors.primary else colors.surfaceContainerLow)
                .border(if (active) 2.dp else 1.dp, if (active) colors.primary else colors.outlineVariant, shape)
                .clickable(enabled = playing) { toggle(index + 1) }.padding(5.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label, color = when {
                    active -> colors.onPrimary
                    label.contains('♥') || label.contains('♦') -> colors.error
                    else -> colors.onSurface
                }, style = MaterialTheme.typography.titleSmall)
                Text((index + 1).toString(), color = if (active) colors.onPrimary else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun GameBoard(kind: String, grid: JSONArray, terrain: JSONArray?, legal: JSONArray?,
                      command: String, enabled: Boolean, choose: (String) -> Unit) {
    val width = grid.getJSONArray(0).length()
    val rows = remember(grid) { List(grid.length()) { grid.getJSONArray(it).labels() } }
    val suggestions = remember(legal, command) {
        legal?.labels()?.mapNotNull { action ->
            if ('-' !in action) action else if (action.startsWith("$command-")) action.substringAfter('-').substringBefore('=') else null
        }?.toSet().orEmpty()
    }
    var zoom by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val unit = if (zoom) 44.dp else ((maxWidth - 8.dp) / (width + (if (kind == "halma") 1.5f else 1f))).coerceIn(14.dp, 72.dp)
        val labelSize = with(LocalDensity.current) { unit.times(.41f).coerceIn(8.dp, 12.dp).toSp() }
        Column(Modifier.clip(RoundedCornerShape(14.dp)).background(wood).horizontalScroll(rememberScrollState()).padding(4.dp)) {
            Row {
                Spacer(Modifier.size(unit))
                repeat(width) { x ->
                    Box(Modifier.size(unit), contentAlignment = Alignment.Center) {
                        Text(('A' + x).toString(), fontSize = labelSize, color = ink)
                    }
                }
            }
            rows.forEachIndexed { y, row ->
                Row {
                    Box(Modifier.size(unit), contentAlignment = Alignment.Center) {
                        Text((y + 1).toString(), fontSize = labelSize, color = ink)
                    }
                    if (kind == "halma" && y % 2 == 1) Spacer(Modifier.width(unit / 2))
                    row.forEachIndexed { x, value ->
                        val square = ('A' + x).toString() + (y + 1)
                        val ground = terrain?.optJSONArray(y)?.optString(x)
                        val chosen = square == command.substringBefore('-') || square == command.substringAfter('-')
                        if (kind == "halma" && value.isEmpty()) Spacer(Modifier.size(unit))
                        else GameSquare(kind, value, ground, unit, square, (x + y) % 2 == 0, chosen,
                            square in suggestions && enabled, enabled, choose)
                    }
                }
            }
        }
    }
    if (width >= 7) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (zoom) "横向滑动查看棋盘" else if (enabled) "点选位置后确认" else "可点放大查看",
            style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
        TextButton(onClick = { zoom = !zoom }) { Text(if (zoom) "完整棋盘" else "放大") }
    }
}

@Composable
private fun GameSquare(kind: String, value: String, terrain: String?, size: Dp, square: String,
                       even: Boolean, selected: Boolean, candidate: Boolean,
                       enabled: Boolean, choose: (String) -> Unit) {
    val ground = when {
        selected -> Color(0xFFFFB752)
        candidate -> Color(0xFFB2DAD1)
        terrain == "水" -> Color(0xFF9CD7EA)
        terrain == "穴" -> Color(0xFFDEAE8C)
        terrain == "陷" -> Color(0xFFF5CB7C)
        kind == "chess" && !even -> Color(0xFFB19974)
        kind == "reversi" -> Color(0xFF80B698)
        kind == "halma" -> Color(0xB0FFF5DB)
        else -> wood
    }
    val shape = if (kind == "halma") CircleShape else RoundedCornerShape(1.dp)
    val textSize = with(LocalDensity.current) { (size * .60f).coerceAtMost(34.dp).toSp() }
    Box(Modifier.size(size).clip(shape).background(ground)
        .border(if (selected) 2.dp else .5.dp, if (selected) redPiece else cellEdge, shape)
        .semantics { contentDescription = "$square $value" }
        .clickable(enabled = enabled) { choose(square) }, contentAlignment = Alignment.Center) {
        when {
            value == "·" || value.isEmpty() -> if (candidate) Box(Modifier.size(size * .28f).background(ink, CircleShape))
            value == "●" || value == "○" || value == "红" || value == "蓝" -> {
                val color = when (value) { "○" -> Color.White; "红" -> redPiece; "蓝" -> bluePiece; else -> ink }
                val diameter = size * (if (kind == "dots") .34f else .77f)
                Box(Modifier.size(diameter).background(color, CircleShape).border(.6.dp, cellEdge, CircleShape))
            }
            else -> {
                val color = when {
                    kind == "xiangqi" && value in "帅仕相俥傌炮兵" -> redPiece
                    value.startsWith("红") || value == "甲" -> redPiece
                    value.startsWith("蓝") || value == "乙" -> bluePiece
                    else -> ink
                }
                val label = if (kind == "jungle" && value.length > 1) value.takeLast(1) else value
                Text(label, color = color, fontSize = textSize, lineHeight = textSize, maxLines = 1, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
