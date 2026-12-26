package com.ai.assistance.operit.data.repository

import android.app.Application
import android.os.Environment
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.workflow.WorkflowScheduler
import com.ai.assistance.operit.data.model.TriggerNode
import com.ai.assistance.operit.data.model.Workflow
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WorkflowScheduleSaveTest {
    private val scheduler = mock<WorkflowScheduler>()
    private val context get() = RuntimeEnvironment.getApplication()
    private val id = UUID.randomUUID().toString()

    private fun repository() = WorkflowRepository(context, scheduler)

    private fun scheduled(name: String, minutes: Int = 30) = Workflow(
        id = id,
        name = name,
        nodes = listOf(TriggerNode(id = "clock", triggerType = "schedule",
            triggerConfig = mapOf("schedule_type" to "interval", "interval_ms" to (minutes * 60000L).toString())))
    )

    @Test fun rejectedCreationOrEnableCannotPublishAnActiveWorkflow() = runBlocking<Unit> {
        val repo = repository()
        val candidate = scheduled("待启用")
        whenever(scheduler.scheduleWorkflow(any(), any())).thenReturn(false)
        assertTrue(repo.createWorkflow(candidate).isFailure)
        assertNull(repository().getWorkflowById(id).getOrThrow())

        repo.createWorkflow(candidate.copy(enabled = false)).getOrThrow()
        assertTrue(repo.setWorkflowEnabled(id, true).isFailure)
        assertFalse(repository().getWorkflowById(id).getOrThrow()!!.enabled)
    }

    @Test fun rejectedReplacementPreservesThePreviousAppointmentAndFile() = runBlocking<Unit> {
        val active = AtomicReference<Workflow>()
        whenever(scheduler.scheduleWorkflow(any(), any())).thenAnswer { call ->
            val candidate = call.getArgument<Workflow>(0)
            if (candidate.name == "被拒绝的修改") false else {
                active.set(candidate)
                true
            }
        }
        val repo = repository()
        repo.createWorkflow(scheduled("原预约")).getOrThrow()
        assertTrue(repo.updateWorkflow(scheduled("被拒绝的修改", 45)).isFailure)
        assertEquals("原预约", repository().getWorkflowById(id).getOrThrow()!!.name)
        assertEquals("原预约", active.get().name)
        verify(scheduler, never()).cancelWorkflow(id)

        val replaced = repo.updateWorkflow(scheduled("确认的新预约", 60)).getOrThrow()
        assertEquals(replaced, repository().getWorkflowById(id).getOrThrow())
        assertEquals("确认的新预约", active.get().name)
    }

    @Test fun invalidChangeKeepsAnExistingBackupReadableWithoutReplacingTheQueue() = runBlocking<Unit> {
        val repo = repository()
        val original = scheduled("原来已生效")
        whenever(scheduler.scheduleWorkflow(any(), any())).thenReturn(true)
        repo.createWorkflow(original).getOrThrow()
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val file = File(downloads, "Operit/workflow/$id.json")
        val backup = File(file.parentFile, "${file.name}.bak")
        assertTrue("simulate a backup-only legacy definition", file.renameTo(backup))
        doThrow(IllegalArgumentException("合成校验拒绝")).whenever(scheduler)
            .validateSchedule(argThat { name == "非法时段" })

        assertTrue(repo.updateWorkflow(scheduled("非法时段", -1)).isFailure)
        assertEquals(original, repository().getWorkflowById(id).getOrThrow())
        verify(scheduler, never()).scheduleWorkflow(argThat { name == "非法时段" }, any())
        verify(scheduler, never()).cancelWorkflow(id)
    }

    @Test fun cancelFailureIsReportedForDisableAndDeleteBeforeTheFileDisappears() = runBlocking<Unit> {
        val repo = repository()
        whenever(scheduler.scheduleWorkflow(any(), any())).thenReturn(true)
        repo.createWorkflow(scheduled("保留旧预约")).getOrThrow()
        whenever(scheduler.cancelWorkflow(id)).thenAnswer { throw IllegalStateException("合成取消失败") }

        assertTrue(repo.setWorkflowEnabled(id, false).isFailure)
        assertTrue(repository().getWorkflowById(id).getOrThrow()!!.enabled)
        assertTrue(repo.deleteWorkflow(id).isFailure)
        assertEquals("保留旧预约", repository().getWorkflowById(id).getOrThrow()!!.name)
    }

    @Test fun removingTheScheduleTriggerCancelsTheExistingJob() = runBlocking<Unit> {
        val repo = repository()
        whenever(scheduler.scheduleWorkflow(any(), any())).thenReturn(true)
        repo.createWorkflow(scheduled("原预约")).getOrThrow()
        val manual = Workflow(id = id, name = "现在按需运行", nodes = listOf(TriggerNode(triggerType = "manual")))
        val saved = repo.updateWorkflow(manual).getOrThrow()
        verify(scheduler).cancelWorkflow(id)
        assertEquals(saved, repository().getWorkflowById(id).getOrThrow())
    }

    @Test fun savingManualWorkDoesNotRequireAScheduledJob() = runBlocking<Unit> {
        val repo = repository()
        val manual = Workflow(id = id, name = "按需运行", nodes = listOf(TriggerNode(triggerType = "manual")))
        repo.createWorkflow(manual).getOrThrow()
        assertEquals(manual, repository().getWorkflowById(id).getOrThrow())
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val persisted = File(downloads, "Operit/workflow/$id.json").readText()
        assertTrue(persisted.contains("\"createdAt\""))
        assertTrue(persisted.contains("\"updatedAt\""))
        verify(scheduler, never()).scheduleWorkflow(any(), any())
    }

    @Test fun recoveryDoesNotInventASaveTimeForAnUntaggedLegacyFile() = runBlocking<Unit> {
        repository().createWorkflow(Workflow(id = id)).getOrThrow()
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val file = File(downloads, "Operit/workflow/$id.json")
        val nodeType = TriggerNode::class.qualifiedName
        file.writeText("""{"id":"$id","nodes":[{"__type":"$nodeType","id":"clock","triggerType":"schedule",
            "triggerConfig":{"schedule_type":"cron","repeat":"false","cron_expression":"*/15 * * * *"}}]}""")
        whenever(scheduler.scheduleWorkflow(any(), eq(true))).thenReturn(false)
        assertFalse(repository().scheduleWorkflow(id, keepExisting = true))
        verify(scheduler).scheduleWorkflow(argThat { updatedAt == 0L && scheduledCronAt == null }, eq(true))
    }

    @Test fun oneShotCronKeepsItsTimeOnRenameAndChoosesAgainOnlyOnExplicitScheduling() = runBlocking<Unit> {
        val repo = repository()
        val first = 4_102_444_800_000L
        val afterEdit = first + 3_600_000L
        val afterRebook = afterEdit + 86_400_000L
        val dates = listOf(first, afterEdit, afterRebook).iterator()
        val registered = mutableListOf<Long?>()
        whenever(scheduler.getNextExecutionTime(any())).thenAnswer { call ->
            val candidate = call.getArgument<Workflow>(0)
            assertNull("a fresh selection cannot reuse the old appointment", candidate.scheduledCronAt)
            dates.next()
        }
        whenever(scheduler.scheduleWorkflow(any(), any())).thenAnswer { call ->
            registered.add(call.getArgument<Workflow>(0).scheduledCronAt)
            true
        }
        fun cron(expression: String) = TriggerNode(id = "clock", triggerType = "schedule",
            triggerConfig = mapOf("schedule_type" to "cron", "repeat" to "false", "cron_expression" to expression))
        val initial = Workflow(id = id, name = "原名", nodes = listOf(cron("0 9 * * *")))
        repo.createWorkflow(initial).getOrThrow()
        assertEquals(first, repository().getWorkflowById(id).getOrThrow()!!.scheduledCronAt)

        // An editor or older caller can send only the public fields it originally understood.
        repo.updateWorkflow(initial.copy(name = "新名字", scheduledCronAt = null)).getOrThrow()
        val renamed = repository().getWorkflowById(id).getOrThrow()!!
        assertEquals("新名字", renamed.name)
        assertEquals(first, renamed.scheduledCronAt)
        assertEquals(listOf(first), registered)

        repo.updateWorkflow(renamed.copy(nodes = listOf(cron("0 10 * * *")))).getOrThrow()
        assertEquals(afterEdit, repository().getWorkflowById(id).getOrThrow()!!.scheduledCronAt)

        assertTrue(repo.scheduleWorkflow(id, keepExisting = false))
        assertEquals(afterRebook, repository().getWorkflowById(id).getOrThrow()!!.scheduledCronAt)
        assertEquals(listOf(first, afterEdit, afterRebook), registered)
    }

    @Test fun aDisableThroughAnotherRepositoryCannotBeOvertakenByAnUnconfirmedEdit() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val active = AtomicReference<String?>()
        whenever(scheduler.scheduleWorkflow(any(), any())).thenAnswer { call ->
            val name = call.getArgument<Workflow>(0).name
            if (name == "等待队列确认") {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            active.set(name)
            true
        }
        whenever(scheduler.cancelWorkflow(id)).thenAnswer { active.set(null); Unit }
        val first = repository()
        val second = repository()
        first.createWorkflow(scheduled("初始")).getOrThrow()
        val edit = async(Dispatchers.IO) { first.updateWorkflow(scheduled("等待队列确认", 45)) }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val disable = async(Dispatchers.IO) {
            secondStarted.countDown()
            second.setWorkflowEnabled(id, false)
        }
        try {
            assertTrue(secondStarted.await(10, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        edit.await().getOrThrow()
        disable.await().getOrThrow()
        assertNull(active.get())
        val saved = repository().getWorkflowById(id).getOrThrow()!!
        assertEquals("等待队列确认", saved.name)
        assertFalse(saved.enabled)
    }
}
