package com.gggateway.gateway

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import kotlin.test.assertTrue

/**
 * End-to-end fusion routing: a single `fusion-<model>` request must randomly reach any eligible
 * channel (here `ai-` Gemini API and `ver-` Vertex Express, both mocked), while the original
 * channel ids keep working and a disabled fusion mode rejects `fusion-` requests.
 */
class FusionRoutingTest {

    private class DualUpstream : AutoCloseable {
        val requests = CopyOnWriteArrayList<Pair<String, String?>>()
        val vertexHits = AtomicInteger()
        val aiHits = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val vertexBase: String get() = "http://127.0.0.1:${server.address.port}/v1"
        val aiBase: String get() = "http://127.0.0.1:${server.address.port}/v1beta"

        init {
            server.createContext("/") { exchange ->
                exchange.requestBody.bufferedReader().use { it.readText() }
                val path = exchange.requestURI.path
                requests += path to exchange.requestHeaders.getFirst("x-goog-api-key")
                val fromAi = path.startsWith("/v1beta/")
                val text = if (fromAi) {
                    aiHits.incrementAndGet()
                    "from-ai"
                } else {
                    vertexHits.incrementAndGet()
                    "from-ver"
                }
                val payload = "data: " + """{"candidates":[{"content":{"role":"model","parts":[{"text":"$text"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":2,"totalTokenCount":12}}""" + "\n\n"
                val bytes = payload.toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        override fun close() { server.stop(0) }
    }

    private fun offlineUpstream(state: GatewayState, logs: RuntimeLogStore, captures: RawTrafficStore): PlaygroundClient {
        val signer = object : AccountSigner {
            override suspend fun material(account: Account) = SessionMaterial("SAPISID=fixture", "", 0, "Fixture/1.0", "fixture-key")
            override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String) =
                SignedRequest("!fixture-proof", material(account))
            override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = Unit
        }
        return PlaygroundClient(state, signer, logs, captures, "http://127.0.0.1:9")
    }

