package com.ai.assistance.operit.data.mcp.plugins

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.mcp.McpRuntimeDescriptor
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RemoteMcpReplayTest {
    @Test(timeout = 30_000) fun streamableHttpDoesNotResendAnAppend() = checkTransport("httpStream")
    @Test(timeout = 30_000) fun legacySseDoesNotResendAnAppend() = checkTransport("sse")

    private fun checkTransport(mode: String): Unit = runBlocking {
        val notes = NotesServer(mode == "sse")
        val session = RemoteMcpRuntimeSession("notes", McpRuntimeDescriptor.Remote(notes.url, mode, null, emptyMap()))
        try {
            assertTrue(session.connect())
            assertTrue("The SSE listener has its own connection", notes.listening.await(5, TimeUnit.SECONDS))
            assertTrue(session.listTools().isEmpty()) // Warm the POST connection before testing its recovery.
            assertTrue(session.listTools().isEmpty())
            assertEquals("The dropped discovery POST can still retry", 3, notes.listRequests.get())
            assertTrue(session.callTool("append", emptyMap()).success)
            assertEquals(1, notes.entries.get())

            val reported = session.callTool("append-then-error", emptyMap())
            assertFalse(reported.success)
            assertTrue(reported.toolReportedError)
            assertTrue(reported.errorMessage.orEmpty().contains("error after append"))
            assertEquals(2, notes.entries.get())

            val failure = runCatching { session.callTool("append-then-drop", emptyMap()) }.exceptionOrNull()
            assertNotNull("No tool receipt was returned", failure)
            assertFalse(failure is CancellationException)
            assertEquals("A single call with a lost reply must append only once", 3, notes.entries.get())
        } finally {
            try { session.close() } finally { notes.close() }
        }
    }

    private class NotesServer(private val legacySse: Boolean) : AutoCloseable {
        val entries = AtomicInteger()
        val listRequests = AtomicInteger()
        val listening = CountDownLatch(1)
        private val events = LinkedBlockingQueue<String>()
        private val workers = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = workers
            createContext("/") { exchange -> try { handle(exchange) } finally { exchange.close() } }
            start()
        }
        val url get() = "http://127.0.0.1:${server.address.port}/mcp"

        private fun handle(exchange: HttpExchange) {
            if (exchange.requestMethod == "GET") {
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                val greeting = if (legacySse) "event: endpoint\ndata: /messages\n\n" else ": connected\n\n"
                val out = exchange.responseBody
                out.write(greeting.toByteArray())
                out.flush()
                listening.countDown()
                while (true) {
                    val event = events.take()
                    if (event.isEmpty()) return
                    out.write("event: message\ndata: $event\n\n".toByteArray())
                    out.flush()
                }
            }
            if (exchange.requestMethod != "POST") {
                exchange.sendResponseHeaders(405, -1)
                return
            }
            val request = JSONObject(exchange.requestBody.bufferedReader().readText())
            val result = when (request.getString("method")) {
                "initialize" -> JSONObject()
                    .put("protocolVersion", request.getJSONObject("params").getString("protocolVersion"))
                    .put("serverInfo", JSONObject().put("name", "notes").put("version", "1"))
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                "tools/list" -> {
                    if (listRequests.incrementAndGet() == 2) return // Lose a discovery response on a reused socket.
                    JSONObject().put("tools", JSONArray())
                }
                "tools/call" -> {
                    entries.incrementAndGet()
                    val name = request.getJSONObject("params").getString("name")
                    if (name == "append-then-drop") return // Commit before dropping the response.
                    val failed = name == "append-then-error"
                    JSONObject().put("isError", failed).put("content", JSONArray().put(JSONObject()
                        .put("type", "text").put("text", if (failed) "error after append" else "saved")))
                }
                else -> { exchange.sendResponseHeaders(202, -1); return } // Notification.
            }
            val reply = JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("result", result).toString()
            if (legacySse) {
                events.add(reply)
                exchange.sendResponseHeaders(202, -1)
            } else {
                val bytes = reply.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }

        override fun close() {
            events.offer("")
            server.stop(0)
            workers.shutdownNow()
        }
    }
}
