package com.ai.assistance.operit.data.stats

import android.app.Application
import android.content.Context
import com.ai.assistance.operit.api.chat.llmprovider.ClaudeProvider
import com.ai.assistance.operit.api.chat.llmprovider.GeminiProvider
import com.ai.assistance.operit.api.chat.llmprovider.SingleApiKeyProvider
import com.ai.assistance.operit.api.chat.llmprovider.TokenTrackingAIService
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.companion.OperitStorageTestRunner
import com.ai.assistance.operit.core.experience.RequestEvidenceStore
import com.ai.assistance.operit.data.collects.PricingCurrency
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.TokenStatsModelEntity
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(OperitStorageTestRunner::class)
@Config(sdk = [28], application = Application::class)
class TokenTrackingUsageTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val turns = listOf(PromptTurn(PromptTurnKind.USER, "synthetic"))
    private lateinit var repository: TokenUsageRepository
    private val previousAliases = ApiPreferences.toolPkgProviderAliasesProvider
    private val previousProviders = ApiPreferences.configuredProviderIdsProvider

    // Robolectric creates a new Application and database directory for each method.
    // Keep the Room event and the separately stored receipt in the same sandbox.
    private fun closeStores() {
        AppDatabase.closeDatabase()
        TokenUsageRepository::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        ApiPreferences::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(null, null)
    }

    @Before fun setUp() {
        closeStores()
        // This synthetic profile has no plugins or configured provider aliases.
        ApiPreferences.toolPkgProviderAliasesProvider = { emptyMap() }
        ApiPreferences.configuredProviderIdsProvider = { emptyList() }
        repository = TokenUsageRepository.getInstance(context)
    }

    @After fun tearDown() {
        ApiPreferences.toolPkgProviderAliasesProvider = previousAliases
        ApiPreferences.configuredProviderIdsProvider = previousProviders
        closeStores()
    }

    private fun client(body: String, mime: String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("Content-Type", mime).body(body.toResponseBody(mime.toMediaType())).build()
    }.build()

    @Test fun googleSuccessWithoutUniqueSplitRetainsOneRequestAndItsTotal(): Unit = runBlocking(Dispatchers.IO) {
        for (stream in listOf(false, true)) {
            val model = "synthetic-${UUID.randomUUID()}"
            val metadata = """{"promptTokenCount":1000,"candidatesTokenCount":70,"totalTokenCount":1140}"""
            val frame = """{"candidates":[{"content":{"parts":[{"text":"OK"}],"role":"model"},"finishReason":"STOP"}],"usageMetadata":$metadata}"""
            val http = if (stream) client("data: $frame\n\n", "text/event-stream") else client(frame, "application/json")
            val service = TokenTrackingAIService(GeminiProvider("https://example.invalid",
                SingleApiKeyProvider("synthetic"), model, http), context, "sample")
            val params = TokenStatsQueryParams(PricingCurrency.USD, providerModels = setOf(service.providerModel))
            val from = System.currentTimeMillis() - 1_000
            val output = StringBuilder()
            service.sendMessage(context, turns, stream = stream, enableRetry = false,
                recordTokenUsage = true).collect { output.append(it) }
            assertEquals("OK", output.toString())
            val range = TokenStatsTimeRange(from, System.currentTimeMillis() + 1_000)
            val price = TokenStatsModelEntity("sample", "GOOGLE", model, billingMode = "COUNT",
                currency = "USD", pricePerRequest = 0.125)
            repository.withDao { dao ->
                val event = dao.incompleteSplits(from, range.endMs, listOf(service.providerModel), false).single()
                assertEquals(1L, event.requestCount)
                assertNull(event.totalInputTokens)
                assertNull(event.cachedInputTokens)
                assertNull(event.outputTokens)
                val receipts = RequestEvidenceStore(context, RequestEvidenceStore.DIAGNOSTICS)
                val key = UnsplitTotals.key(event)
                assertEquals("Google receipt, stream=$stream", "1140", receipts.get(key))
                assertEquals("Numeric receipt, stream=$stream", mapOf(key to 1140L), receipts.readNumbers(listOf(key)))
                dao.upsertStatsModel(price)
            }
            val zone = ZoneId.systemDefault()
            val life = TokenStatsQueryService.lifetimeOverview(context, params).totals
            val window = TokenStatsQueryService.rangeData(context, range, params, zone)
            for (usage in listOf(life, window.summary, window.buckets.single { it.totals.requests > 0L }.totals)) {
                assertEquals(1L, usage.requests)
                assertEquals(1140L, usage.totalTokens.knownSum)
                assertTrue(usage.totalTokens.isFullyKnown)
                assertFalse(usage.totalInput.isFullyKnown)
                assertFalse(usage.output.isFullyKnown)
                assertNull(usage.cacheRate)
                assertEquals(0.125, usage.cost.knownAmount, 0.0)
                assertEquals(0L, usage.cost.unknownContributionCount)
            }
            assertEquals(1140L, TokenStatsQueryService.activitySnapshot(context, range, params, zone).dayTotals.values.sum())
            repository.withDao { it.upsertStatsModel(price.copy(billingMode = "TOKEN", pricePerRequest = null,
                inputPricePerMillion = 2.0, cachedInputPricePerMillion = 0.5, outputPricePerMillion = 5.0)) }
            assertEquals(1L, TokenStatsQueryService.lifetimeOverview(context, params).totals.cost.unknownContributionCount)
        }
    }

    @Test fun failedRelayMustNotSettleBufferedCalls(): Unit = runBlocking(Dispatchers.IO) {
        val first = """{"choices":[{"delta":{"tool_calls":[{"index":0,"type":"function","function":{"name":"use_package","arguments":"{\"package_name\":\"sample\"}"}}]},"finish_reason":null}],"usage":{"prompt_tokens":1000,"prompt_tokens_details":{"cached_tokens":600}}}"""
        val error = """{"error":{"code":429,"message":"synthetic"},"choices":[{"delta":{},"finish_reason":"error"}]}"""
        for (last in listOf(error, """{"error":{"code":429}}""")) {
            val wire = "data: $first\n\ndata: $last\n\n"
            for (body in listOf(wire, wire + "data: [DONE]\n\n", "$first\n$last\n")) {
                val mime = if (body.startsWith("{")) "application/json" else "text/event-stream"
                val provider = ClaudeProvider("https://example.invalid", SingleApiKeyProvider("synthetic"),
                    "synthetic-${UUID.randomUUID()}", client(body, mime),
                    providerType = ApiProviderType.ANTHROPIC_GENERIC, enableToolCall = true)
                val tracked = TokenTrackingAIService(provider, context, "sample")
                val output = StringBuilder()
                var successes = 0
                val failure = runCatching {
                    tracked.sendMessage(context, turns, stream = true, enableRetry = false, recordTokenUsage = true,
                        onUsageFinalized = { successes++ }).collect { output.append(it) }
                }.exceptionOrNull()
                assertNotNull(failure)
                assertEquals(0, successes)
                assertFalse(output.contains("use_package"))
                val params = TokenStatsQueryParams(providerModels = setOf(tracked.providerModel))
                assertEquals(0L, TokenStatsQueryService.lifetimeOverview(context, params).totals.requests)
            }
        }
    }
}
