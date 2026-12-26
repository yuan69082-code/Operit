package com.ai.assistance.operit.data.mcp.plugins

import android.app.Application
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.tools.mcp.McpRuntimeDescriptor
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okio.BufferedSink
import okio.buffer
import okio.sink
import okio.source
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
        // Android's unit-test compiler has no jdk.httpserver. Keep the POST socket
        // alive across requests so dropping a response really exercises OkHttp retry.
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val clients = ConcurrentHashMap.newKeySet<Socket>()
        val url get() = "http://127.0.0.1:${server.localPort}/mcp"

        init {
            workers.execute {
                while (!server.isClosed) {
                    val client = try { server.accept() } catch (e: SocketException) {
                        if (server.isClosed) break else throw e
                    }
                    clients.add(client)
                    workers.execute {
                        try { client.use { handle(it) } }
                        catch (e: SocketException) { if (!server.isClosed) throw e }
                        finally { clients.remove(client) }
                    }
                }
            }
        }

        private fun handle(client: Socket) {
            val input = client.source().buffer()
            val out = client.sink().buffer()
            while (true) {
                val method = input.readUtf8Line()?.substringBefore(' ') ?: return
                var size = 0L
                while (true) {
                    val header = input.readUtf8LineStrict()
                    if (header.isEmpty()) break
                    if (header.startsWith("Content-Length:", ignoreCase = true)) {
                        size = header.substringAfter(':').trim().toLong()
                    }
                }
                if (method == "GET") {
                    out.writeUtf8("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                    out.writeUtf8(if (legacySse) "event: endpoint\ndata: /messages\n\n" else ": connected\n\n").flush()
                    listening.countDown()
                    while (true) {
                        val event = events.take()
                        if (event.isEmpty()) return
                        out.writeUtf8("event: message\ndata: $event\n\n").flush()
                    }
                }
                if (method != "POST") {
                    out.writeUtf8("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n").flush()
                    return
                }
                if (!post(JSONObject(input.readUtf8(size)), out)) return
            }
        }

        private fun post(request: JSONObject, out: BufferedSink): Boolean {
            val result = when (request.getString("method")) {
                "initialize" -> JSONObject()
                    .put("protocolVersion", request.getJSONObject("params").getString("protocolVersion"))
                    .put("serverInfo", JSONObject().put("name", "notes").put("version", "1"))
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                "tools/list" -> {
                    if (listRequests.incrementAndGet() == 2) return false // Lose a discovery response on a reused socket.
                    JSONObject().put("tools", JSONArray())
                }
                "tools/call" -> {
                    entries.incrementAndGet()
                    val name = request.getJSONObject("params").getString("name")
                    if (name == "append-then-drop") return false // Commit before dropping the response.
                    val failed = name == "append-then-error"
                    JSONObject().put("isError", failed).put("content", JSONArray().put(JSONObject()
                        .put("type", "text").put("text", if (failed) "error after append" else "saved")))
                }
                else -> null // Notification.
            }
            if (result == null || legacySse) {
                if (result != null) events.add(reply(request, result))
                out.writeUtf8("HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n\r\n").flush()
            } else {
                val bytes = reply(request, result).toByteArray()
                out.writeUtf8("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n")
                out.write(bytes).flush()
            }
            return true
        }

        private fun reply(request: JSONObject, result: JSONObject) =
            JSONObject().put("jsonrpc", "2.0").put("id", request.get("id")).put("result", result).toString()

        override fun close() {
            events.offer("")
            server.close()
            clients.forEach { it.close() }
            workers.shutdown()
        }
    }
}
