package com.ai.assistance.operit.ui.main.layout

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.ui.theme.LocalWarmIslandAppearance

private data class IslandTab(val tab: VioTab, val label: String, val icon: ImageVector)
private val islandTabs = listOf(
    IslandTab(VioTab.HOME, "首页", Icons.Outlined.Home),
    IslandTab(VioTab.CHAT, "聊天", Icons.Outlined.ChatBubbleOutline),
    IslandTab(VioTab.SPACE, "空间", Icons.Outlined.AutoAwesome),
    IslandTab(VioTab.TOOLS, "工具", Icons.Outlined.GridView),
    IslandTab(VioTab.LIFE, "生活", Icons.Outlined.WbSunny),
    IslandTab(VioTab.PRIVATE, "私域", Icons.Outlined.Lock),
    IslandTab(VioTab.MINE, "我的", Icons.Outlined.PersonOutline),
)

/** Selection is relief on the icon strokes, never a pill or a button under the label. */
@Composable
internal fun WarmIslandNavigation(selected: VioTab, onSelect: (VioTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(
        colors.surface.copy(alpha = .72f), colors.surface.copy(alpha = .94f))))
        .navigationBarsPadding().selectableGroup().padding(horizontal = 6.dp, vertical = 6.dp)) {
        islandTabs.forEach { item ->
            val active = item.tab == selected
            Column(Modifier.weight(1f).heightIn(min = 68.dp)
                .selectable(selected = active, role = Role.Tab, onClick = { onSelect(item.tab) })
                .padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ReliefNavigationIcon(item.icon, active)
                Text(item.label, color = if (active) colors.onSurface else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall, fontSize = 11.sp,
                    maxLines = 2, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun ReliefNavigationIcon(icon: ImageVector, selected: Boolean) {
    val painter = rememberVectorPainter(icon)
    val lift by animateDpAsState(if (selected) 2.dp else 0.dp, label = "navigation relief")
    val warm = LocalWarmIslandAppearance.current
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val body = if (warm) Color(0xFFEAD7BF) else MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(34.dp).offset(y = -lift)) {
        val iconSize = Size(27.dp.toPx(), 27.dp.toPx())
        val inset = (size.width - iconSize.width) / 2
        fun layer(dx: Float, dy: Float, tint: Color) {
            translate(inset + dx, inset + dy) {
                with(painter) { draw(iconSize, colorFilter = ColorFilter.tint(tint)) }
            }
        }
        if (selected) {
            layer(1.4.dp.toPx(), 2.8.dp.toPx(), ink.copy(alpha = .13f))
            layer(.8.dp.toPx(), 1.5.dp.toPx(), ink.copy(alpha = .28f))
            layer(-.7.dp.toPx(), -.8.dp.toPx(), Color.White.copy(alpha = .9f))
            layer(0f, 0f, body)
        } else layer(0f, 0f, ink)
    }
}
