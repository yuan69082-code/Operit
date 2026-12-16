package com.ai.assistance.operit.api.chat.enhance

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.api.chat.llmprovider.AIService
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.util.stream.stream
import org.mockito.Mockito
import com.ai.assistance.operit.api.chat.llmprovider.HttpStatusCodeException
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ModelRoutesTest {
    private val a = RouteTarget("a", "one")
    private val b = RouteTarget("b", "two")
    private val c = RouteTarget("a", "three")
    private class Http(override val statusCode: Int) : IOException(), HttpStatusCodeException

    @Test fun retriesThenSkipsRejectedKeyAndRestoresOriginalPriorityAfterCooldown(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val owner = java.util.UUID.randomUUID().toString()
        val store = ModelRoutes(context, owner)
        assertTrue(store.order(RouteUse.CHAT).isEmpty())
        val order = listOf(a, b, c)
        store.save(RouteUse.COMMON, RouteSetting(RouteMode.CUSTOM, order))
        store.save(RouteUse.SUBJECT, RouteSetting(RouteMode.CUSTOM, listOf(c, a)))
        store.save(RouteUse.REPAIR, RouteSetting(RouteMode.OFF, emptyList()))
        val calls = mutableListOf<RouteTarget>()
        val notices = mutableListOf<String>()
        val pauses = mutableListOf<Long>()
        suspend fun execute(now: Long) {
            val cfg = ModelRoutes(context, owner)
            RoutePolicy.run(cfg.order(RouteUse.CHAT), { cfg.until(it) <= now }, { cfg.cool(it, now) },
                { false }, { notices.add(it) }, { pauses.add(it) }) { target ->
                calls.add(target)
                if (now == 100L && target == a) throw IOException("outer", Http(503))
                if (now == 100L && target == b) throw Http(401)
            }
        }
        execute(100L)
        assertEquals(listOf(a, a, a, b, c), calls)
        assertEquals(4, notices.size)
        assertEquals(listOf(1000L, 2000L), pauses)
        calls.clear()
        execute(600099L)
        execute(600100L)
        assertEquals(listOf(c, a), calls)
        assertEquals(order, store.order(RouteUse.CHAT))
        assertEquals(listOf(c, a), store.order(RouteUse.SUBJECT))
        assertTrue(store.order(RouteUse.REPAIR).isEmpty())
        assertTrue(ModelRoutes(context, owner + "-other").order(RouteUse.CHAT).isEmpty())
    }

    @Test fun cancellationValidationAndPartialStreamsNeverReplay(): Unit = runBlocking {
        for ((error, emitted) in listOf(CancellationException() to false, Http(400) to false,
            IllegalArgumentException("schema") to false, IOException("partial") to true)) {
            var calls = 0
            try {
                RoutePolicy.run(listOf(a, b), { true }, { fail() }, { emitted }, { fail() }, { fail() }) {
                    calls++
                    throw error
                }
                fail()
            } catch (actual: Exception) {
                assertSame(error, actual)
            }
            assertEquals(1, calls)
        }
        for (code in listOf(401, 402, 403)) {
            assertEquals(RoutePolicy.Decision.NEXT, RoutePolicy.decide(IOException("wrapped", Http(code)), false))
        }
    }

    @Test fun routedStreamDisablesInnerRetriesAndClosesBothLeases(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = ModelRoutes(context, java.util.UUID.randomUUID().toString())
        val sent = mutableListOf<RouteTarget>()
        val closed = mutableListOf<RouteTarget>()
        fun lease(target: RouteTarget): MultiServiceManager.ServiceLease {
            val service = Mockito.mock(AIService::class.java) { call ->
                if (call.method.name == "sendMessage") {
                    assertEquals(false, call.arguments[10])
                    sent.add(target)
                    stream<String> {
                        if (target == a) throw Http(402)
                        emit("成功")
                    }
                } else Mockito.RETURNS_DEFAULTS.answer(call)
            }
            return MultiServiceManager.ServiceLease({ closed.add(target) }, service,
                ModelConfigData(target.configId, "模拟", modelName = target.model), emptyList())
        }
        val service = OrderedModelService(RouteUse.CHAT, store, listOf(a, b), a, lease(a)) { lease(it) }
        val output = StringBuilder()
        try {
            service.sendMessage(context).collect { output.append(it) }
            assertEquals("成功", output.toString())
            assertEquals(listOf(a, b), sent)
            assertEquals(b, service.activeTarget)
        } finally {
            service.closeAll()
        }
        assertEquals(listOf(a, b), closed)
    }

    @Test fun exhaustedRoutesStopAndDoNotSpinWhileCooling(): Unit = runBlocking {
        val cooling = mutableSetOf<RouteTarget>()
        var calls = 0
        repeat(2) {
            try {
                RoutePolicy.run(listOf(a, b), { it !in cooling }, { cooling.add(it) }, { false }, {}, {}) {
                    calls++
                    throw Http(429)
                }
                fail()
            } catch (_: IllegalStateException) { }
            assertEquals(6, calls)
        }
    }
}
