package com.ai.assistance.operit.ui.features.chat.viewmodel

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PendingMessageConcurrencyTest {
    @Test fun manualAndAutomaticDeliveryRaceAndLateCallbacksHaveOneWinner() {
        val queue = PendingMessageQueueStore()
        val pool = Executors.newFixedThreadPool(6)
        try {
            repeat(20) {
                repeat(2) { queue.enqueue("a", "同一条原话", true) }
                val rows = queue.states.value.getValue("a").messages
                val first = rows.first().id
                val last = rows.last().id
                assertNotEquals(first, last)
                val start = CountDownLatch(1)
                val jobs = List(6) {
                    pool.submit<PendingMessageQueueStore.Handoff?> {
                        start.await()
                        queue.begin("a", first)
                    }
                }
                start.countDown()
                val attempt = jobs.mapNotNull { it.get(5, TimeUnit.SECONDS) }.single()
                assertEquals(rows, queue.states.value.getValue("a").messages)
                assertNull(queue.remove("a", first))
                assertTrue(queue.finish(attempt, false))
                assertEquals(rows, queue.states.value.getValue("a").messages)
                val retry = requireNotNull(queue.begin("a", first))
                assertFalse(queue.finish(attempt, true))
                assertNull(queue.begin("a", first))
                assertTrue(queue.finish(retry, true))
                assertFalse(queue.finish(retry, false))
                assertEquals(listOf(last), queue.states.value.getValue("a").messages.map { it.id })
                val next = requireNotNull(queue.begin("a", last))
                assertTrue(queue.finish(next, true))
                assertTrue(queue.states.value.getValue("a").messages.isEmpty())
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
