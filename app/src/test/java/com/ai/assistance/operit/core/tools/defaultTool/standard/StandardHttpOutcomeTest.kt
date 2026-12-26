package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.app.Application
import com.ai.assistance.operit.core.tools.HttpResponseData
import com.ai.assistance.operit.core.tools.HttpStreamEventData
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.model.ToolResult
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class StandardHttpOutcomeTest {
    private val tools = StandardHttpTools(RuntimeEnvironment.getApplication())

    private class Peer(private val reply: (Int) -> String?) : Closeable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}/test"
        val methods = CopyOnWriteArrayList<String>()
        private val worker = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (closed: SocketException) {
                    if (socket.isClosed) break else throw closed
                }
                client.use {
                    it.soTimeout = 5000
                    val input = DataInputStream(it.getInputStream())
                    @Suppress("DEPRECATION")
                    val requestLine = input.readLine() ?: return@use
                    var length = 0
                    while (true) {
                        @Suppress("DEPRECATION")
                        val header = input.readLine() ?: return@use
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Length:", ignoreCase = true))
                            length = header.substringAfter(':').trim().toInt()
                    }
                    input.readFully(ByteArray(length))
                    methods.add(requestLine.substringBefore(' '))
                    reply(methods.size)?.let { raw -> it.getOutputStream().write(raw.toByteArray(Charsets.US_ASCII)) }
                }
            }
        }
        override fun close() {
            socket.close()
            worker.join(5000)
        }
    }

    private fun response(code: String, body: String = "", extra: String = "", length: Int = body.length) =
        "HTTP/1.1 $code\r\nConnection: close\r\nContent-Length: $length\r\n${extra}\r\n$body"

    private fun request(url: String, method: String) = AITool("http_request", buildList {
        add(ToolParameter("url", url))
        add(ToolParameter("method", method))
        if (method in setOf("POST", "PUT", "PATCH")) add(ToolParameter("body", "{}"))
    })

    private fun multipart(url: String, method: String = "POST") = AITool("multipart_request", listOf(
        ToolParameter("url", url), ToolParameter("method", method), ToolParameter("form_data", """{"test":"value"}""")))
    private fun unknown(result: ToolResult) {
        assertFalse(result.success)
        assertEquals("unknown", result.executionStatus)
        assertFalse(result.mayCorrectInput)
    }

    @Test fun lostWriteResponseIsUnknownInAllThreeEntryPoints(): Unit = runBlocking {
        Peer { null }.use { peer ->
            unknown(tools.httpRequest(request(peer.url, "POST")))
            unknown(tools.httpRequestStream(request(peer.url, "PATCH")).toList().last())
            unknown(tools.multipartRequest(multipart(peer.url)))
            assertEquals(listOf("POST", "PATCH", "POST"), peer.methods.toList())
        }
    }

    @Test fun truncatedResponseAfterHeadersDoesNotConfirmTheWrite(): Unit = runBlocking {
        val partial = "x".repeat(12288)
        Peer { response("200 OK", partial, length = partial.length + 100) }.use { peer ->
            unknown(tools.httpRequest(request(peer.url, "PUT")))
            val events = tools.httpRequestStream(request(peer.url, "POST")).toList()
            assertTrue(events.any { (it.result as? HttpStreamEventData)?.type == "response_started" })
            assertTrue(events.any { (it.result as? HttpStreamEventData)?.type == "chunk" })
            unknown(events.last())
            unknown(tools.multipartRequest(multipart(peer.url, "PUT")))
            assertEquals(listOf("PUT", "POST", "PUT"), peer.methods.toList())
        }
    }

    private fun verifyOneWrite(method: String): Unit = runBlocking {
        val committed = AtomicInteger()
        Peer {
            if (committed.incrementAndGet() == 1) response("503 Service Unavailable", "pending", "Retry-After: 0\r\n")
            else response("200 OK", "second submission")
        }.use { peer ->
            val result = if (method == "multipart") tools.multipartRequest(multipart(peer.url))
                else tools.httpRequest(request(peer.url, method))
            assertEquals("remote commits for $method: ${peer.methods}", 1, committed.get())
            assertTrue(result.success)
            assertEquals("unknown", result.executionStatus)
            val data = result.result as HttpResponseData
            assertEquals(503, data.statusCode)
            assertEquals("pending", data.content)
        }
    }

    @Test fun postIsNotResentAfter503() = verifyOneWrite("POST")
    @Test fun patchIsNotResentAfter503() = verifyOneWrite("PATCH")
    @Test fun putIsNotResentAfter503() = verifyOneWrite("PUT")
    @Test fun bodylessDeleteIsNotResentAfter503() = verifyOneWrite("DELETE")
    @Test fun multipartIsNotResentAfter503() = verifyOneWrite("multipart")

    @Test fun acceptedResponseDoesNotConfirmACompletedMutation(): Unit = runBlocking {
        Peer { response("202 Accepted", "queued") }.use { peer ->
            val stream = tools.httpRequestStream(request(peer.url, "PATCH")).toList()
            val replies = listOf(stream.last(), tools.multipartRequest(multipart(peer.url)))
            for (reply in replies) {
                assertTrue(reply.success)
                assertEquals("unknown", reply.executionStatus)
                assertEquals("queued", (reply.result as HttpResponseData).content)
            }
            val read = tools.httpRequest(request(peer.url, "GET"))
            assertTrue(read.success)
            assertNull(read.executionStatus)
        }
    }

    @Test fun getRetryAndSeeOtherReadRedirectStillWork(): Unit = runBlocking {
        Peer { n -> if (n == 1) response("503 Service Unavailable", extra = "Retry-After: 0\r\n")
                    else response("200 OK", "done") }.use { peer ->
            assertEquals("done", (tools.httpRequest(request(peer.url, "GET")).result as HttpResponseData).content)
            assertEquals(listOf("GET", "GET"), peer.methods.toList())
        }
        Peer { n -> if (n == 1) response("303 See Other", extra = "Location: /receipt\r\n")
                    else response("200 OK", "receipt") }.use { peer ->
            assertEquals("receipt", (tools.httpRequest(request(peer.url, "POST")).result as HttpResponseData).content)
            assertEquals(listOf("POST", "GET"), peer.methods.toList())
        }
    }

    @Test fun readFailurePreflightAndCompleteRejectionKeepTheirMeaning(): Unit = runBlocking {
        Peer { null }.use { peer ->
            val invalid = tools.httpRequest(request(peer.url, "INVALID"))
            assertTrue(invalid.mayCorrectInput)
            assertNull(invalid.executionStatus)
            assertTrue(peer.methods.isEmpty())
            val read = tools.httpRequest(request(peer.url, "GET"))
            assertFalse(read.success)
            assertNull(read.executionStatus)
        }
        Peer { response("409 Conflict", "check receipt") }.use { peer ->
            val result = tools.httpRequest(request(peer.url, "POST"))
            assertTrue(result.success)
            val data = result.result as HttpResponseData
            assertEquals(409, data.statusCode)
            assertEquals("check receipt", data.content)
            assertEquals("unknown", result.executionStatus)
            val read = tools.httpRequest(request(peer.url, "GET"))
            assertTrue(read.success)
            assertNull(read.executionStatus)
            assertEquals(409, (read.result as HttpResponseData).statusCode)
            assertEquals(listOf("POST", "GET"), peer.methods.toList())
        }
    }
}
