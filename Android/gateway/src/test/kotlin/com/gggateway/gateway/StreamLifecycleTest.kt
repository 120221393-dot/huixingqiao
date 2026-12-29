package com.gggateway.gateway

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Streaming lifecycle on the local gateway (loopback client):
 * - a finished SSE answer must end with finish_reason + [DONE] and no unexpected chunk shapes;
 * - a client abort must cancel a blocked upstream read immediately even while the upstream is silent.
 */
class StreamLifecycleTest {

    private class Upstream(hold: Boolean) : AutoCloseable {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val broken = AtomicBoolean(false)
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base: String get() = "http://127.0.0.1:${server.address.port}/v1beta"

        init {
            server.createContext("/") { ex ->
                ex.requestBody.readBytes()
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, 0)
                started.countDown()
                try {
                    val out = ex.responseBody
                    fun frame(text: String?, finish: String? = null) {
                        val parts = if (text == null) "" else ""","parts":[{"text":"$text"}]"""
                        val content = if (text == null) "" else ""","content":{"role":"model"$parts}"""
                        val fin = if (finish == null) "" else ""","finishReason":"$finish""""
                        val usage = if (finish == null) "" else ""","usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":2,"totalTokenCount":12}"""
                        val json = """{"candidates":[{"index":0$content$fin}]$usage}"""
                        out.write(("data: $json\n\n").toByteArray())
                        out.flush()
                    }
                    frame("hello ")
                    if (hold) {
                        release.await(15, TimeUnit.SECONDS)
                    } else {
                        Thread.sleep(40)
                        frame("world", "STOP")
                    }
                    out.close()
                } catch (e: Exception) {
                    broken.set(true)
                }
            }
            server.start()
        }

        override fun close() {
            release.countDown()
            server.stop(0)
        }
    }

    private class Fixture(private val upstream: Upstream) : AutoCloseable {
        val root: java.io.File = Files.createTempDirectory("stream-lifecycle").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val config = GatewayConfig(port = ServerSocket(0).use { it.localPort }, ipv6Loopback = false, saveCaptures = false)
        val state = GatewayState(GatewayPreferences(config = config,
            geminiApiKeys = listOf(GeminiApiKey(key = "AIza.fixture-0101", label = "A1")))) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val gateway: LocalGateway

        init {
            val signer = object : AccountSigner {
                override suspend fun material(account: Account) = SessionMaterial("SAPISID=fixture", "", 0, "Fixture/1.0", "fixture-key")
                override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String) =
                    SignedRequest("!fixture-proof", material(account))
                override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = Unit
            }
            val pg = PlaygroundClient(state, signer, logs, captures, "http://127.0.0.1:9")
            gateway = LocalGateway(state, pg, invocations, logs, captures,
                geminiApi = GeminiApiClient(state, logs, baseUrl = upstream.base))
        }

        override fun close() {
            runBlocking { runCatching { gateway.stop() } }
            scope.cancel()
            root.deleteRecursively()
        }
    }

    private fun http(): HttpClient =
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()

    private fun chat(url: String, key: String, extra: String = ""): HttpRequest =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                """{"model":"ai-gemini-3.1-flash-lite","messages":[{"role":"user","content":"hi"}],"stream":true$extra}"""))
            .build()

    @Test fun openAiStreamEndsWithFinishUsageAndDoneInOrder() = runBlocking {
        val upstream = Upstream(hold = false)
        try {
            val f = Fixture(upstream)
            try {
                f.gateway.start()
                val url = "http://127.0.0.1:${f.gateway.boundPort}/v1/chat/completions"
                val plain = http().send(chat(url, f.config.apiKey), HttpResponse.BodyHandlers.ofString())
                assertEquals(200, plain.statusCode(), plain.body().take(300))
                val body = plain.body()
                assertContains(body, "hello ")
                assertContains(body, "world")
                assertContains(body, "\"finish_reason\":\"stop\"")
                assertContains(body, "\"choices\":[]")
                assertContains(body, "\"usage\":")
                assertContains(body, "data: [DONE]")
                // The finish frame, then the usage chunk, then [DONE]; nothing else follows.
                val finishAt = body.indexOf("\"finish_reason\":\"stop\"")
                val usageAt = body.indexOf("\"choices\":[]")
                val doneAt = body.indexOf("data: [DONE]")
                assertTrue(finishAt in 0 until usageAt && usageAt < doneAt, "unexpected SSE frame order")
                assertTrue(body.substring(doneAt + "data: [DONE]".length).isBlank(), "no frame may follow [DONE]")

                val withUsage = http().send(
                    chat(url, f.config.apiKey, ""","stream_options":{"include_usage":true}"""),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(200, withUsage.statusCode(), withUsage.body().take(300))
                assertContains(withUsage.body(), "\"choices\":[]")
                assertContains(withUsage.body(), "\"usage\":")
                assertContains(withUsage.body(), "data: [DONE]")
            } finally {
                f.close()
            }
        } finally {
            upstream.close()
        }
    }

    @Test fun clientAbortCancelsSilentUpstreamReadImmediately() = runBlocking {
        val upstream = Upstream(hold = true)
        try {
            val f = Fixture(upstream)
            try {
                f.gateway.start()
                val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
                val call = http.newCall(
                    Request.Builder().url("http://127.0.0.1:${f.gateway.boundPort}/v1/chat/completions")
                        .header("Authorization", "Bearer ${f.config.apiKey}")
                        .post("""{"model":"ai-gemini-3.1-flash-lite","messages":[{"role":"user","content":"hi"}],"stream":true}"""
                            .toRequestBody("application/json".toMediaType()))
                        .build(),
                )
                val response = call.execute()
                assertEquals(200, response.code)
                val source = response.body!!.source()
                var sawHello = false
                while (!sawHello) {
                    val line = source.readUtf8Line() ?: break
                    if ("hello " in line) sawHello = true
                }
                assertTrue(sawHello, "expected first SSE chunk before abort")
                assertTrue(upstream.started.await(5, TimeUnit.SECONDS))
                // Upstream is now completely silent (holding the stream open). The gateway must still cancel promptly.
                val cancelledAt = System.currentTimeMillis()
                call.cancel()
                val record = withTimeout(3_000) {
                    f.invocations.visible.first { it.values.any { r -> r.status != InvocationStatus.ACTIVE } }
                        .values.first { it.status != InvocationStatus.ACTIVE }
                }
                val elapsed = System.currentTimeMillis() - cancelledAt
                assertEquals(InvocationStatus.CANCELLED, record.status, "error=${record.error}")
                assertEquals(499, record.httpStatus)
                assertTrue(elapsed < 2_500, "abort must propagate to the silent upstream quickly (took ${elapsed}ms)")
            } finally {
                f.close()
            }
        } finally {
            upstream.close()
        }
    }
}
