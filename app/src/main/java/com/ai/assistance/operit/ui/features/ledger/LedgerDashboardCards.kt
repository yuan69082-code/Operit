package com.ai.assistance.operit.ui.features.ledger

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PersonOutline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.ledger.LedgerLoadState
import com.ai.assistance.operit.data.ledger.LedgerParticipation
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@Immutable
internal data class LedgerWalletColors(
    val background: List<Color>,
    val card: Color,
    val border: Color,
    val action: Color,
    val expense: Color,
    val income: Color,
    val debt: Color,
)

@Composable
internal fun ledgerWalletColors(): LedgerWalletColors {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) {
        val light = scheme.background.luminance() > .5f
        LedgerWalletColors(
            background = if (light) listOf(lerp(scheme.background, Color(0xFFFFE2D1), .45f),
                lerp(scheme.background, Color(0xFFFFF5E9), .35f), scheme.background)
                else listOf(scheme.background, scheme.surfaceContainerLow, scheme.background),
            card = scheme.surface.copy(alpha = if (light) .80f else .94f),
            border = if (light) lerp(scheme.outlineVariant, Color.White, .72f) else scheme.outlineVariant,
            action = if (light) lerp(scheme.primaryContainer, Color(0xFFFFD7B3), .55f) else scheme.primaryContainer,
            expense = if (light) Color(0xFF9C464E) else Color(0xFFFFAFB5),
            income = if (light) Color(0xFF536437) else Color(0xFFB8D99A),
            debt = if (light) Color(0xFF935922) else Color(0xFFF5C18E),
        )
    }
}

@Composable
internal fun LedgerBalanceCard(ready: LedgerLoadState.Ready, enabled: Boolean, onAccount: () -> Unit) {
    val text = ledgerTexts()
    val colors = ledgerWalletColors()
    Card(onClick = onAccount, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp), border = BorderStroke(1.dp, colors.border),
        colors = CardDefaults.cardColors(containerColor = colors.card)) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text.t("可用余额", "Available balance"), style = MaterialTheme.typography.titleMedium)
            Text(ledgerAmount(ready.projection.availableBalance), Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
            Text(text.t("账户总额 ${ledgerAmount(ready.projection.totalBalance)}", "Account total ${ledgerAmount(ready.projection.totalBalance)}"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text.t("愿望预留 ${ledgerAmount(ready.projection.totalReserved)}", "Reserved for wishes ${ledgerAmount(ready.projection.totalReserved)}"),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text.t("可用余额 = 账户总额 − 愿望预留 · 点这里管理账户",
                "Available = account total − wish reserves · Tap to manage accounts"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun LedgerSummaryCards(expenses: Long, income: Long, debt: Long, filter: String, enabled: Boolean,
                                onExpense: () -> Unit, onIncome: () -> Unit, onDebt: () -> Unit) {
    val text = ledgerTexts()
    val colors = ledgerWalletColors()
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val amountStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
    val widestAmount = listOf(expenses, income, debt).maxOf {
        measurer.measure(AnnotatedString(ledgerAmount(it)), amountStyle).size.width
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Use full-width cards when three columns would hide digits at this font scale.
        val threeColumns = with(density) { ((maxWidth - 16.dp) / 3 - 24.dp).toPx() } >= widestAmount
        if (threeColumns) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LedgerSummaryCard(text.t("支出", "Expense"), expenses, colors.expense, filter == "expense", enabled, Modifier.weight(1f), onExpense)
            LedgerSummaryCard(text.t("收入", "Income"), income, colors.income, filter == "income", enabled, Modifier.weight(1f), onIncome)
            LedgerSummaryCard(text.t("待还债务", "Debt owed"), debt, colors.debt, false, enabled, Modifier.weight(1f), onDebt)
        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LedgerSummaryCard(text.t("支出", "Expense"), expenses, colors.expense, filter == "expense", enabled, Modifier.fillMaxWidth(), onExpense)
            LedgerSummaryCard(text.t("收入", "Income"), income, colors.income, filter == "income", enabled, Modifier.fillMaxWidth(), onIncome)
            LedgerSummaryCard(text.t("待还债务", "Debt owed"), debt, colors.debt, false, enabled, Modifier.fillMaxWidth(), onDebt)
        }
    }
}

@Composable
private fun LedgerSummaryCard(label: String, amount: Long, accent: Color, isSelected: Boolean,
                              enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = ledgerWalletColors()
    Card(onClick = onClick, enabled = enabled, modifier = modifier.semantics { selected = isSelected },
        shape = RoundedCornerShape(22.dp), border = BorderStroke(if (isSelected) 2.dp else 1.dp,
            if (isSelected) accent else colors.border),
        colors = CardDefaults.cardColors(containerColor = colors.card)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Text(ledgerAmount(amount), Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, color = accent)
        }
    }
}

@Composable
internal fun LedgerParticipationStrip(participation: LedgerParticipation, enabled: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val text = ledgerTexts()
    val colors = ledgerWalletColors()
    val id = participation.assistantId
    var name by remember(id) { mutableStateOf<String?>(null) }
    var loading by remember(id) { mutableStateOf(id != null) }
    var failed by remember(id) { mutableStateOf(false) }
    LaunchedEffect(id) {
        if (id == null) return@LaunchedEffect
        try {
            name = withContext(Dispatchers.IO) {
                val manager = CharacterCardManager.getInstance(context)
                if (id in manager.characterCardListFlow.first()) manager.getCharacterCard(id).name else null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: Exception) {
            AppLogger.e("PersonalLedger", "Unable to read wallet participant name: ${problem.javaClass.simpleName}")
            failed = true
        } finally { loading = false }
    }
    val title = when {
        id == null -> text.t("主体参与", "Assistant participation")
        loading -> text.t("主体参与 · 正在读取名称", "Assistant · Reading name")
        failed -> text.t("主体参与 · 名称暂不可用", "Assistant · Name unavailable")
        name == null -> text.t("原绑定主体已不存在", "The bound assistant no longer exists")
        else -> text.t("$name · 一起记账", "$name · Keeping accounts together")
    }
    val subtitle = when {
        id == null -> text.t("尚未绑定 · 点开选择参与主体", "Not bound · Choose an assistant")
        !loading && !failed && name == null -> text.t("点开重新绑定或取消绑定", "Tap to replace or remove the binding")
        participation.notifyChanges -> text.t("变动合并提醒已开启", "Combined change reminders are on")
        else -> text.t("变动提醒已关闭", "Change reminders are off")
    }
    Card(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, colors.border), colors = CardDefaults.cardColors(containerColor = colors.card)) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(38.dp).background(colors.action, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.PersonOutline, contentDescription = null)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}