    private suspend fun withFusionGateway(
        upstream: DualUpstream,
        fusion: Boolean,
        bareFusion: Boolean = false,
        test: suspend (port: Int, key: String, invocations: InvocationStore) -> Unit,
    ) {
        val root = Files.createTempDirectory("fusion-routing-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false, saveCaptures = false,
            fusionMode = fusion, bareFusionMode = bareFusion)
        val preferences = GatewayPreferences(
            config = config,
            vertexKeys = listOf(
                VertexKey(key = "AQ.fixture-key-0101", label = "V1"),
                VertexKey(key = "AQ.fixture-key-0102", label = "V2"),
            ),
            geminiApiKeys = listOf(
                GeminiApiKey(key = "AIza.fixture-0101", label = "A1"),
                GeminiApiKey(key = "AIza.fixture-0102", label = "A2"),
            ),
        )
        val state = GatewayState(preferences) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val vertex = VertexClient(state, logs, globalBase = upstream.vertexBase, usBase = upstream.vertexBase, euBase = upstream.vertexBase)
        val geminiApi = GeminiApiClient(state, logs, baseUrl = upstream.aiBase)
        val gateway = LocalGateway(state, offlineUpstream(state, logs, captures), invocations, logs, captures,
            vertex = vertex, geminiApi = geminiApi)
        try {
            gateway.start()
            test(assertNotNull(gateway.boundPort), config.apiKey, invocations)
        } finally {
            gateway.stop()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    private fun client(): HttpClient =
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()

    private fun post(base: HttpClient, port: Int, key: String, model: String): HttpResponse<String> =
        base.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/v1/chat/completions"))
                .timeout(Duration.ofSeconds(20))
                .header("x-api-key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    """{"model":"$model","messages":[{"role":"user","content":"hi"}]}"""))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test fun fusionModelRandomlyRoutesAcrossChannelsAndOriginalIdsStillWork() = runBlocking {
        val upstream = DualUpstream()
        try {
            withFusionGateway(upstream, fusion = true) { port, key, invocations ->
                val http = client()
                val models = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/v1/models"))
                        .header("x-api-key", key).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(200, models.statusCode())
                val listed = parseJson(models.body())["data"].items.mapNotNull { it["id"].text }
                assertContains(listed, "fusion-gemini-3.1-flash-lite")
                assertContains(listed, "ver-gemini-3.1-flash-lite")
                assertContains(listed, "ai-gemini-3.1-flash-lite")

                val rounds = 20
                var aiResponses = 0
                var vertexResponses = 0
                repeat(rounds) {
                    val reply = post(http, port, key, "fusion-gemini-3.1-flash-lite")
                    assertEquals(200, reply.statusCode(), "fusion request #$it failed: ${reply.body().take(300)}")
                    when {
                        reply.body().contains("from-ai") -> aiResponses++
                        reply.body().contains("from-ver") -> vertexResponses++
                        else -> error("unexpected fusion reply: ${reply.body().take(300)}")
                    }
                }
                assertEquals(rounds, aiResponses + vertexResponses)
                assertTrue(aiResponses > 0 && vertexResponses > 0,
                    "20 random fusion requests must hit both channels (ai=$aiResponses, vertex=$vertexResponses)")
                assertEquals(aiResponses, upstream.aiHits.get(), "every ai response must come from an actual ai- upstream call")
                assertEquals(vertexResponses, upstream.vertexHits.get())

                withTimeout(5000) { invocations.revision.first { it >= rounds.toLong() } }
                val records = invocations.query(0).filter { it.model == "fusion-gemini-3.1-flash-lite" }
                assertEquals(rounds, records.size)
                val channels = records.map { it.channel }.toSet()
                assertEquals(setOf("vertex", "gemini-api"), channels)
                assertTrue(records.all { it.status == InvocationStatus.SUCCESS })
                assertTrue(records.all { it.upstreamModel.startsWith("ver-") || it.upstreamModel.startsWith("ai-") })

                // The explicit per-channel ids keep working when fusion mode is on.
                val explicitAi = post(http, port, key, "ai-gemini-3.1-flash-lite")
                assertEquals(200, explicitAi.statusCode())
                assertContains(explicitAi.body(), "from-ai")
                val explicitVer = post(http, port, key, "ver-gemini-3.1-flash-lite")
                assertEquals(200, explicitVer.statusCode())
                assertContains(explicitVer.body(), "from-ver")

                // Unknown fused model is a 404, not a silent fallback.
                val unknown = post(http, port, key, "fusion-gemini-9-experimental")
                assertEquals(404, unknown.statusCode())
            }
        } finally {
            upstream.close()
        }
    }

    @Test fun disabledFusionModeHidesAndRejectsFusionModels() = runBlocking {
        val upstream = DualUpstream()
        try {
            withFusionGateway(upstream, fusion = false) { port, key, _ ->
                val http = client()
                val models = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/v1/models"))
                        .header("x-api-key", key).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                val listed = parseJson(models.body())["data"].items.mapNotNull { it["id"].text }
                assertTrue(listed.none { it.startsWith(FusionModels.PREFIX) })
                assertFalse(listed.isEmpty())

                val reply = post(http, port, key, "fusion-gemini-3.1-flash-lite")
                assertEquals(404, reply.statusCode())
                assertContains(reply.body(), "融合模式未开启")
                assertEquals(0, upstream.aiHits.get() + upstream.vertexHits.get())
            }
        } finally {
            upstream.close()
        }
    }

    @Test fun bareFusionListsPrefixFreeUniqueModelsAndRandomlyRoutesAcrossChannels() = runBlocking {
        val upstream = DualUpstream()
        try {
            withFusionGateway(upstream, fusion = false, bareFusion = true) { port, key, invocations ->
                val http = client()
                val models = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/v1/models"))
                        .header("x-api-key", key).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(200, models.statusCode())
                val listed = parseJson(models.body())["data"].items.mapNotNull { it["id"].text }
                assertContains(listed, "gemini-3.1-flash-lite")
                assertEquals(listed.distinct(), listed, "each model must be listed only once")
                val knownPrefixes = listOf("pg-", "ver-", "rb-", "ai-", FusionModels.PREFIX)
                assertTrue(listed.none { id -> knownPrefixes.any { id.startsWith(it) } },
                    "bare fusion listing must not expose channel prefixes: $listed")

                val rounds = 20
                var aiResponses = 0
                var vertexResponses = 0
                repeat(rounds) {
                    val reply = post(http, port, key, "gemini-3.1-flash-lite")
                    assertEquals(200, reply.statusCode(), "bare fusion request #$it failed: ${reply.body().take(300)}")
                    when {
                        reply.body().contains("from-ai") -> aiResponses++
                        reply.body().contains("from-ver") -> vertexResponses++
                        else -> error("unexpected bare fusion reply: ${reply.body().take(300)}")
                    }
                }
                assertEquals(rounds, aiResponses + vertexResponses)
                assertTrue(aiResponses > 0 && vertexResponses > 0,
                    "20 random bare fusion requests must hit both channels (ai=$aiResponses, vertex=$vertexResponses)")
                assertEquals(aiResponses, upstream.aiHits.get())
                assertEquals(vertexResponses, upstream.vertexHits.get())

                withTimeout(5000) { invocations.revision.first { it >= rounds.toLong() } }
                val records = invocations.query(0).filter { it.model == "gemini-3.1-flash-lite" }
                assertEquals(rounds, records.size)
                assertEquals(setOf("vertex", "gemini-api"), records.map { it.channel }.toSet())
                assertTrue(records.all { it.status == InvocationStatus.SUCCESS })
                assertTrue(records.all { it.upstreamModel.startsWith("ver-") || it.upstreamModel.startsWith("ai-") })

                // Prefixed ids keep working alongside the unprefixed listing.
                val explicitAi = post(http, port, key, "ai-gemini-3.1-flash-lite")
                assertEquals(200, explicitAi.statusCode())
                assertContains(explicitAi.body(), "from-ai")
                val explicitVer = post(http, port, key, "ver-gemini-3.1-flash-lite")
                assertEquals(200, explicitVer.statusCode())
                assertContains(explicitVer.body(), "from-ver")

                val unknown = post(http, port, key, "gemini-9-experimental")
                assertEquals(404, unknown.statusCode())
            }
        } finally {
            upstream.close()
        }
    }

    @Test fun disabledBareFusionKeepsPrefixedListing() = runBlocking {
        val upstream = DualUpstream()
        try {
            withFusionGateway(upstream, fusion = false, bareFusion = false) { port, key, _ ->
                val http = client()
                val models = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/v1/models"))
                        .header("x-api-key", key).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                val listed = parseJson(models.body())["data"].items.mapNotNull { it["id"].text }
                assertContains(listed, "ver-gemini-3.1-flash-lite")
                assertContains(listed, "ai-gemini-3.1-flash-lite")
                assertTrue("gemini-3.1-flash-lite" !in listed, "bare ids must not be listed while the switch is off: $listed")
                assertTrue(listed.all { id -> listOf("pg-", "ver-", "rb-", "ai-").any { id.startsWith(it) } })
            }
        } finally {
            upstream.close()
        }
    }
}
