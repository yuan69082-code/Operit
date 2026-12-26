package com.ai.assistance.operit.core.workflow

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import com.ai.assistance.operit.data.repository.WorkflowRepository

/**
 * WorkManager Worker for executing workflows in the background
 * 
 * This worker is scheduled by WorkflowScheduler to execute workflows
 * at specified times or intervals.
 */
class WorkflowWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "WorkflowWorker"
        const val KEY_WORKFLOW_ID = "workflow_id"
        const val KEY_TRIGGER_NODE_ID = "trigger_node_id"
    }

    override suspend fun doWork(): Result {
        val workflowId = inputData.getString(KEY_WORKFLOW_ID)
        val triggerNodeId = inputData.getString(KEY_TRIGGER_NODE_ID)
        
        if (workflowId.isNullOrBlank()) {
            AppLogger.e(TAG, "Workflow ID is missing from input data")
            return Result.failure()
        }

        AppLogger.d(TAG, "Executing scheduled workflow: $workflowId, trigger: $triggerNodeId")

        return try {
            val calendar = inputData.getString(WorkflowScheduler.KEY_CALENDAR_CRON)
            val scheduler = WorkflowScheduler(applicationContext)
            if (calendar != null && !scheduler.calendarDueToday(calendar)) {
                scheduler.advanceCalendar(id, workflowId, inputData, calendar)
                return Result.success()
            }

            val repository = WorkflowRepository(applicationContext)
            val result = repository.triggerWorkflow(workflowId, triggerNodeId,
                scheduleIdentity = inputData.getString(WorkflowScheduler.KEY_SCHEDULE_IDENTITY))
            if (result.exceptionOrNull() is StaleWorkflowScheduleException) {
                // Cancel this obsolete request only. A replacement has its own UUID.
                WorkManager.getInstance(applicationContext).cancelWorkById(id).await()
                return Result.failure()
            }
            
            if (result.exceptionOrNull() is WorkflowExecutionRetryableException) {
                AppLogger.w(TAG, "Workflow runtime is not ready; WorkManager will retry: ${result.exceptionOrNull()?.message}")
                return Result.retry()
            }
            // A terminal workflow failure belongs to this occurrence. The next weekday still exists.
            if (calendar != null) scheduler.advanceCalendar(id, workflowId, inputData, calendar)

            if (result.isSuccess) {
                AppLogger.d(TAG, "Workflow execution succeeded: ${result.getOrNull()}")
                Result.success()
            } else {
                AppLogger.e(TAG, "Workflow execution failed: ${result.exceptionOrNull()?.message}")
                Result.failure()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error executing workflow", e)
            Result.failure()
        }
    }
}

