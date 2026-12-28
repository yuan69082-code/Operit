package com.ai.assistance.operit.ui.features.chat.components

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.stats.ChatTurnUsage
import com.ai.assistance.operit.data.stats.ChatUsageEvidence
import java.math.BigInteger

private fun shown(count: Number, complete: Boolean, lowerBound: Boolean = false): String = when {
    complete -> count.toString()
    !lowerBound -> "≈$count"
    count.toLong() == 0L -> "?"
    else -> "≥$count"
}

private fun Context.reported(value: Long, reports: Int, steps: Int, exact: Boolean): String = when {
    reports == 0 -> getString(R.string.turn_usage_missing_all, steps)
    reports < steps -> getString(R.string.turn_usage_missing, value, steps - reports, steps)
    exact -> value.toString()
    else -> "≥$value"
}

internal fun Context.turnSummary(message: ChatMessage, usage: ChatTurnUsage?): String {
    val steps = usage?.steps.orEmpty()
    val hasUnsplit = steps.any { it.unsplitTotal != null }
    val total = if (hasUnsplit) steps.fold(BigInteger.ZERO) { sum, step ->
        sum + (step.unsplitTotal?.toBigInteger() ?: (step.input.toBigInteger() + step.output.toBigInteger()))
    } else BigInteger.valueOf(message.inputTokens) + BigInteger.valueOf(message.outputTokens)
    val input = usage?.exactInput == true
    val output = usage?.exactOutput == true
    val exactTotal = if (hasUnsplit) steps.all { it.unsplitTotal != null || (it.reportedInput && it.reportedOutput) }
        else input && output
    val counts = getString(R.string.turn_usage_total, shown(total, exactTotal),
        shown(message.inputTokens, input, hasUnsplit && steps.all { it.reportedInput || it.unsplitTotal != null }),
        shown(message.outputTokens, output, hasUnsplit && steps.all { it.reportedOutput || it.unsplitTotal != null }))
    val read = when {
        usage != null -> reported(usage.reads, usage.readReports, usage.steps.size, usage.exactReads)
        message.cachedInputTokens !in 0..message.inputTokens -> getString(R.string.turn_usage_absent)
        else -> getString(R.string.turn_usage_legacy, message.cachedInputTokens)
    }
    // A legacy zero can also be a field default. Only verified, fully covered
    // input and read counts can support a percentage for the whole turn.
    val share = if (usage != null && usage.messageCache >= 0 && usage.input > 0)
        " · " + getString(R.string.turn_usage_fraction, formatCacheHitRate(usage.messageCache, usage.input))
    else ""
    return counts + " · " + getString(R.string.turn_usage_read, read) + share
}

internal fun Context.turnCoverage(usage: ChatTurnUsage): List<String> = buildList {
    add(getString(R.string.turn_usage_coverage, usage.usageReports, usage.readReports, usage.steps.size))
    val tools = usage.toolInput
    if (tools != null && tools > 0L) {
        add(getString(R.string.turn_usage_tools, tools))
        val prompt = usage.input - tools
        if (usage.messageCache in 0..prompt && prompt > 0L) {
            add(getString(R.string.turn_usage_prompt, usage.reads, prompt, formatCacheHitRate(usage.reads, prompt)))
        }
    }
    if (usage.readReports < usage.steps.size) {
        usage.coveredInput?.let { covered ->
            add(getString(R.string.turn_usage_sample, usage.reads, covered, formatCacheHitRate(usage.reads, covered)))
        }
    }
    val upper = usage.maxReads
    if (upper != null && usage.input > 0) {
        add(getString(R.string.turn_usage_interval, formatCacheHitRate(usage.reads, usage.input),
            formatCacheHitRate(upper, usage.input, upperBound = true)))
    } else {
        add(getString(if (usage.messageCache >= 0 && usage.input > 0)
            R.string.turn_usage_scope else R.string.turn_usage_no_ratio))
    }
    if (usage.exactWrites && usage.writes > 0 && usage.steps.all { it.write == 0L || it.oneHourWrite != null }) {
        val longer = usage.steps.sumOf { it.oneHourWrite ?: 0L }
        add(getString(R.string.turn_usage_ttl, usage.writes - longer, longer))
    }
}

