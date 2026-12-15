package com.gggateway.gateway

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpstreamDiagnosticsTest {
    private val request = Request.Builder().url("https://example.invalid/?key=private-value").build()
    private val call = OkHttpClient().newCall(request)
    private val address = InetSocketAddress.createUnresolved("example.invalid", 443)

    @Test fun timingUsesObservedMilestonesOnly() {
        var time = 0L
        val trace = UpstreamTimings(now = { time })
        val error = SocketTimeoutException("timeout private-value")
        fun status() = trace.failure("ListModels", error)
        assertTrue("阶段未知" in status())
        trace.dnsStart(call, "example.invalid")
        time += 27
        assertTrue("DNS 解析" in status())
        trace.dnsEnd(call, "example.invalid", emptyList())
        trace.connectStart(call, address, Proxy.NO_PROXY)
        time += 55
        assertTrue("建立 TCP 连接" in status())
        trace.secureConnectStart(call)
        time += 108
        assertTrue("TLS 握手" in status())
        trace.secureConnectEnd(call, null)
        trace.connectEnd(call, address, Proxy.NO_PROXY, Protocol.HTTP_2)
        trace.requestHeadersStart(call)
        time += 8
        assertTrue("发送请求" in status())
        trace.requestHeadersEnd(call, request)
        time += 600
        assertTrue("等待上游响应头" in status())
        val response = Response.Builder().request(request).protocol(Protocol.HTTP_2).code(200).message("OK").build()
        trace.responseHeadersEnd(call, response)
        time += 302
        val result = status()
        for (text in listOf("上游传输超时", "接收上游响应", "endpoint=ListModels", "proto=h2", "taskMs=1100",
            "dnsMs=27", "connectMs=55", "tlsMs=108", "sendMs=8", "waitMs=600", "receiveMs=302")) {
            assertTrue(text in result, result)
        }
        assertFalse("private-value" in result || "example.invalid" in result)
    }

    @Test fun waaDnsFailureHasRequestAndAccountWithoutSensitiveText() = runBlocking {
        val dir = Files.createTempDirectory("gateway-network-trace").toFile()
        val job = Job()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val logs = RuntimeLogStore(dir, { GatewayConfig(retainLogs = false) }, scope)
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
                .dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String): List<java.net.InetAddress> =
                        throw UnknownHostException("private-value")
                }).callTimeout(5, TimeUnit.SECONDS).build()
            val waa = WaaNetworkClient(client, pageOrigin = "https://example.invalid")
            val cookies = object : WaaCookieBridge {
                override suspend fun cookiesFor(url: String): String = "SID=private-value"
                override suspend fun acceptSetCookies(url: String, headers: List<String>) {}
            }
            val trace = UpstreamDiagnostics(logs, "F86D4A-user", "request-01")
            assertFailsWith<UnknownHostException> {
                withContext(trace) { waa.fetchPageMetadata(0, "offline-test", cookies) }
            }
            val entry = logs.latest.value.single { it.category == "UpstreamNet" }
            for (field in listOf("[F86D4A]", "[request-01]", "DNS 解析", "AIStudioPage", "dnsMs=", "taskMs=")) {
                assertTrue(field in entry.message, entry.message)
            }
            assertFalse("private-value" in entry.message || "example.invalid" in entry.message)
            client.dispatcher.executorService.shutdown()
        } finally {
            job.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    @Test fun scriptFailuresUseOnlyKnownKindsAndNumericPositions() {
        assertTrue("脚本回调" in ScriptDiagnostics.describe("initTimeout", "", 0, 0))
        assertTrue("脚本回调" in ScriptDiagnostics.describe("signTimeout", "", 0, 0))
        assertEquals("JavaScript 异常 TypeError，第 8 行第 21 列",
            ScriptDiagnostics.describe("exception","TypeError",8,21))
        assertEquals("JavaScript 异常", ScriptDiagnostics.describe("secret-key","secret-token",0,12))
    }

    @Test fun outerTimeoutIncludesTheLastActivePhase() = runBlocking {
        val dir = Files.createTempDirectory("gateway-outer-trace").toFile()
        val job = Job()
        try {
            val logs = RuntimeLogStore(dir, { GatewayConfig(retainLogs = false) }, CoroutineScope(coroutineContext + job))
            val trace = UpstreamDiagnostics(logs, "F86D4A")
            val timing = UpstreamTimings()
            trace.begin("GetLoggingContext",timing)
            timing.secureConnectStart(call)
            trace.timeout("WAA 签名总等待超时",45000,"background")
            val log = logs.latest.value.last().message
            assertTrue("GetLoggingContext" in log && "TLS 握手" in log && "elapsedMs=45000" in log)
            trace.step("WAA 续签快照计算")
            trace.timeout("WAA 续签快照等待超时",15000,"active")
            assertFalse("TLS" in logs.latest.value.last().message)
        } finally {
            job.cancelAndJoin()
            dir.deleteRecursively()
        }
    }
}
