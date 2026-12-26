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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VertexChannelTest {

    @Test fun vertexModelsResolveAndMergeIntoSingleCatalog() {
        val high = assertNotNull(VertexModels.resolve("ver-gemini-4-argon-high"))
        assertEquals("gemini-4-argon", high.model.name)
        assertEquals("ver-gemini-4-argon-high", high.requestId)
        assertEquals("HIGH", high.thinking)
        assertEquals("ver-gemini-4-argon", high.model.id)

        val plain = assertNotNull(VertexModels.resolve("models/ver-gemini-3.1-flash-lite"))
        assertEquals("gemini-3.1-flash-lite", plain.model.name)
        assertNull(plain.thinking)

        // Newer Gemini 3.x Flash versions must be listed without needing a passthrough-only workaround.
        val listed = VertexModels.list().map { it.name }.toSet()
        assertTrue("gemini-3.8-flash" in listed)
        assertTrue("gemini-3.7-flash" !in listed)
        assertTrue("gemini-4-argon" !in listed)
        assertTrue("gemini-3.5-flash-lite" in listed)
        assertTrue("gemini-4-neon" in listed && "gemini-4-hydrogen" in listed && "gemini-helium" in listed)
        val flash = assertNotNull(VertexModels.resolve("ver-gemini-3.7-flash-high"))
        assertEquals("gemini-3.7-flash", flash.model.name)
        assertEquals("HIGH", flash.thinking)
        assertTrue("MINIMAL" in VertexModels.resolve("ver-gemini-3.5-flash-lite-minimal")!!.model.effectiveThinkingLevels)
        assertTrue("XHIGH" in VertexModels.resolve("ver-gemini-4-neon-xhigh")!!.model.effectiveThinkingLevels)

        // Unknown ver- names pass through so new Express models work without an app update.
        val unknown = assertNotNull(VertexModels.resolve("ver-gemini-9-experimental"))
        assertEquals("gemini-9-experimental", unknown.model.name)
        assertNull(VertexModels.resolve("pg-gemini-4-argon"))
        assertNull(VertexModels.resolve("gemini-4-argon"))

        val catalog = Catalog.merge(emptyList(), VertexModels.list())
        val ids = catalog.allModels.map { it.id }
        assertTrue("pg-gemini-4-hydrogen" in ids, "account-pool model must stay listed")
        assertTrue("pg-gemini-4-neon" !in ids, "no-account catalog must not advertise Pro-only pg models")
        assertTrue("ver-gemini-4-carbon" in ids, "vertex model must be merged into the same list")
        assertTrue("ver-gemini-3.1-flash-lite" in ids)

        val openAi = catalog.list(ApiProtocol.OPENAI, emptyMap())["data"].items.mapNotNull { it["id"].text }
        assertTrue("ver-gemini-4-carbon" in openAi && "pg-gemini-4-hydrogen" in openAi)
        val vertexEntry = catalog.list(ApiProtocol.OPENAI, emptyMap())["data"].items.single { it["id"].text == "ver-gemini-4-carbon" }
        assertEquals(1_048_576L, vertexEntry["context_length"].long)

        val gemini = catalog.list(ApiProtocol.GEMINI, emptyMap())["models"].items.mapNotNull { it["name"].text }
        assertTrue("models/ver-gemini-4-carbon" in gemini)
        assertTrue("models/pg-gemini-4-hydrogen" in gemini)

        // ver- ids never resolve through the account-pool catalog.
        assertNull(catalog.resolve("ver-gemini-4-argon"))
        assertNotNull(catalog.resolve("pg-gemini-4-neon"))
    }

    @Test fun fusionModeListsFusionModelsAcrossChannelsAndDisablesCleanly() = runBlocking {
        val accounts = listOf(
            Account(
                label = "pg-fusion",
                signedIn = true,
                models = listOf(CatalogModel(name = "gemini-4-argon"), CatalogModel(name = "gemini-3.8-flash")),
            ),
        )
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0001", label = "密钥一"))
        withGateway(keys, vertexServer(), accounts = accounts, fusion = true) { service ->
            val response = service.request("/v1/models")
            assertEquals(200, response.statusCode())
            val ids = parseJson(response.body())["data"].items.mapNotNull { it["id"].text }
            assertContains(ids, "fusion-gemini-3.8-flash")
            assertTrue("fusion-gemini-4-argon" !in ids, "4.x 仅 Vertex 侧提供 carbon，单渠道 argon 不应融合")
            assertContains(ids, "pg-gemini-3.8-flash")
            assertContains(ids, "ver-gemini-3.8-flash")
            val fused = parseJson(response.body())["data"].items.single { it["id"].text == "fusion-gemini-3.8-flash" }
            assertEquals("fusion", fused["owned_by"].text)
        }
        withGateway(keys, vertexServer(), accounts = accounts, fusion = false) { service ->
            val ids = parseJson(service.request("/v1/models").body())["data"].items.mapNotNull { it["id"].text }
            assertTrue(ids.none { it.startsWith("fusion-") })
        }
    }

    @Test fun parseVertexResponseKeepsThoughtTextFinishAndUsage() {
        val chunk = assertNotNull(parseVertexResponse(parseJson("""
            {"candidates":[{"content":{"role":"model","parts":[
                {"text":"plan","thought":true,"thoughtSignature":"sig-1"},
                {"text":"hello"}
            ]},"finishReason":"MAX_TOKENS"}],
            "usageMetadata":{"promptTokenCount":1200,"candidatesTokenCount":40,"thoughtsTokenCount":10,
                "cachedContentTokenCount":200,"totalTokenCount":1250},
            "responseId":"resp-1","modelVersion":"gemini-4-argon"}
        """) as JsonObject))
        assertEquals(listOf("plan", "hello"), chunk.parts.map { it["text"].text })
        assertEquals("sig-1", chunk.parts[0]["thoughtSignature"].text)
        assertEquals(true, chunk.parts[0]["thought"].boolean)
        assertEquals("MAX_TOKENS", chunk.finish)
        assertEquals("resp-1", chunk.responseId)
        val usage = assertNotNull(chunk.usage)
        assertEquals(1200L, usage.input)
        assertEquals(40L, usage.output)
        assertEquals(10L, usage.thoughts)
        assertEquals(200L, usage.cached)
        assertEquals(1250L, usage.total)
        assertNull(parseVertexResponse(parseJson("""{"modelVersion":"gemini-4-argon"}""") as JsonObject))

        val blocked = assertNotNull(parseVertexResponse(parseJson("""
            {"promptFeedback":{"blockReason":"SAFETY","blockReasonMessage":"blocked by policy"}}
        """) as JsonObject))
        assertTrue(blocked.promptBlocked)
    }

    @Test fun vertexKeyStatusReportsCooldownAndErrors() = runBlocking {
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0001", label = "密钥一"))
        withGateway(keys, vertexServer()) { service ->
            // No request yet: key is reported as available with zero usage.
            val initial = service.vertex.keyStatuses()
            assertEquals(1, initial.size)
            assertEquals("密钥一", initial.single().label)
            assertTrue(initial.single().masked.startsWith("AQ.fi"))
            assertEquals(false, initial.single().cooling)
            assertEquals(0L, initial.single().uses)
        }
    }

    @Test fun openAiStreamOnVertexUsesSharedGatewayAndRecordsVertexCost() = runBlocking {
        val upstream = vertexServer(streamReply = {
            listOf(
                """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"thinking...","thought":true}]}}]}""",
                """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"hel"}]}}]}""",
                """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"lo"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":120000,"candidatesTokenCount":8,"thoughtsTokenCount":2,"cachedContentTokenCount":20000,"totalTokenCount":120010},"responseId":"resp-v1"}""",
            ).joinToString("\n\n", postfix = "\n\n")
        })
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0001", label = "密钥一"))
        withGateway(keys, upstream) { service ->
            val models = service.request("/v1/models")
            assertEquals(200, models.statusCode())
            assertContains(models.body(), "\"ver-gemini-4-carbon\"")
            assertContains(models.body(), "\"pg-gemini-4-hydrogen\"")

            val reply = service.request("/v1/chat/completions",
                """{"model":"ver-gemini-3.1-flash-lite","stream":true,"stream_options":{"include_usage":true},"messages":[{"role":"system","content":"be brief"},{"role":"user","content":"hi"}]}""")
            assertEquals(200, reply.statusCode())
            assertContains(reply.body(), "\"reasoning_content\":\"thinking...\"")
            assertContains(reply.body(), "\"content\":\"hel\"")
            assertContains(reply.body(), "\"content\":\"lo\"")
            assertContains(reply.body(), "\"finish_reason\":\"stop\"")
            assertContains(reply.body(), "\"prompt_tokens\":120000")
            assertContains(reply.body(), "data: [DONE]")

            val sent = upstream.requests.single()
            assertEquals("/v1/publishers/google/models/gemini-3.1-flash-lite:streamGenerateContent", sent.path)
            assertEquals("alt=sse", sent.query)
            assertEquals("AQ.fixture-key-0001", sent.apiKey)
            val body = parseJson(sent.body) as JsonObject
            assertNull(body["model"], "model must only travel in the URL path for Vertex")
            assertEquals("be brief", body["systemInstruction"]["parts"].items.single()["text"].text)
            assertEquals("hi", body["contents"].items.single()["parts"].items.single()["text"].text)

            withTimeout(5000) { service.invocations.revision.first { it >= 1L } }
            val record = service.invocations.query(0).single()
            assertEquals(InvocationStatus.SUCCESS, record.status)
            assertEquals("ver-gemini-3.1-flash-lite", record.model)
            assertEquals("ver-gemini-3.1-flash-lite", record.upstreamModel)
            assertEquals("vertex", record.channel)
            assertContains(record.accountLabel, "Vertex Express")
            assertEquals(120000L, record.inputTokens)
            assertEquals(8L, record.outputTokens)
            assertEquals(2L, record.thinkingTokens)
            assertEquals(20000L, record.cacheTokens)
            assertEquals("STOP", record.finishReason)
            val estimate = assertNotNull(record.estimatedUsd)
            // (120000-20000)*$0.25/M + 20000*$0.025/M + (8+2)*$1.5/M
            assertEquals(0.025 + 0.0005 + 0.000015, estimate, 1e-9)

            val status = service.vertex.keyStatuses().single()
            assertEquals(1L, status.uses)
            assertEquals(false, status.cooling)
        }
    }

    @Test fun geminiNativeRequestOnVertexReturnsGeminiJsonAndNonStreamOpenAiWorks() = runBlocking {
        val upstream = vertexServer(streamReply = {
            """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"native ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":50,"candidatesTokenCount":3,"totalTokenCount":53}}""" + "\n\n"
        })
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0002", label = "密钥二"))
        withGateway(keys, upstream) { service ->
            val native = service.request("/v1beta/models/ver-gemini-3.1-flash-lite:generateContent",
                """{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}""")
            assertEquals(200, native.statusCode())
            assertEquals("native ok", parseJson(native.body())["candidates"].at(0)["content"]["parts"].at(0)["text"].text)
            assertEquals(50L, parseJson(native.body())["usageMetadata"]["promptTokenCount"].long)

            val openAi = service.request("/v1/chat/completions",
                """{"model":"ver-gemini-3.1-flash-lite","messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(200, openAi.statusCode())
            val json = parseJson(openAi.body())
            assertEquals("native ok", json["choices"].at(0)["message"]["content"].text)
            assertEquals("stop", json["choices"].at(0)["finish_reason"].text)
            assertEquals(50L, json["usage"]["prompt_tokens"].long)

            // Vertex upstream is always called through its SSE endpoint, even for non-stream clients.
            assertEquals("/v1/publishers/google/models/gemini-3.1-flash-lite:streamGenerateContent", upstream.requests[0].path)
            assertEquals("alt=sse", upstream.requests[0].query)
            assertEquals(upstream.requests.size, 2)
            val records = service.invocations.query(0).filter { it.channel == "vertex" }
            assertEquals(2, records.size)
            assertTrue(records.all { it.status == InvocationStatus.SUCCESS && it.estimatedUsd != null })
        }
    }

    @Test fun fourSeriesPrefersEuAndFailsOverToUsOn429() = runBlocking {
        val eu = vertexServer(status = 429, errorBody = """{"error":{"code":429,"message":"quota exhausted on eu","status":"RESOURCE_EXHAUSTED"}}""")
        val us = vertexServer(streamReply = {
            """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"from us"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":2,"totalTokenCount":12}}""" + "\n\n"
        })
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0003", label = "密钥三"))
        val root = Files.createTempDirectory("vertex-channel-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false)
        val state = GatewayState(GatewayPreferences(config = config, vertexKeys = keys)) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val vertex = VertexClient(state, logs,
            globalBase = eu.baseUrl, usBase = us.baseUrl, euBase = eu.baseUrl)
        val gateway = LocalGateway(state, offlineUpstream(state, logs, captures), invocations, logs, captures, vertex = vertex)
        try {
            gateway.start()
            val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
            fun post() = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/v1/chat/completions"))
                .timeout(Duration.ofSeconds(15)).header("x-api-key", config.apiKey).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    """{"model":"ver-gemini-4-argon","stream":true,"messages":[{"role":"user","content":"hi"}]}""")).build(),
                HttpResponse.BodyHandlers.ofString())

            // 4.x tries eu.rep first; a 429 there must fail over to us.rep for the same key.
            val first = post()
            assertEquals(200, first.statusCode())
            assertContains(first.body(), "from us")
            assertEquals(1, eu.hits.get())
            assertEquals(1, us.hits.get())
            assertEquals("/v1/publishers/google/models/gemini-4-argon:streamGenerateContent", us.requests.single().path)

            withTimeout(5000) { invocations.revision.first { it >= 1L } }
            val record = invocations.query(0).single()
            assertEquals("vertex", record.channel)
            assertTrue(record.events.any { it.title == "切换区域" }, "timeline must record the region failover")
            assertEquals(InvocationStatus.SUCCESS, record.status)
            val status = vertex.keyStatuses().single()
            assertTrue(status.errors >= 1L)
            // Route-level cooldown: only the failed region route is cooling for this key+model, the other is not.
            val argonRoutes = status.routes.filter { it.model == "gemini-4-argon" }
            assertEquals(2, argonRoutes.size)
            val euRoute = argonRoutes.single { it.cooling }
            assertTrue(argonRoutes.any { !it.cooling })
            assertEquals(3, euRoute.cap, "unlisted 4.x models use the conservative local cap")
            assertNull(VertexModels.quotaFor("gemini-4-argon").officialRpm)
        } finally {
            gateway.stop()
            eu.close(); us.close()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun quotaTableDistinguishesOfficialNumbersFromDynamicOnes() {
        // Official Express rate-limit table: Gemini 2.5 models are explicitly 10 requests/minute.
        val flash = VertexModels.quotaFor("gemini-2.5-flash")
        assertEquals(10, flash.rpm)
        assertEquals(10, flash.officialRpm)
        // Preview models are only listed as "Dynamic" — no official number may be invented for them.
        assertNull(VertexModels.quotaFor("gemini-3-flash-preview").officialRpm)
        assertNull(VertexModels.quotaFor("gemini-3.1-pro-preview").officialRpm)
        // Gemini 3.1 Flash-Lite / Gemini 4 are not in the Express table at all.
        assertNull(VertexModels.quotaFor("gemini-3.1-flash-lite").officialRpm)
        assertNull(VertexModels.quotaFor("gemini-4-argon").officialRpm)
        assertNull(VertexModels.quotaFor("gemini-4-carbon").officialRpm)
        // Local caps must stay positive and conservative for the heavily throttled models.
        assertTrue(VertexModels.quotaFor("gemini-3.1-pro-preview").rpm in 1..5)
        assertTrue(VertexModels.quotaFor("gemini-4-argon").rpm in 1..5)
        assertTrue(VertexModels.quotaFor("gemini-4-carbon").rpm in 1..5)
        assertTrue(VertexModels.quotaFor("ver-gemini-4-carbon").rpm == VertexModels.quotaFor("gemini-4-carbon").rpm)
        assertContains(VertexModels.quotaSummary("gemini-2.5-flash"), "官方")
        assertContains(VertexModels.quotaSummary("gemini-4-argon"), "官方未公布")
        assertContains(VertexModels.ARGON_DEPRECATION_NOTE, "gemini-4-carbon")
    }

    @Test fun routeCooldownIsPerModelAndRegionNotWholeKey() = runBlocking {
        // eu.rep throttles gemini-4-argon, us.rep serves it; a later flash-lite request must not be blocked.
        val us = vertexServer(streamReply = {
            """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":1,"totalTokenCount":6}}""" + "\n\n"
        })
        val throttled = vertexServer(status = 429, errorBody = """{"error":{"code":429,"message":"quota","status":"RESOURCE_EXHAUSTED"}}""")
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0004", label = "密钥一"))
        val root = Files.createTempDirectory("vertex-channel-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false)
        val state = GatewayState(GatewayPreferences(config = config, vertexKeys = keys)) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val vertex = VertexClient(state, logs, globalBase = us.baseUrl, usBase = us.baseUrl, euBase = throttled.baseUrl)
        val gateway = LocalGateway(state, offlineUpstream(state, logs, captures), invocations, logs, captures, vertex = vertex)
        try {
            gateway.start()
            val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
            fun post(body: String) = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/v1/chat/completions"))
                .timeout(Duration.ofSeconds(15)).header("x-api-key", config.apiKey).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())

            val first = post("""{"model":"ver-gemini-4-argon","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(200, first.statusCode())
            val throttledBefore = throttled.hits.get()
            // Same key, different model: must go to the global host (us server here), not be blocked by the 4-argon cooldown.
            val second = post("""{"model":"ver-gemini-3.1-flash-lite","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(200, second.statusCode())
            assertEquals(throttledBefore, throttled.hits.get())
            // Second 4-argon request: the cooled eu.rep route must be skipped, eu is not retried.
            val third = post("""{"model":"ver-gemini-4-argon","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(200, third.statusCode())
            assertEquals(throttledBefore, throttled.hits.get(), "cooled route must not be retried on the next request")
            val routes = vertex.keyStatuses().single().routes
            val euRoute = routes.single { it.model == "gemini-4-argon" && it.cooling }
            assertTrue(euRoute.cooling)
            assertTrue(euRoute.limit in 1..2, "429 halves the local window limit")
        } finally {
            gateway.stop()
            us.close(); throttled.close()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun localQuotaWindowRotatesAcrossKeysBeforeUpstreamLimitIsHit() = runBlocking {
        val upstream = vertexServer(streamReply = {
            """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":1,"totalTokenCount":6}}""" + "\n\n"
        })
        val keys = listOf(
            VertexKey(key = "AQ.fixture-key-0005", label = "密钥一"),
            VertexKey(key = "AQ.fixture-key-0006", label = "密钥二"),
        )
        withGateway(keys, upstream) { service ->
            // gemini-3.1-pro-preview: official "Dynamic", local cap 2/min per key.
            repeat(4) {
                val reply = service.request("/v1/chat/completions",
                    """{"model":"ver-gemini-3.1-pro-preview","messages":[{"role":"user","content":"hi"}]}""")
                assertEquals(200, reply.statusCode())
            }
            val byKey = upstream.requests.groupingBy { it.apiKey }.eachCount()
            assertEquals(2, byKey["AQ.fixture-key-0005"], "one key must not exceed its local 2/min window while the other still has quota")
            assertEquals(2, byKey["AQ.fixture-key-0006"])
            val statuses = service.vertex.keyStatuses()
            assertTrue(statuses.all { s -> s.routes.single().usedInWindow == 2 && s.routes.single().limit == 2 })
        }
    }

    @Test fun missingVertexKeyHidesModelsAndReturns503ForVerRequests() = runBlocking {
        withGateway(emptyList(), vertexServer()) { service ->
            val models = service.request("/v1/models")
            assertEquals(200, models.statusCode())
            assertTrue(!models.body().contains("ver-"), "no ver- models should be advertised without keys")
            assertContains(models.body(), "pg-gemini-4-hydrogen")

            val reply = service.request("/v1/chat/completions",
                """{"model":"ver-gemini-3.1-flash-lite","messages":[{"role":"user","content":"hi"}]}""")
            assertEquals(503, reply.statusCode())
            assertContains(reply.body(), "Vertex Express")
        }
    }

    // ---------------------------------------------------------------- fixtures

    private class RecordedRequest(val path: String, val query: String?, val apiKey: String?, val body: String)

    /** Minimal Vertex Express stand-in: records every call and answers generateContent / streamGenerateContent. */
    private class VertexServer(
        status: Int = 200,
        streamReply: (() -> String)? = null,
        nonStreamReply: (() -> String)? = null,
        errorBody: String? = null,
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val hits = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1"

        init {
            server.createContext("/") { exchange ->
                val body = exchange.requestBody.bufferedReader().use { it.readText() }
                val recorded = RecordedRequest(exchange.requestURI.path, exchange.requestURI.query,
                    exchange.requestHeaders.getFirst("x-goog-api-key"), body)
                requests += recorded
                hits.incrementAndGet()
                val failure = status != 200 && errorBody != null
                val (code, contentType, payload) = when {
                    failure -> Triple(status, "application/json", errorBody.orEmpty())
                    recorded.path.endsWith(":streamGenerateContent") ->
                        Triple(200, "text/event-stream", streamReply?.invoke() ?: "")
                    else -> Triple(200, "application/json", nonStreamReply?.invoke() ?: "{}")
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

    private fun vertexServer(
        status: Int = 200,
        streamReply: (() -> String)? = null,
        nonStreamReply: (() -> String)? = null,
        errorBody: String? = null,
    ): VertexServer = VertexServer(status, streamReply, nonStreamReply, errorBody)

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
        val vertex: VertexClient,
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

    private suspend fun withGateway(
        keys: List<VertexKey>,
        upstream: VertexServer,
        accounts: List<Account> = emptyList(),
        fusion: Boolean = false,
        test: suspend (GatewayService) -> Unit,
    ) {
        val root = Files.createTempDirectory("vertex-channel-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false, saveCaptures = false, fusionMode = fusion)
        val state = GatewayState(GatewayPreferences(config = config, accounts = accounts, vertexKeys = keys)) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val vertex = VertexClient(state, logs, globalBase = upstream.baseUrl, usBase = upstream.baseUrl, euBase = upstream.baseUrl)
        val gateway = LocalGateway(state, offlineUpstream(state, logs, captures), invocations, logs, captures, vertex = vertex)
        try {
            gateway.start()
            test(GatewayService(vertex, invocations, state, assertNotNull(gateway.boundPort), config.apiKey))
        } finally {
            gateway.stop()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    /** Chunked SSE stand-in with caller-controlled header delay and per-chunk delays. */
    private class StreamingVertexServer(
        private val headerDelayMillis: Long = 0L,
        private val chunks: List<Pair<Long, String>>,
    ) : AutoCloseable {
        val hits = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1"

        init {
            server.createContext("/") { exchange ->
                exchange.requestBody.bufferedReader().use { it.readText() }
                hits.incrementAndGet()
                if (headerDelayMillis > 0L) Thread.sleep(headerDelayMillis)
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { out ->
                    for ((delay, payload) in chunks) {
                        if (delay > 0L) Thread.sleep(delay)
                        out.write(payload.toByteArray())
                        out.flush()
                    }
                }
            }
            server.start()
        }

        override fun close() { server.stop(0) }
    }

    private suspend fun withCustomGateway(
        keys: List<VertexKey>,
        baseUrl: String,
        headerTimeoutSeconds: Long,
        streamIdleTimeoutSeconds: Long,
        test: suspend (GatewayService) -> Unit,
    ) {
        val root = Files.createTempDirectory("vertex-channel-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false, saveCaptures = false)
        val state = GatewayState(GatewayPreferences(config = config, vertexKeys = keys)) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val vertex = VertexClient(state, logs, globalBase = baseUrl, usBase = baseUrl, euBase = baseUrl,
            headerTimeoutSeconds = headerTimeoutSeconds, streamIdleTimeoutSeconds = streamIdleTimeoutSeconds)
        val gateway = LocalGateway(state, offlineUpstream(state, logs, captures), invocations, logs, captures, vertex = vertex)
        try {
            gateway.start()
            test(GatewayService(vertex, invocations, state, assertNotNull(gateway.boundPort), config.apiKey))
        } finally {
            gateway.stop()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun midStreamSilenceWithinIdleTimeoutKeepsStreaming() = runBlocking {
        val upstream = StreamingVertexServer(chunks = listOf(
            0L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"first"}]}}]}""" + "\n\n",
            2_000L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"second"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":2,"totalTokenCount":7}}""" + "\n\n",
        ))
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0011", label = "密钥十一"))
        try {
            withCustomGateway(keys, upstream.baseUrl, headerTimeoutSeconds = 30, streamIdleTimeoutSeconds = 5) { service ->
                val reply = service.request("/v1/chat/completions",
                    """{"model":"ver-gemini-3.1-flash-lite","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
                assertEquals(200, reply.statusCode())
                assertContains(reply.body(), "\"content\":\"first\"")
                assertContains(reply.body(), "\"content\":\"second\"")
            }
        } finally {
            upstream.close()
        }
    }

    @Test fun slowUpstreamHeadersFailFastOnHeaderTimeout() = runBlocking {
        val upstream = StreamingVertexServer(
            headerDelayMillis = 3_000L,
            chunks = listOf(0L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"late"}]},"finishReason":"STOP"}]}""" + "\n\n"),
        )
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0012", label = "密钥十二"))
        try {
            withCustomGateway(keys, upstream.baseUrl, headerTimeoutSeconds = 1, streamIdleTimeoutSeconds = 30) { service ->
                val started = System.nanoTime()
                val reply = service.request("/v1/chat/completions",
                    """{"model":"ver-gemini-3.1-flash-lite","stream":false,"messages":[{"role":"user","content":"hi"}]}""")
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertEquals(502, reply.statusCode())
                assertTrue(elapsedMs < 2_500L, "响应头超时必须尽快失败，实际耗时 ${elapsedMs}ms")
            }
        } finally {
            upstream.close()
        }
    }

    @Test fun idleTimerResetsOnEveryNewContentChunk() = runBlocking {
        // 总时长 2.4s 超过 1s 空闲上限，但每 600ms 就有一块新内容，因此不能判超时。
        val upstream = StreamingVertexServer(chunks = listOf(
            0L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"a"}]}}]}""" + "\n\n",
            600L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"b"}]}}]}""" + "\n\n",
            600L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"c"}]}}]}""" + "\n\n",
            600L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"d"}]}}]}""" + "\n\n",
            600L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"e"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":5,"totalTokenCount":10}}""" + "\n\n",
        ))
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0014", label = "密钥十四"))
        try {
            withCustomGateway(keys, upstream.baseUrl, headerTimeoutSeconds = 30, streamIdleTimeoutSeconds = 1) { service ->
                val reply = service.request("/v1/chat/completions",
                    """{"model":"ver-gemini-3.1-flash-lite","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
                assertEquals(200, reply.statusCode())
                assertContains(reply.body(), "\"content\":\"a\"")
                assertContains(reply.body(), "\"content\":\"e\"")
            }
        } finally {
            upstream.close()
        }
    }

    @Test fun deadStreamStillAbortsOnIdleTimeout() = runBlocking {
        val upstream = StreamingVertexServer(chunks = listOf(
            0L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"first"}]}}]}""" + "\n\n",
            3_000L to """data: {"candidates":[{"content":{"role":"model","parts":[{"text":"second"}]},"finishReason":"STOP"}]}""" + "\n\n",
        ))
        val keys = listOf(VertexKey(key = "AQ.fixture-key-0013", label = "密钥十三"))
        try {
            withCustomGateway(keys, upstream.baseUrl, headerTimeoutSeconds = 30, streamIdleTimeoutSeconds = 1) { service ->
                runCatching {
                    service.request("/v1/chat/completions",
                        """{"model":"ver-gemini-3.1-flash-lite","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
                }
                withTimeout(8_000) { service.invocations.revision.first { it >= 1L } }
                val record = service.invocations.query(0).last()
                assertEquals(InvocationStatus.ERROR, record.status)
                assertContains(record.error.orEmpty(), "没有新内容")
            }
        } finally {
            upstream.close()
        }
    }

    @Test fun catalogDetailsExposeMinimumTierForPaidModels() {
        val catalog = Catalog.merge(emptyList(), VertexModels.list())
        val openAi = catalog.list(ApiProtocol.OPENAI, emptyMap())["data"].items
        val verNeon = openAi.single { it["id"].text == "ver-gemini-4-neon" }
        assertEquals("pro", verNeon["minimum_tier"].text)
        assertEquals(true, verNeon["requires_paid_plan"].boolean)
        val pgHydrogen = openAi.single { it["id"].text == "pg-gemini-4-hydrogen" }
        assertEquals("free", pgHydrogen["minimum_tier"].text)
        assertEquals(false, pgHydrogen["requires_paid_plan"].boolean)

        // 即使没有登录账号，内置目录也必须保留 Neon/Carbon 的等级标记。
        val carbon = Catalog.details(catalog.requestEntry("gemini-4-carbon")!!.model, ApiProtocol.OPENAI)
        assertEquals("ultra", carbon["minimum_tier"].text)
        assertEquals(true, carbon["requires_paid_plan"].boolean)
        val gemini = catalog.list(ApiProtocol.GEMINI, emptyMap())["models"].items
        assertEquals("pro", gemini.single { it["name"].text == "models/ver-gemini-4-neon" }["minimumTier"].text)
    }
}