private data class Summary(val text: String, val usage: ChatTurnUsage?, val loading: Boolean)

@Composable
private fun rememberSummary(chatId: String?, message: ChatMessage): Summary {
    val context = LocalContext.current
    val receipt = remember(chatId, message.sentAt, message.inputTokens, message.outputTokens,
        message.cachedInputTokens, message.selectedVariantIndex) {
        mutableStateOf<ChatTurnUsage?>(null)
    }
    val loading = remember(receipt) { mutableStateOf(chatId != null && message.sentAt > 0) }
    LaunchedEffect(receipt) {
        if (chatId != null) receipt.value = ChatUsageEvidence.read(context, chatId, message)
        loading.value = false
    }
    val usage = receipt.value
    val summary = if (loading.value) stringResource(R.string.turn_usage_loading)
        else context.turnSummary(message, usage)
    return Summary(summary, usage, loading.value)
}

@Composable
internal fun chatUsageSummary(chatId: String, message: ChatMessage): String =
    rememberSummary(chatId, message).text

@Composable
internal fun ChatUsageDetails(chatId: String?, message: ChatMessage) {
    val (summary, usage, loading) = rememberSummary(chatId, message)
    val context = LocalContext.current
    val label = MaterialTheme.typography.labelMedium
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.message_info_token_summary), style = label, color = muted)
        if (loading) {
            Text(summary, style = label, color = muted)
            return@Column
        }
        if (usage == null && message.inputTokens == 0L && message.outputTokens == 0L &&
            message.cachedInputTokens <= 0L) {
            Text(stringResource(R.string.turn_usage_none))
            return@Column
        }
        Text(summary, style = MaterialTheme.typography.bodyMedium)
        if (usage == null) {
            Text(stringResource(R.string.turn_usage_unavailable), style = label, color = muted)
            return@Column
        }
        val count = usage.steps.size
        val written = context.reported(usage.writes, usage.writeReports, count, usage.exactWrites)
        Text(stringResource(R.string.turn_usage_write, written), style = MaterialTheme.typography.bodyMedium)
        context.turnCoverage(usage).forEach { Text(it, style = label, color = muted) }
        Text(stringResource(R.string.turn_usage_notes), style = label, color = muted)
        if (count > 1) {
            val open = remember(usage) { mutableStateOf(false) }
            TextButton(onClick = { open.value = !open.value }) {
                Text(if (open.value) stringResource(R.string.turn_usage_hide)
                    else stringResource(R.string.turn_usage_show, count))
            }
            if (open.value) {
                val unknown = stringResource(R.string.turn_usage_unknown)
                usage.steps.forEachIndexed { index, step ->
                    val stepLabel = if (step.repair) R.string.turn_usage_repair else R.string.turn_usage_step
                    Text(stringResource(stepLabel, index + 1,
                        shown(step.input, step.reportedInput, step.unsplitTotal != null),
                        shown(step.output, step.reportedOutput, step.unsplitTotal != null)),
                        style = MaterialTheme.typography.bodyMedium)
                    if (!step.usageReceived) {
                        Text(stringResource(R.string.turn_usage_no_usage), style = label, color = muted)
                    } else {
                        Text(stringResource(R.string.turn_usage_read, step.read?.toString() ?: unknown) + " · " +
                            stringResource(R.string.turn_usage_write, step.write?.toString() ?: unknown),
                            style = label, color = muted)
                        val longer = step.oneHourWrite
                        if (longer != null && step.write != null && step.write > 0) {
                            Text(stringResource(R.string.turn_usage_ttl, step.write - longer, longer),
                                style = label, color = muted)
                        }
                    }
                }
            }
        }
    }
}
