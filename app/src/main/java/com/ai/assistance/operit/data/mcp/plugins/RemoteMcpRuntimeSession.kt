package com.ai.assistance.operit.data.mcp.plugins

import android.util.Log
import com.ai.assistance.operit.core.tools.mcp.McpRuntimeCallResult
import com.ai.assistance.operit.core.tools.mcp.McpRuntimeDescriptor
import com.ai.assistance.operit.core.tools.mcp.McpRuntimeSession
import com.ai.assistance.operit.core.tools.mcp.McpRuntimeTool
import com.ai.assistance.operit.core.tools.mcp.McpToolNotDispatchedException
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.headers
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Remote MCP runtime backed directly by the Kotlin SDK and Ktor. */
class RemoteMcpRuntimeSession(
    private val pluginId: String,
    private val descriptor: McpRuntimeDescriptor.Remote
) : McpRuntimeSession {
    companion object {
        private const val TAG = "RemoteMcpRuntimeSession"
        private const val CONNECT_TIMEOUT_MILLIS = 15_000L
        private const val REMOTE_RESULT_TIMEOUT_MILLIS = 60_000L
    }

    private val httpClient = HttpClient(OkHttp) {
        install(OneShotToolPosts)
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS
            requestTimeoutMillis = REMOTE_RESULT_TIMEOUT_MILLIS
            // Streamable HTTP delivers a 202 tool result through the existing SSE connection.
            // Without an explicit idle window, OkHttp's short default can close that stream first.
            socketTimeoutMillis = REMOTE_RESULT_TIMEOUT_MILLIS
        }
        install(SSE)
    }

    private var client: Client? = null
    @Volatile private var connected = false

    override suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        if (connected && client != null) return@withContext true

        try {
            val transport = when (descriptor.connectionType) {
                "httpStream" -> StreamableHttpClientTransport(
                    client = httpClient,
                    url = descriptor.endpoint,
                    requestBuilder = { descriptor.applyHeaders(this) }
                )
                "sse" -> SseClientTransport(
                    client = httpClient,
                    urlString = descriptor.endpoint,
                    requestBuilder = { descriptor.applyHeaders(this) }
                )
                else -> error("Unsupported MCP connection type: ${descriptor.connectionType}")
            }

            val mcpClient = Client(
                clientInfo = Implementation(
                    name = "Vio Life",
                    version = "mcp-runtime"
                )
            )
            client = mcpClient
            mcpClient.connect(transport)
            connected = true
            true
        } catch (e: Exception) {
            connected = false
            if (e is CancellationException) throw e
            Log.e(TAG, "Failed to connect remote MCP plugin $pluginId: ${e.message}", e)
            throw e
        }
    }

    override fun isConnected(): Boolean = connected && client != null

    override suspend fun isActive(): Boolean = isConnected()

    override suspend fun listTools(): List<McpRuntimeTool> = try {
        val client = requireClient()
        val tools = mutableListOf<Tool>()
        var result = client.listTools()
        tools += result.tools

        while (result.nextCursor != null) {
            result = client.listTools(
                ListToolsRequest(PaginatedRequestParams(cursor = result.nextCursor))
            )
            tools += result.tools
        }

        tools.map(Tool::toRuntimeTool)
    } catch (e: Exception) {
        if (e !is CancellationException) connected = false
        throw e
    }

    override suspend fun callTool(
        name: String,
        arguments: Map<String, Any?>
    ): McpRuntimeCallResult {
        return try {
            val activeClient = client
            if (activeClient == null || !connected) {
                throw McpToolNotDispatchedException("Remote MCP plugin $pluginId is not connected")
            }
            val response = withContext(McpToolDispatch) {
                activeClient.callTool(name = name, arguments = arguments)
            }
            val responseJson = JSONObject(McpJson.encodeToString(CallToolResult.serializer(), response))
            McpRuntimeCallResult(
                success = response.isError != true,
                result = responseJson,
                errorMessage = responseJson.optString("content").takeIf { response.isError == true },
                toolReportedError = response.isError == true
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            connected = false
            Log.e(TAG, "Failed to call MCP tool $pluginId:$name: ${e.message}", e)
            throw e
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        connected = false
        val currentClient = client
        client = null
        if (currentClient != null) {
            try {
                currentClient.close()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to close remote MCP plugin $pluginId: ${e.message}", e)
            }
        }
        httpClient.close()
    }

    private fun requireClient(): Client = checkNotNull(client) {
        "Remote MCP plugin $pluginId is not connected"
    }
}

private fun McpRuntimeDescriptor.Remote.applyHeaders(builder: HttpRequestBuilder) {
    builder.headers {
        bearerToken?.let { append(HttpHeaders.Authorization, "Bearer $it") }
        headers.forEach { (name, value) ->
            remove(name)
            append(name, value)
        }
    }
}

// The SDK uses POST for both discovery and execution. Mark only the calling coroutine
// so concurrent discovery requests and the SSE receive stream keep their retry policy.
private object McpToolDispatch : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<McpToolDispatch>
}

private val OneShotToolPosts = createClientPlugin("OneShotMcpToolPosts") {
    transformRequestBody { request, body, _ ->
        if (request.method != HttpMethod.Post || body !is String || currentCoroutineContext()[McpToolDispatch.Key] == null) {
            return@transformRequestBody null
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        // Ktor's OkHttp engine maps ReadChannelContent to RequestBody.isOneShot() == true.
        object : OutgoingContent.ReadChannelContent() {
            override val contentType = ContentType.Application.Json
            override val contentLength = bytes.size.toLong()
            override fun readFrom() = ByteReadChannel(bytes)
        }
    }
}

private fun Tool.toRuntimeTool(): McpRuntimeTool {
    val schema = JSONObject().apply {
        put("type", inputSchema.type)
        inputSchema.properties?.let { put("properties", JSONObject(it.toString())) }
        inputSchema.required?.let { put("required", it) }
        inputSchema.defs?.let { put("\$defs", JSONObject(it.toString())) }
    }
    return McpRuntimeTool(
        name = name,
        description = description.orEmpty(),
        inputSchema = schema.toString()
    )
}
