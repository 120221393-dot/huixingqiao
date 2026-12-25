package com.gggateway.gateway

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeminiApiChannelTest {

    @Test fun geminiApiModelsResolveAndMergeIntoSingleCatalog() {
        val high = assertNotNull(GeminiApiModels.resolve("ai-gemini-3.8-flash-high"))
        assertEquals("gemini-3.8-flash", high.model.name)
        assertEquals("HIGH", high.thinking)
        assertEquals("ai-gemini-3.8-flash", high.model.id)

        val plain = assertNotNull(GeminiApiModels.resolve("models/ai-gemini-3.8-flash"))
        assertEquals("gemini-3.8-flash", plain.model.name)
        assertNull(plain.thinking)

        // ai- ids never resolve through the account-pool catalog.
        assertNull(GeminiApiModels.resolve("pg-gemini-3.8-flash"))
        assertNull(GeminiApiModels.resolve("gemini-3.8-flash"))

        val names = GeminiApiModels.list().map { it.name }
        assertTrue("gemini-3.6-flash" in names)
        assertTrue("gemini-3.7-flash" !in names)
        assertTrue("gemini-3.5-flash-lite" in names)
        val flash36 = assertNotNull(GeminiApiModels.resolve("ai-gemini-3.6-flash-high"))
        assertEquals("gemini-3.6-flash", flash36.model.name)
        assertEquals("HIGH", flash36.thinking)
        assertTrue("MINIMAL" in assertNotNull(GeminiApiModels.resolve("ai-gemini-3.5-flash-lite-low")).model.effectiveThinkingLevels)

        val catalog = Catalog.merge(emptyList(), GeminiApiModels.list())
        val ids = catalog.allModels.map { it.id }
        assertTrue("ai-gemini-3.8-flash" in ids)
        assertTrue("pg-gemini-4-hydrogen" in ids, "account-pool model must stay listed")
        assertTrue("pg-gemini-4-neon" !in ids, "no-account catalog must not advertise Pro-only pg models")
        assertNull(catalog.resolve("ai-gemini-3.8-flash"), "ai- ids are not account-pool models")
    }

    @Test fun quotaTableDistinguishesFlashFromFlashLite() {
        val flash = GeminiApiModels.quotaFor("gemini-3.8-flash")
        assertEquals(5, flash.rpm)
        assertEquals(250_000L, flash.tpm)
        assertEquals(20, flash.rpd)

        val lite = GeminiApiModels.quotaFor("gemini-3.5-flash-lite")
        assertEquals(15, lite.rpm)
        assertEquals(250_000L, lite.tpm)
        assertEquals(500, lite.rpd)

        assertContains(GeminiApiModels.quotaSummary("gemini-3.8-flash"), "20 次/天")
        assertContains(GeminiApiModels.quotaSummary("gemini-3.6-flash"), "20 次/天")
        assertContains(GeminiApiModels.quotaSummary("gemini-3-flash-preview"), "20 次/天")
        assertContains(GeminiApiModels.quotaSummary("gemini-3.5-flash-lite"), "500 次/天")
    }

    @Test fun quotaStateEnforcesRpdBeforeSending() {
        // Use a generous RPM/TPM so only the daily budget is under test.
        val state = GeminiApiQuotaState(GeminiApiQuota(rpm = 1_000, tpm = 1_000_000L, rpd = 20, source = "test"))
        val day = "2026-12-22"
        for (i in 0 until 20) {
            assertTrue(state.canAccept(1_000L + i, day), "request $i must be allowed")
            state.recordRequest(1_000L + i, day)
        }
        assertFalse(state.canAccept(1_000L + 20, day), "RPD=20 must block the 21st request of the day")
        // A new Pacific day resets the daily budget.
        assertTrue(state.canAccept(1_000L + 21, "2026-12-23"))
        assertEquals(20, state.dayRemaining("2026-12-23"))
    }

    @Test fun quotaStateRpmWindowExpiresAfter60Seconds() {
        val state = GeminiApiQuotaState(GeminiApiQuota(5, 250_000L, 500, "test"))
        val day = "2026-12-22"
        for (i in 0 until 5) state.recordRequest(10_000L + i, day)
        assertEquals(5, state.usedInWindow(10_000L + 4))
        assertFalse(state.canAccept(10_000L + 5, day), "RPM=5 must block the 6th request within 60s")
        assertTrue(state.canAccept(10_000L + 5 + 60_000L, day), "window must slide after 60s")
    }

    @Test fun quotaStateTpmGuardRejectsOnceWindowTokensExceedCap() {
        val state = GeminiApiQuotaState(GeminiApiQuota(5, 250_000L, 500, "test"))
        val day = "2026-12-22"
        state.recordTokens(1_000L, 200_000L)
        assertTrue(state.canAccept(1_001L, day))
        state.recordTokens(1_002L, 60_000L)
        assertFalse(state.canAccept(1_003L, day), "TPM=250K must block once exceeded")
    }

    @Test fun openAiStreamOnGeminiApiRecordsChannelAndStripsModelFromBody() = runBlocking {
        val upstream = geminiApiServer(streamReplies = mapOf(
            "AIza.fixture-0001" to sse(
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"hel"}]}}]}""",
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"lo"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":120,"candidatesTokenCount":8,"totalTokenCount":128},"responseId":"resp-ai"}""",
            ),
        ))
        val keys = listOf(GeminiApiKey(key = "AIza.fixture-0001", label = "免费Key一"))
        withGateway(keys, upstream) { service ->
            val models = service.request("/v1/models")
            assertEquals(200, models.statusCode())
            assertContains(models.body(), "\"ai-gemini-3.8-flash\"")
            assertContains(models.body(), "\"pg-gemini-4-hydrogen\"")

            val reply = service.request("/v1/chat/completions",
                """{"model":"ai-gemini-3.8-flash","stream":true,"stream_options":{"include_usage":true},"messages":[{"role":"system","content":"be brief"},{"role":"user","content":"hi"}]}""")
            assertEquals(200, reply.statusCode())
            assertContains(reply.body(), "\"content\":\"hel\"")
            assertContains(reply.body(), "\"content\":\"lo\"")
            assertContains(reply.body(), "\"prompt_tokens\":120")

            val sent = upstream.requests.single()
            assertEquals("/v1beta/models/gemini-3.8-flash:streamGenerateContent", sent.path)
            assertEquals("alt=sse", sent.query)
            assertEquals("AIza.fixture-0001", sent.apiKey)
            val body = parseJson(sent.body) as JsonObject
            assertNull(body["model"], "model must only travel in the URL path")
            assertEquals("be brief", body["systemInstruction"]["parts"].items.single()["text"].text)

            withTimeout(5000) { service.invocations.revision.first { it >= 1L } }
            val record = service.invocations.query(0).single()
            assertEquals(InvocationStatus.SUCCESS, record.status)
            assertEquals("ai-gemini-3.8-flash", record.model)
            assertEquals("gemini-api", record.channel)
            assertContains(record.accountLabel, "Gemini API")
            assertEquals(120L, record.inputTokens)
            assertEquals(8L, record.outputTokens)
        }
    }

    @Test fun rpmWindowRotatesAcrossKeysBeforeUpstreamLimitIsHit() = runBlocking {
        val upstream = geminiApiServer(streamReplies = mapOf(
            "AIza.fixture-0002" to sse("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":1,"totalTokenCount":6}}"""),
            "AIza.fixture-0003" to sse("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":1,"totalTokenCount":6}}"""),
        ))
        val keys = listOf(
            GeminiApiKey(key = "AIza.fixture-0002", label = "免费Key二"),
            GeminiApiKey(key = "AIza.fixture-0003", label = "免费Key三"),
        )
        withGateway(keys, upstream) { service ->
            // gemini-3.8-flash: 5 RPM per key → 10 requests must split 5 + 5 (a key never exceeds its window).
            repeat(10) {
                val reply = service.request("/v1/chat/completions",
                    """{"model":"ai-gemini-3.8-flash","messages":[{"role":"user","content":"hi"}]}""")
                assertEquals(200, reply.statusCode())
            }
            val byKey = upstream.requests.groupingBy { it.apiKey }.eachCount()
            assertEquals(5, byKey["AIza.fixture-0002"], "one key must not exceed its local 5/min window")
            assertEquals(5, byKey["AIza.fixture-0003"])
        }
    }

    @Test fun quotaExhausted429FailsOverToNextKey() = runBlocking {
        val upstream = geminiApiServer(
            streamReplies = mapOf(
                "AIza.fixture-0005" to sse("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":1,"totalTokenCount":6}}"""),
            ),
            errorKeys = setOf("AIza.fixture-0004"),
        )
        val keys = listOf(
            GeminiApiKey(key = "AIza.fixture-0004", label = "免费Key四"),
            GeminiApiKey(key = "AIza.fixture-0005", label = "免费Key五"),
        )
        withGateway(keys, upstream) { service ->
            val reply = service.request("/v1/chat/completions",
                """{"model":"ai-gemini-3.8-flash","messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(200, reply.statusCode())
            assertContains(reply.body(), "\"content\":\"ok\"")
            assertEquals(2, upstream.requests.size, "first key 429s then the request fails over to the second key")
            assertEquals("AIza.fixture-0004", upstream.requests[0].apiKey)
            assertEquals("AIza.fixture-0005", upstream.requests[1].apiKey)
        }
    }

    @Test fun missingKeyHidesModelsAndReturns503ForAiRequests() = runBlocking {
        withGateway(emptyList(), geminiApiServer()) { service ->
            val models = service.request("/v1/models")
            assertEquals(200, models.statusCode())
            assertTrue(!models.body().contains("ai-"), "no ai- models should be advertised without keys")
            assertContains(models.body(), "pg-gemini-4-hydrogen")

            val reply = service.request("/v1/chat/completions",
                """{"model":"ai-gemini-3.8-flash","messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(503, reply.statusCode())
            assertContains(reply.body(), "Gemini API")
        }
    }

    // ---------------------------------------------------------------- fixtures

    private class RecordedRequest(val path: String, val query: String?, val apiKey: String?, val body: String)

    /** Minimal Gemini API stand-in: records every call, answers by `x-goog-api-key` or returns 429 for error keys. */
    private class GeminiApiServer(
        streamReplies: Map<String, String> = emptyMap(),
        private val errorKeys: Set<String> = emptySet(),
    ) : AutoCloseable {
        private val defaultReply = streamReplies.values.firstOrNull() ?: sse("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""")
        private val replies = streamReplies
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val hits = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1beta"

        init {
            server.createContext("/") { exchange ->
                val body = exchange.requestBody.bufferedReader().use { it.readText() }
                val apiKey = exchange.requestHeaders.getFirst("x-goog-api-key")
                val recorded = RecordedRequest(exchange.requestURI.path, exchange.requestURI.query, apiKey, body)
                requests += recorded
                hits.incrementAndGet()
                val (code, contentType, payload) = when {
                    apiKey in errorKeys -> Triple(429, "application/json", """{"error":{"code":429,"message":"quota exhausted","status":"RESOURCE_EXHAUSTED"}}""")
                    recorded.path.endsWith(":streamGenerateContent") -> Triple(200, "text/event-stream", replies[apiKey] ?: defaultReply)
                    else -> Triple(200, "application/json", "{}")
                }
                val bytes = payload.toByteArray()
                exchange.responseHeaders.add("Content-Type", contentType)
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        override fun close() { server.stop(0) }
    }

    private fun geminiApiServer(
        streamReplies: Map<String, String> = emptyMap(),
        errorKeys: Set<String> = emptySet(),
    ): GeminiApiServer = GeminiApiServer(streamReplies, errorKeys)

    private fun offlineUpstream(state: GatewayState, logs: RuntimeLogStore, captures: RawTrafficStore): PlaygroundClient {
        val signer = object : AccountSigner {
            override suspend fun material(account: Account) = SessionMaterial("SAPISID=fixture", "", 0, "Fixture/1.0", "fixture-key")
            override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String) =
                SignedRequest("!fixture-proof", material(account))
            override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = Unit
        }
        return PlaygroundClient(state, signer, logs, captures, "http://127.0.0.1:9")
    }

    private class GatewayService(
        val invocations: InvocationStore,
        val state: GatewayState,
        val port: Int,
        val key: String,
    ) {
        val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
        fun request(path: String, json: String? = null, method: String = "GET"): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
                .header("x-api-key", key)
            if (json != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json))
            else if (method != "GET") builder.method(method, HttpRequest.BodyPublishers.noBody())
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }
    }

    private suspend fun withGateway(keys: List<GeminiApiKey>, upstream: GeminiApiServer, test: suspend (GatewayService) -> Unit) {
        val root = Files.createTempDirectory("gemini-api-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false, saveCaptures = false)
        val state = GatewayState(GatewayPreferences(config = config, geminiApiKeys = keys)) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val geminiApi = GeminiApiClient(state, logs, baseUrl = upstream.baseUrl)
        val gateway = LocalGateway(state, offlineUpstream(state, logs, captures), invocations, logs, captures, geminiApi = geminiApi)
        try {
            gateway.start()
            test(GatewayService(invocations, state, assertNotNull(gateway.boundPort), config.apiKey))
        } finally {
            gateway.stop()
            scope.cancel()
            root.deleteRecursively()
        }
    }
}

private fun sse(vararg events: String): String =
    events.joinToString("\n\n") { "data: $it" } + "\n\n"
