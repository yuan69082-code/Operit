package com.ai.assistance.operit.core.workflow

import android.content.Context
import androidx.work.*
import com.ai.assistance.operit.data.model.TriggerNode
import com.ai.assistance.operit.data.model.Workflow
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class StaleWorkflowScheduleException : Exception("Workflow schedule has changed")

/** WorkManager owns each schedule under the same unique name used by older releases. */
class WorkflowScheduler(
    private val context: Context,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> TimeZone = TimeZone::getDefault,
) {
    companion object {
        const val SCHEDULE_TYPE_INTERVAL = "interval"
        const val SCHEDULE_TYPE_SPECIFIC_TIME = "specific_time"
        const val SCHEDULE_TYPE_CRON = "cron"
        const val CONFIG_SCHEDULE_TYPE = "schedule_type"
        const val CONFIG_INTERVAL_MS = "interval_ms"
        const val CONFIG_SPECIFIC_TIME = "specific_time"
        const val CONFIG_CRON_EXPRESSION = "cron_expression"
        const val CONFIG_REPEAT = "repeat"
        const val CONFIG_END_TIME = "end_time"
        const val CONFIG_ENABLED = "enabled"
        const val KEY_TRIGGER_NODE_ID = "trigger_node_id"
        internal const val KEY_CALENDAR_CRON = "calendar_cron"
        internal const val KEY_SCHEDULE_IDENTITY = "schedule_identity"
        private const val IDENTITY_PREFIX = "workflow-schedule:"
        private const val MIN_PERIOD = 15 * 60_000L

        internal fun trigger(workflow: Workflow): TriggerNode? =
            workflow.nodes.filterIsInstance<TriggerNode>().firstOrNull { it.triggerType == "schedule" }

        internal fun identity(node: TriggerNode, scheduledCronAt: Long? = null): String {
            val fields = listOf(node.id) + node.triggerConfig.toSortedMap().flatMap { listOf(it.key, it.value) } +
                listOfNotNull(scheduledCronAt?.toString())
            val encoded = fields.joinToString("") { "${it.length}:$it" }
            return IDENTITY_PREFIX + UUID.nameUUIDFromBytes(encoded.toByteArray(Charsets.UTF_8))
        }

        // Only the explicit false value means "cancel". A typo must leave the current work intact.
        internal fun enabled(workflow: Workflow): Boolean = workflow.enabled &&
            trigger(workflow)?.triggerConfig?.let { flag(it, CONFIG_ENABLED, true) } == true

        // +440 enqueued only the first occurrence when a minute step was too short for periodic work.
        private fun oneShot(config: Map<String, String>, period: Long?): Boolean =
            !flag(config, CONFIG_REPEAT, true) || (period != null && period < MIN_PERIOD)

        internal fun isOneShotCron(node: TriggerNode?): Boolean {
            val config = node?.triggerConfig ?: return false
            if (config[CONFIG_SCHEDULE_TYPE] != SCHEDULE_TYPE_CRON) return false
            // Only the fixed period matters here. The selected date is computed by timing().
            val period = config[CONFIG_CRON_EXPRESSION]?.let { WorkflowCron.next(it, 0L)?.fixedIntervalMillis }
            return oneShot(config, period)
        }

        private fun flag(config: Map<String, String>, key: String, default: Boolean): Boolean =
            when (config[key]?.lowercase(Locale.ROOT)) {
                null -> default
                "true" -> true
                "false" -> false
                else -> throw IllegalArgumentException("Invalid schedule parameter: $key")
            }

        internal fun parseDateTime(value: String, zone: TimeZone = TimeZone.getDefault()): Long? {
            for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd")) {
                val parser = SimpleDateFormat(pattern, Locale.getDefault()).apply {
                    timeZone = zone
                    isLenient = false
                }
                val position = ParsePosition(0)
                val date = parser.parse(value, position)
                if (date != null && position.index == value.length) return date.time
            }
            return null
        }
    }

    private val workManager by lazy { WorkManager.getInstance(context.applicationContext) }

    private data class Timing(val at: Long, val period: Long? = null, val calendarCron: String? = null)

    private fun timing(config: Map<String, String>, from: Long, scheduledCronAt: Long? = null): Timing {
        return when (val type = config[CONFIG_SCHEDULE_TYPE]) {
            SCHEDULE_TYPE_INTERVAL -> {
                val ms = requireNotNull(config[CONFIG_INTERVAL_MS]?.toLongOrNull()) { "Invalid interval_ms" }
                require(ms > 0 && flag(config, CONFIG_REPEAT, true)) { "Interval must be positive and repeating" }
                val period = (ms / 60_000L).coerceAtLeast(15) * 60_000L
                Timing(Math.addExact(from, period), period)
            }
            SCHEDULE_TYPE_SPECIFIC_TIME -> {
                val at = requireNotNull(config[CONFIG_SPECIFIC_TIME]?.let { parseDateTime(it, zone()) }) { "Invalid specific_time" }
                require(at >= from) { "Scheduled time is in the past" }
                Timing(at)
            }
            SCHEDULE_TYPE_CRON -> {
                val expression = requireNotNull(config[CONFIG_CRON_EXPRESSION]) { "Missing cron_expression" }
                val next = requireNotNull(WorkflowCron.next(expression, from, zone())) { "Invalid or unsupported cron_expression: $expression" }
                val period = next.fixedIntervalMillis
                if (oneShot(config, period)) {
                    val at = scheduledCronAt ?: next.atMillis
                    require(at >= from) { "Scheduled cron occurrence is in the past" }
                    return Timing(at)
                }
                if (period == null) Timing(next.atMillis, TimeUnit.DAYS.toMillis(1), expression)
                else Timing(next.atMillis, period)
            }
            else -> throw IllegalArgumentException("Unknown schedule_type: $type")
        }
    }

    internal fun validateSchedule(workflow: Workflow) {
        timing(requireNotNull(trigger(workflow)).triggerConfig, now(), workflow.scheduledCronAt)
    }

    fun getNextExecutionTime(workflow: Workflow): Long? = try {
        if (enabled(workflow)) timing(requireNotNull(trigger(workflow)).triggerConfig, now(), workflow.scheduledCronAt).at else null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    suspend fun scheduleWorkflow(workflow: Workflow, keepExisting: Boolean = false): Boolean {
        if (!enabled(workflow)) return false
        val node = requireNotNull(trigger(workflow))
        val name = "workflow_" + workflow.id
        // On restart a due one-shot may already be queued. Keep its identity, backoff and original due time.
        val identity = identity(node, workflow.scheduledCronAt)
        val history = if (keepExisting) workManager.getWorkInfosForUniqueWork(name).await() else emptyList()
        val active = history.filter { !it.state.isFinished }
        if (active.any { work -> work.tags.none { it.startsWith(IDENTITY_PREFIX) } || identity in work.tags }) return true
        if (active.isEmpty() && history.isNotEmpty() && isOneShotCron(node) && history.any {
                identity in it.tags && (it.state == WorkInfo.State.SUCCEEDED || it.state == WorkInfo.State.FAILED)
            }) return false
        // If the process died between queue acknowledgement and file publication, reconcile the
        // tagged queue entry with the recovered file. Untagged +438 requests keep their due time.
        val keep = keepExisting && active.isEmpty()
        val from = now()
        val onceAt = if (keepExisting && isOneShotCron(node)) {
            // For a released definition without a pinned date, reconstruct at most its original
            // upcoming slot. Recalculating from today's clock would resurrect a completed one-shot.
            val at = workflow.scheduledCronAt ?: workflow.updatedAt.takeIf { it > 0L }?.let {
                timing(node.triggerConfig, it).at
            } ?: return false
            if (at < from) return false
            at
        } else workflow.scheduledCronAt
        val plan = timing(node.triggerConfig, from, onceAt)
        val input = Data.Builder().putString(WorkflowWorker.KEY_WORKFLOW_ID, workflow.id).putString(KEY_SCHEDULE_IDENTITY, identity)
            .putString(KEY_TRIGGER_NODE_ID, node.id).apply {
                plan.calendarCron?.let { putString(KEY_CALENDAR_CRON, it) }
            }.build()
        val delay = plan.at - from
        if (plan.period == null) {
            val request = OneTimeWorkRequestBuilder<WorkflowWorker>()
                .setInputData(input).addTag(workflow.id).addTag(identity)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
            workManager.enqueueUniqueWork(name, if (keep) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE, request).await()
        } else {
            val builder = periodicBuilder(workflow.id, input, plan.period)
            if (plan.calendarCron != null) builder.setNextScheduleTimeOverride(plan.at)
            else if (node.triggerConfig[CONFIG_SCHEDULE_TYPE] == SCHEDULE_TYPE_CRON) builder.setInitialDelay(delay, TimeUnit.MILLISECONDS)
            val policy = if (keep) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
            workManager.enqueueUniquePeriodicWork(name, policy, builder.build()).await()
        }
        return true
    }

    private fun periodicBuilder(workflowId: String, input: Data, period: Long) =
        PeriodicWorkRequestBuilder<WorkflowWorker>(period, TimeUnit.MILLISECONDS)
            .setInputData(input).addTag(workflowId).addTag(requireNotNull(input.getString(KEY_SCHEDULE_IDENTITY)))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)

    /** A late weekday wake-up must not run Friday's action on Saturday. */
    internal fun calendarDueToday(expression: String): Boolean {
        val current = now()
        val timeZone = zone()
        val today = Calendar.getInstance(timeZone).apply {
            timeInMillis = current
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val first = requireNotNull(WorkflowCron.next(expression, today.timeInMillis - 1, timeZone))
        return first.atMillis <= current
    }

    /** Update this running periodic request by UUID; an older worker cannot replace or recreate a newer schedule. */
    internal suspend fun advanceCalendar(workId: UUID, workflowId: String, input: Data, expression: String) {
        val next = requireNotNull(WorkflowCron.next(expression, now(), zone()))
        val request = periodicBuilder(workflowId, input, TimeUnit.DAYS.toMillis(1))
            .setId(workId).setNextScheduleTimeOverride(next.atMillis).build()
        check(workManager.updateWork(request).await() != WorkManager.UpdateResult.NOT_APPLIED) { "Calendar schedule was no longer active" }
    }

    suspend fun cancelWorkflow(workflowId: String) {
        workManager.cancelUniqueWork("workflow_" + workflowId).await()
    }

    suspend fun isWorkflowScheduled(workflowId: String): Boolean =
        workManager.getWorkInfosForUniqueWork("workflow_" + workflowId).await().any { !it.state.isFinished }
}
