package com.ai.assistance.operit.ui.features.ledger

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.ledger.LedgerCategoryTotal
import java.text.NumberFormat
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

private val categoryColors = listOf(Color(0xFFFFBB96), Color(0xFFE8ABA5), Color(0xFFB7C79F),
    Color(0xFFF2CE8C), Color(0xFFBEB4D7), Color(0xFFA4C8D0), Color(0xFFC9B397), Color(0xFFD8A5C0))

internal fun ledgerCategoryLabel(category: String, text: LedgerTexts): String =
    if (category.isEmpty()) text.t("未分类（未填写）", "Uncategorized (blank)") else category

/** The full period remains the chart denominator; selection only filters the entries below. */
@Composable
internal fun LedgerCategoryChart(rows: List<LedgerCategoryTotal>, income: Boolean, selectedCategory: String?,
                                 enabled: Boolean, onSelect: (String?) -> Unit) {
    val text = ledgerTexts()
    val colors = ledgerWalletColors()
    val total = rows.sumOf { it.amountCents }
    val label = if (income) text.t("收入", "Income") else text.t("支出", "Expense")
    val density = LocalDensity.current
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp), border = BorderStroke(1.dp, colors.border),
        colors = CardDefaults.cardColors(containerColor = colors.card)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (income) text.t("收入分类", "Income categories") else text.t("支出分类", "Expense categories"),
                    Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (selectedCategory != null) TextButton(enabled = enabled, onClick = { onSelect(null) }) {
                    Text(text.t("清除分类", "Clear category"))
                }
            }
            if (total == 0L) {
                Text(if (income) text.t("这段时间还没有收入。", "No income in this period.")
                    else text.t("这段时间还没有支出。", "No expenses in this period."),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                // Keep the exact total outside the ring so large amounts and font sizes remain readable.
                Text(text.t("所选期间$label ${ledgerAmount(total)}", "$label in this period ${ledgerAmount(total)}"),
                    Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val sideBySide = maxWidth >= 300.dp && density.fontScale <= 1.15f && rows.size <= 6
                    if (sideBySide) Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        LedgerDonut(rows, total, label, selectedCategory, enabled, Modifier.size(134.dp), onSelect)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            rows.forEachIndexed { index, row ->
                                LedgerCategoryLegend(row, total, index, selectedCategory == row.category, enabled) {
                                    onSelect(if (selectedCategory == row.category) null else row.category)
                                }
                            }
                        }
                    } else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LedgerDonut(rows, total, label, selectedCategory, enabled, Modifier.size(200.dp), onSelect)
                        rows.forEachIndexed { index, row ->
                            LedgerCategoryLegend(row, total, index, selectedCategory == row.category, enabled) {
                                onSelect(if (selectedCategory == row.category) null else row.category)
                            }
                        }
                    }
                }
                Text(text.t("点圆环或分类查看明细，再点一次取消。", "Tap a slice or category to filter entries; tap again to clear."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun LedgerDonut(rows: List<LedgerCategoryTotal>, total: Long, label: String, selectedCategory: String?,
                        enabled: Boolean, modifier: Modifier, onSelect: (String?) -> Unit) {
    val onSelectNow by rememberUpdatedState(onSelect)
    val text = ledgerTexts()
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().clearAndSetSemantics { }.pointerInput(rows, total, selectedCategory, enabled) {
            if (enabled) detectTapGestures { point ->
                val dx = point.x - size.width / 2f
                val dy = point.y - size.height / 2f
                val outer = min(size.width, size.height) * .46f
                val inner = outer * .61f
                if (hypot(dx, dy) in inner..outer) {
                    val angle = (Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 450.0) % 360.0
                    var cumulative = 0L
                    for (row in rows) {
                        cumulative += row.amountCents
                        if (angle < cumulative.toDouble() / total.toDouble() * 360.0) {
                            onSelectNow(if (selectedCategory == row.category) null else row.category)
                            break
                        }
                    }
                }
            }
        }) {
            val outer = size.minDimension * .46f
            val inner = outer * .61f
            val radius = (outer + inner) / 2f
            val origin = Offset(center.x - radius, center.y - radius)
            var cumulative = 0L
            rows.forEachIndexed { index, row ->
                val start = cumulative.toDouble() / total.toDouble() * 360.0
                cumulative += row.amountCents
                val end = cumulative.toDouble() / total.toDouble() * 360.0
                val color = categoryColors[index % categoryColors.size]
                drawArc(color = color.copy(alpha = if (selectedCategory == null || selectedCategory == row.category) 1f else .32f),
                    startAngle = (start - 90.0).toFloat(), sweepAngle = (end - start).toFloat(), useCenter = false,
                    topLeft = origin, size = Size(radius * 2f, radius * 2f), style = Stroke(width = outer - inner))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            Text(text.t("${rows.size} 类", "${rows.size} categories"), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LedgerCategoryLegend(row: LedgerCategoryTotal, total: Long, index: Int, isSelected: Boolean,
                                 enabled: Boolean, onClick: () -> Unit) {
    val text = ledgerTexts()
    val fraction = row.amountCents.toDouble() / total.toDouble()
    val percentage = if (fraction < .001) "<0.1%" else NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 }.format(fraction)
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
        .background(if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
        .selectable(selected = isSelected, enabled = enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(10.dp).background(categoryColors[index % categoryColors.size], CircleShape))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(ledgerCategoryLabel(row.category, text), style = MaterialTheme.typography.bodyMedium)
            Text("${ledgerAmount(row.amountCents)} · $percentage", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (isSelected) Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
    }
}
