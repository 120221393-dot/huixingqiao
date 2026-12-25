package com.gggateway.gateway

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RobinChannelTest {

    @Test fun tokenEstimateMatchesBytesOverFour() {
        assertEquals(0L, estimateRobinTokens(""))
        assertEquals(1L, estimateRobinTokens("hi"))
        assertEquals(2L, estimateRobinTokens("Hello"))
        assertEquals(2L, estimateRobinTokens("你好"))
        assertEquals(1L, estimateRobinTokens("汇"))
    }

    @Test fun catalogResolvesModelsAliasesAndTierRules() {
        val auto = RobinModels.resolve("rb-gemini-auto")
        assertNotNull(auto)
        assertEquals("gemini-auto", auto.model.name)
        assertEquals("rb-gemini-auto", auto.model.id)
        assertNull(auto.model.minimumTier)

        val alias = RobinModels.resolve("models/rb-gemini-hydrogen")
        assertNotNull(alias, "legacy alias gemini-hydrogen must resolve to gemini-helium")
        assertEquals("gemini-helium", alias.model.name)

        val legacyNeon = RobinModels.resolve("rb-gemini-neon")!!
        assertEquals("gemini-4-neon", legacyNeon.model.name, "Robin2API code stays accepted as alias")
        assertEquals("Gemini 4 Neon", legacyNeon.model.displayName)

        val flashLite = RobinModels.resolve("rb-gemini-flash-lite")!!
        assertEquals("gemini-3.5-flash-lite", flashLite.model.name)
        assertEquals("rb-gemini-3.5-flash-lite", flashLite.model.id)
        assertEquals("Gemini 3.5 Flash-Lite", flashLite.model.displayName)

        val carbon = RobinModels.resolve("rb-gemini-4-carbon")!!
        assertEquals(AccountTier.ULTRA, carbon.model.minimumTier)
        assertEquals(RobinModels.PREFIX, carbon.model.prefix)
        assertTrue(carbon.model.effectiveRequiresPaidPlan)

        assertTrue(RobinModels.tierAllows("free", "free"))
        assertTrue(!RobinModels.tierAllows("free", "pro"))
        assertTrue(!RobinModels.tierAllows("plus", "pro"))
        assertTrue(RobinModels.tierAllows("pro", "pro"))
        assertTrue(!RobinModels.tierAllows("pro", "ultra"))
        assertTrue(RobinModels.tierAllows("ultra_pro", "ultra"))
        assertTrue(!RobinModels.tierAllows("unknown", "pro"))
        assertTrue(RobinModels.tierAllows("unknown", "free"))
        assertNull(RobinModels.resolve("web-gemini-flash"))
    }

    @Test fun turnWireCarriesModeThinkingSystemAndThreeFrames() {
        val wire = RobinWire.turnRequest("hello", "be brief", modeCategory = 3, thinkingLevel = 2)
        val frames = RobinGrpcDecoder().feed(wire)
        assertEquals(3, frames.size)
        val f1 = RobinWire.parse(frames[0])
        assertEquals(1L, RobinWire.varintField(f1, 1))
        val init = RobinWire.parse(RobinWire.bytesField(f1, 1000)!!)
        val templateOuter = RobinWire.parse(RobinWire.bytesField(init, 1001)!!)
        val templateBytes = RobinWire.bytesField(templateOuter, 1)!!
        val template = RobinWire.parse(templateBytes)
        assertEquals(3L, RobinWire.varintField(template, 47))
        assertEquals(2L, RobinWire.varintField(template, 48))
        assertEquals(0L, RobinWire.varintField(template, 56))
        val query = RobinWire.parse(RobinWire.bytesField(template, 1)!!)
        assertEquals("hello", String(RobinWire.bytesField(query, 1)!!, StandardCharsets.UTF_8))
        val system = RobinWire.parse(RobinWire.bytesField(template, 29)!!)
        assertEquals("be brief", String(RobinWire.bytesField(system, 4)!!, StandardCharsets.UTF_8))
        assertNotNull(RobinWire.bytesField(template, 13), "metadata must ride in field 13")
        // Field 6 -> nested field 2 -> packed capabilities includes 529 (subscription tier).
        val capsOuter = RobinWire.parse(RobinWire.bytesField(template, 13)!!)
        val caps = RobinWire.bytesField(RobinWire.parse(RobinWire.bytesField(capsOuter, 6)!!), 2)
        assertTrue(caps != null && caps.toList() == listOf(0x91.toByte(), 0x04.toByte()), "metadata capabilities must request tier field 529")

        val f2 = RobinWire.parse(frames[1])
        val user = RobinWire.parse(RobinWire.bytesField(f2, 1007)!!)
        assertEquals("hello", String(RobinWire.bytesField(user, 1)!!, StandardCharsets.UTF_8))

        val autoWire = RobinWire.turnRequest("hi", "", modeCategory = null, thinkingLevel = null)
        val autoTemplate = RobinWire.parse(
            RobinWire.bytesField(RobinWire.parse(RobinWire.bytesField(RobinWire.parse(RobinGrpcDecoder().feed(autoWire)[0]), 1000)!!), 1001)!!,
        ).let { RobinWire.parse(RobinWire.bytesField(it, 1)!!) }
        assertNull(RobinWire.varintField(autoTemplate, 47), "auto mode omits mode category")
        assertNull(RobinWire.varintField(autoTemplate, 48), "auto mode omits thinking level")
        assertEquals(1L, RobinWire.varintField(autoTemplate, 56), "auto mode enables smart model selection")
    }

    @Test fun streamFramesDecodeCumulativeTextAndDeltas() {
        val first = responseFrame("Hel", completed = false, convId = "conv-1")
        val second = responseFrame("Hello", completed = true, convId = "conv-1")
        val chunks = first + second
        // Feed byte by byte to exercise partial headers and bodies.
        val decoder = RobinGrpcDecoder()
        val frames = ArrayList<ByteArray>()
        for (b in chunks) frames += decoder.feed(byteArrayOf(b))
        decoder.finish()
        assertEquals(2, frames.size)
        val g1 = RobinWire.decodeGenerate(frames[0])!!
        assertEquals("Hel", g1.text)
        assertTrue(!g1.completed)
        assertEquals("conv-1", g1.conversationId)
        val g2 = RobinWire.decodeGenerate(frames[1])!!
        assertEquals("Hello", g2.text)
        assertTrue(g2.completed)

        var seen = ""
        val deltas = ArrayList<String>()
        for (g in listOf(g1, g2)) deltaInto(g.text, seen)?.let { (delta, next) -> seen = next; deltas += delta }
        assertEquals(listOf("Hel", "lo"), deltas)
        assertEquals("!", RobinWire.revisedDelta("Hello world", "Hello world!"))
        assertEquals("", RobinWire.revisedDelta("Hello world", "Hello worl"))
    }

    private fun deltaInto(next: String?, prev: String): Pair<String, String>? {
        if (next == null) return null
        val delta = RobinWire.revisedDelta(prev, next)
        return if (delta.isEmpty()) null else delta to next
    }

    @Test fun oauthBeginBuildsPkceUrlAndCompletesTokenExchange() = runBlocking {
        val session = RobinOAuth.begin(port = 18999)
        assertContains(session.authUrl, "client_id=${RobinOAuth.CLIENT_ID}")
        assertContains(session.authUrl, "redirect_uri=http%3A%2F%2F127.0.0.1%3A18999")
        assertContains(session.authUrl, "code_challenge_method=S256")
        assertContains(session.authUrl, "access_type=offline")
        assertContains(session.authUrl, "state=${session.state}")
        assertContains(session.authUrl, "scope=")
        assertContains(session.authUrl, "auth%2Fassistant")
        assertEquals("http://127.0.0.1:18999", session.redirectUri)

        val callback = "http://127.0.0.1:18999/?state=${session.state}&code=auth-code-123&scope=email"
        assertEquals("auth-code-123", RobinOAuth.extractCode(session, callback))
        assertEquals("auth-code-123", RobinOAuth.extractCode(session, "state=${session.state}&code=auth-code-123"))
        assertFailsWith<GatewayFailure> { RobinOAuth.extractCode(session, "http://127.0.0.1:18999/?state=wrong&code=x") }
        assertFailsWith<GatewayFailure> { RobinOAuth.extractCode(session, "http://127.0.0.1:18999/?state=${session.state}&error=access_denied") }

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val captured = ArrayList<String>()
        server.createContext("/token") { exchange ->
            val body = exchange.requestBody.bufferedReader().use { it.readText() }
            captured += body
            val json = """{"access_token":"at-1","refresh_token":"rt-1","expires_in":3600,"scope":"openid"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, json.size.toLong())
            exchange.responseBody.use { it.write(json) }
        }
        server.start()
        try {
            val tokenUrl = "http://127.0.0.1:${server.address.port}/token"
            val tokens = RobinOAuth.complete(session, callback, tokenUrl = tokenUrl)
            assertEquals("at-1", tokens.accessToken)
            assertEquals("rt-1", tokens.refreshToken)
            assertEquals(3600L, tokens.expiresInSeconds)
            val form = captured.single().split('&').associate {
                val pair = it.split('=', limit = 2)
                URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
            }
            assertEquals("authorization_code", form["grant_type"])
            assertEquals("auth-code-123", form["code"])
            assertEquals(session.verifier, form["code_verifier"])
            assertEquals(session.redirectUri, form["redirect_uri"])
            assertEquals(RobinOAuth.CLIENT_ID, form["client_id"])
            val refreshed = RobinOAuth.refresh("rt-1", tokenUrl = tokenUrl)
            assertEquals("at-1", refreshed.accessToken)
            assertContains(captured.last(), "grant_type=refresh_token")
        } finally {
            server.stop(0)
        }
    }

    @Test fun gatewayListsRobinModelsAndStreamsProcessQuery() = runBlocking {
        val server = FakeRobinServer { exchange, body ->
            when (exchange.requestURI.path) {
                RobinClient.RPC_PROCESS_QUERY -> {
                    val frames = responseFrame("Hel", false, "conv-9") + responseFrame("Hello", true, "conv-9")
                    respondGrpc(exchange, frames)
                }
                RobinClient.RPC_DELETE_CONVERSATION -> respondGrpc(exchange, RobinWire.grpcFrame(ByteArray(0)))
                else -> {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                }
            }
        }
        val account = RobinAccount(
            id = "r1", label = "Robin 账号一", email = "a@example.com", enabled = true, signedIn = true,
            accessToken = "access-1", refreshToken = "refresh-1", expiresAt = System.currentTimeMillis() + 3_600_000L, tier = "pro",
        )
        withRobinGateway(server, listOf(account)) { service ->
            val models = service.request("/v1/models")
            assertEquals(200, models.statusCode(), models.body())
            assertContains(models.body(), "\"rb-gemini-4-neon\"")
            assertContains(models.body(), "\"rb-gemini-helium\"")
            assertContains(models.body(), "\"rb-gemini-auto\"")
            assertContains(models.body(), "\"rb-gemini-3.5-flash-lite\"")
            assertTrue(!models.body().contains("\"rb-gemini-4-carbon\""), "ultra-only model must be hidden for a pro account")

            val reply = service.request(
                "/v1/chat/completions",
                """{"model":"rb-gemini-4-neon","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
            )
            assertEquals(200, reply.statusCode(), reply.body())
            assertContains(reply.body(), "Hel")
            assertContains(reply.body(), "lo")
            assertContains(reply.body(), "\"finish_reason\":\"stop\"")
            assertContains(reply.body(), "\"prompt_tokens\":1", message = "Robin response carries estimated prompt tokens")
            assertContains(reply.body(), "\"completion_tokens\":2", message = "Robin response carries estimated completion tokens")
            withTimeout(5000) { service.invocations.revision.first { it >= 1L } }
            val record = service.invocations.query(0).single()
            assertEquals(InvocationStatus.SUCCESS, record.status)
            assertEquals(RobinModels.CHANNEL, record.channel)
            assertEquals("rb-gemini-4-neon", record.upstreamModel)
            assertEquals("Bearer access-1", server.authorization.last())
            assertEquals(estimateRobinTokens("hi"), record.inputTokens, "input tokens are estimated from the prompt")
            assertEquals(estimateRobinTokens("Hello"), record.outputTokens, "output tokens are estimated from the answer")
            assertEquals(record.inputTokens!! + record.outputTokens!!, record.totalTokens)
            val sentFrames = RobinGrpcDecoder().feed(server.processBody.single())
            assertEquals(3, sentFrames.size)
            val template = RobinWire.parse(
                RobinWire.bytesField(
                    RobinWire.parse(RobinWire.bytesField(RobinWire.parse(sentFrames[0]), 1000)!!),
                    1001,
                )!!,
            ).let { RobinWire.parse(RobinWire.bytesField(it, 1)!!) }
            assertEquals(3L, RobinWire.varintField(template, 47), "neon must send mode category 3")

            val denied = service.request(
                "/v1/chat/completions",
                """{"model":"rb-gemini-4-carbon","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
            )
            assertEquals(403, denied.statusCode(), denied.body())
            assertContains(denied.body(), "ultra")

            val alias = service.request(
                "/v1/chat/completions",
                """{"model":"rb-gemini-hydrogen","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
            )
            assertEquals(200, alias.statusCode(), alias.body())
            val legacy = service.request(
                "/v1/chat/completions",
                """{"model":"rb-gemini-neon","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
            )
            assertEquals(200, legacy.statusCode(), legacy.body())
        }
    }

    @Test fun trailingFramesAfterCompletedAreDrainedBeforeStop() = runBlocking {
        val first = responseFrame("Hel", completed = true, convId = "conv-d")
        val second = responseFrame("Hello", completed = false, convId = "conv-d")
        val all = first + second
        val server = FakeRobinServer { exchange, _ ->
            when (exchange.requestURI.path) {
                RobinClient.RPC_PROCESS_QUERY -> {
                    exchange.responseHeaders.add("Content-Type", "application/grpc")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.write(first)
                    exchange.responseBody.flush()
                    Thread.sleep(120)
                    exchange.responseBody.write(second)
                    exchange.responseBody.flush()
                    Thread.sleep(2500)
                    runCatching { exchange.responseBody.close() }
                }
                RobinClient.RPC_DELETE_CONVERSATION -> respondGrpc(exchange, RobinWire.grpcFrame(ByteArray(0)))
                else -> {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                }
            }
        }
        val account = RobinAccount(
            id = "r1", label = "Robin 账号一", email = "a@example.com", enabled = true, signedIn = true,
            accessToken = "access-1", refreshToken = "refresh-1", expiresAt = System.currentTimeMillis() + 3_600_000L, tier = "pro",
        )
        withRobinGateway(server, listOf(account)) { service ->
            val startedAt = System.nanoTime()
            val reply = service.request(
                "/v1/chat/completions",
                """{"model":"rb-gemini-4-neon","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
            )
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            assertEquals(200, reply.statusCode(), reply.body())
            assertContains(reply.body(), "Hel")
            assertTrue(reply.body().contains("lo"), "text after the completed marker must not be dropped")
            assertContains(reply.body(), "\"finish_reason\":\"stop\"")
            assertTrue(elapsedMs < 2500, "completion drain should end before the upstream closes, took $elapsedMs ms")
        }
    }

    @Test fun streamWithPartialFrameReportsTruncationInsteadOfNormalStop() = runBlocking {
        val truncated = responseFrame("Hel", completed = false, convId = "conv-t") +
            byteArrayOf(0, 0, 0, 0, 10, 1, 2)
        val server = FakeRobinServer { exchange, _ ->
            when (exchange.requestURI.path) {
                RobinClient.RPC_PROCESS_QUERY -> respondGrpc(exchange, truncated)
                RobinClient.RPC_DELETE_CONVERSATION -> respondGrpc(exchange, RobinWire.grpcFrame(ByteArray(0)))
                else -> {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                }
            }
        }
        val account = RobinAccount(
            id = "r1", label = "Robin 账号一", email = "a@example.com", enabled = true, signedIn = true,
            accessToken = "access-1", refreshToken = "refresh-1", expiresAt = System.currentTimeMillis() + 3_600_000L, tier = "pro",
        )
        withRobinGateway(server, listOf(account)) { service ->
            val reply = service.request(
                "/v1/chat/completions",
                """{"model":"rb-gemini-4-neon","stream":true,"messages":[{"role":"user","content":"hi"}]}""",
            )
            assertEquals(200, reply.statusCode(), reply.body())
            assertContains(reply.body(), "Hel")
            assertContains(reply.body(), "响应帧不完整")
            assertTrue(!reply.body().contains("\"finish_reason\":\"stop\""), reply.body())
            withTimeout(5000) { service.invocations.revision.first { it >= 1L } }
            val record = service.invocations.query(0).single()
            assertEquals(InvocationStatus.ERROR, record.status)
        }
    }

    // ---- fixtures ----

    private fun responseFrame(text: String, completed: Boolean, convId: String, downgrade: Int? = null): ByteArray {
        val model = RobinWire.concat(
            RobinWire.fieldBytes(1, RobinWire.fieldString(1, "resp-1")),
            RobinWire.fieldBytes(2, RobinWire.fieldString(1, text)),
        )
        var fields = RobinWire.concat(
            RobinWire.fieldBytes(1, model),
            RobinWire.fieldBytes(2, RobinWire.fieldString(1, convId)),
        )
        if (completed) fields += RobinWire.fieldVarint(9, 1)
        if (downgrade != null) fields += RobinWire.fieldVarint(31, downgrade.toLong())
        val wrapper = RobinWire.fieldBytes(1, fields)
        return RobinWire.grpcFrame(RobinWire.fieldBytes(1003, wrapper))
    }

    private fun respondGrpc(exchange: HttpExchange, bytes: ByteArray) {
        exchange.responseHeaders.add("Content-Type", "application/grpc")
        exchange.responseHeaders.add("Grpc-Status", "0")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private class FakeRobinServer(private val onPost: (HttpExchange, String) -> Unit) : AutoCloseable {
        val headers = CopyOnWriteArrayList<Map<String, String>>()
        val processBody = CopyOnWriteArrayList<ByteArray>()
        val authorization = CopyOnWriteArrayList<String>()
        private val executor = Executors.newCachedThreadPool()
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.executor = executor
            server.createContext("/") { exchange ->
                val body = exchange.requestBody.readBytes()
                headers += exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(", ") }
                authorization += exchange.requestHeaders.getFirst("Authorization").orEmpty()
                if (exchange.requestURI.path == RobinClient.RPC_PROCESS_QUERY) processBody += body
                onPost(exchange, String(body, StandardCharsets.ISO_8859_1))
            }
            server.start()
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private class Service(
        val robin: RobinClient,
        val invocations: InvocationStore,
        val state: GatewayState,
        val port: Int,
        val key: String,
    ) {
        val client: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build()

        fun request(path: String, json: String? = null): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .timeout(Duration.ofSeconds(15)).header("x-api-key", key)
            if (json != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json))
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }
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

    private suspend fun withRobinGateway(
        server: FakeRobinServer,
        accounts: List<RobinAccount>,
        test: suspend (Service) -> Unit,
    ) {
        val root = Files.createTempDirectory("robin-channel-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false)
        val state = GatewayState(GatewayPreferences(config = config, robinAccounts = accounts)) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val robin = RobinClient(state, logs, origin = server.baseUrl)
        val gateway = LocalGateway(state, offlineUpstream(state, logs, captures), invocations, logs, captures, robin = robin)
        try {
            gateway.start()
            test(Service(robin, invocations, state, port, config.apiKey))
        } finally {
            gateway.stop()
            scope.cancel()
            root.deleteRecursively()
            server.close()
        }
    }

    @Test fun robinPromptMergesLongSystemIntoMainText() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root = java.io.File.createTempFile("robin-prompt-test", "").apply { delete(); mkdirs() }
        try {
            val client = RobinClient(
                GatewayState(GatewayPreferences()) {},
                RuntimeLogStore(root, { GatewayConfig() }, scope),
            )
            val body = kotlinx.serialization.json.Json.parseToJsonElement("""
                {"systemInstruction":{"parts":[{"text":"角色卡与世界书设定"}]},
                 "contents":[{"role":"user","parts":[{"text":"本轮剧情输入"}]}]}
            """.trimIndent()) as kotlinx.serialization.json.JsonObject
            val (prompt, system) = client.buildRobinPrompt(body)
            assertEquals("", system)
            assertContains(prompt, "[System Instructions]\n角色卡与世界书设定\n\n本轮剧情输入")
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            root.deleteRecursively()
        }
    }
}
