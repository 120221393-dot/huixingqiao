package com.gggateway.gateway

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 调用记录 / 请求与响应 / 错误中心都必须在本机持久化，关闭重开后仍能看到。 */
class RecordPersistenceTest {

    @Test fun invocationRecordsSurviveReopenAndStayVisibleInCurrentCycle() = runBlocking {
        val dir = Files.createTempDirectory("hxq-inv-persist").toFile()
        try {
            val config = GatewayConfig()
            val store = InvocationStore(dir) { config }
            val now = Instant.now()
            val failed = InvocationRecord(
                startedAt = now.toEpochMilli(), path = "/chat/completions", protocol = ApiProtocol.OPENAI,
                model = "pg-gemini-4-hydrogen", upstreamModel = "gemini-4-hydrogen", status = InvocationStatus.ERROR,
                accountLabel = "账号 1", tier = AccountTier.FREE, httpStatus = 403, error = "Region not supported.",
                durationMs = 8050, events = listOf(InvocationEvent(0, "收到请求", "POST /chat/completions")),
            )
            val ok = InvocationRecord(
                startedAt = now.toEpochMilli() + 1, path = "/chat/completions", protocol = ApiProtocol.OPENAI,
                model = "pg-gemini-4-hydrogen", status = InvocationStatus.SUCCESS, httpStatus = 200, durationMs = 1000,
            )
            store.finish(failed)
            store.finish(ok)

            val reopened = InvocationStore(dir) { config }
            reopened.prune()
            val today = QuotaDay.start(now).toEpochMilli()
            assertEquals(2, reopened.queryRange(today, Long.MAX_VALUE).size, "records must be visible in the current cycle after reopening")
            assertEquals(2, reopened.queryRange(0L, Long.MAX_VALUE).size)
            assertEquals("Region not supported.", assertNotNull(reopened.detail(failed.id)).error)
            assertEquals(2, reopened.savedCount.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun capturesSurviveReopen() = runBlocking {
        val dir = Files.createTempDirectory("hxq-capture-persist").toFile()
        try {
            val config = GatewayConfig(saveCaptures = true)
            val store = RawTrafficStore(dir) { config }
            val id = UUID.randomUUID().toString()
            val summary = CaptureSummary(id = id, createdAt = Instant.now().toString(), category = CaptureCategory.CHAT,
                method = "POST", clientPath = "/chat/completions", protocolKind = "OpenAI", model = "pg-gemini-4-hydrogen",
                accountLabel = "账号 1", httpStatus = 403, durationMs = 8050, errorMessage = "Region not supported.")
            store.stageRequest(id, "{\"model\":\"pg-gemini-4-hydrogen\"}".byteInputStream())
            assertEquals(id, store.saveStaged(CapturedTraffic(summary = summary,
                clientRequestHeaders = "Content-Type: application/json", upstreamWireBody = "[\"models/x\"]",
                upstreamRawResponse = "[]", clientRawResponse = "{}")))

            val reopened = RawTrafficStore(dir) { config }
            reopened.load()
            assertEquals(1, reopened.summaries.value.size, "captures must survive reopening")
            assertEquals("{\"model\":\"pg-gemini-4-hydrogen\"}", assertNotNull(reopened.detail(id)).clientRequestBody)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun errorClassifierCategorizesTypicalFailures() {
        fun rec(error: String, status: Int? = null) =
            InvocationRecord(status = InvocationStatus.ERROR, httpStatus = status, error = error)
        assertEquals(ErrorCategory.SIGNATURE, ErrorClassifier.classify(rec("WAA 签名超时。")))
        assertEquals(ErrorCategory.SIGNATURE, ErrorClassifier.classify(rec("网页签名超时。")))
        assertEquals(ErrorCategory.SIGNATURE, ErrorClassifier.classify(rec("签名函数已失效")))
        assertEquals(ErrorCategory.REGION, ErrorClassifier.classify(rec("Region not supported.", 403)))
        assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(rec("页面加载失败：net::ERR_NAME_NOT_RESOLVED")))
        assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(rec("页面加载失败：net::ERR_CONNECTION_RESET")))
        assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(rec("Google 上游重置了 HTTP/2 连接流（stream was reset: PROTOCOL_ERROR）")))
        assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(rec("上游或代理连接意外中断（Connection reset）")))
        assertEquals(ErrorCategory.AUTH, ErrorClassifier.classify(rec("账号登录已失效，请重新登录 Google 账号。")))
        assertEquals(ErrorCategory.QUOTA, ErrorClassifier.classify(rec("所有可用账号都在冷却中，请稍后重试", 429)))
        assertEquals(ErrorCategory.MODEL, ErrorClassifier.classify(rec("Function call is missing a thought_signature in functionCall parts.", 400)))
        assertEquals(ErrorCategory.OTHER, ErrorClassifier.classify(rec("未知异常", 500)))
    }

    @Test fun errorStorePersistsClassifiesAndExports() = runBlocking {
        val dir = Files.createTempDirectory("hxq-errors").toFile()
        try {
            val store = ErrorStore(dir)
            val signature = ErrorEntry.from(InvocationRecord(
                startedAt = 1_700_000_000_000, status = InvocationStatus.ERROR, httpStatus = 502,
                model = "pg-gemini-4-hydrogen", accountLabel = "账号 1", error = "WAA 签名超时。",
            ))
            val network = ErrorEntry.from(InvocationRecord(
                startedAt = 1_700_000_001_000, status = InvocationStatus.ERROR, httpStatus = 502,
                model = "pg-gemini-4-hydrogen", error = "页面加载失败：net::ERR_CONNECTION_RESET",
            ))
            store.record(signature)
            store.record(network)
            assertEquals(2, store.entries.value.size)

            val reopened = ErrorStore(dir)
            reopened.load()
            assertEquals(2, reopened.entries.value.size, "error entries must survive reopening")
            val byId = reopened.entries.value.associateBy { it.id }
            assertEquals(ErrorCategory.SIGNATURE, byId.getValue(signature.id).categoryValue)
            assertEquals(ErrorCategory.NETWORK, byId.getValue(network.id).categoryValue)

            val report = reopened.exportText()
            assertContains(report, "签名 / 验签")
            assertContains(report, "网络 / 代理")
            assertContains(report, "WAA 签名超时。")
            val json = reopened.exportJson()
            assertContains(json, "SIGNATURE")
            assertContains(json, "NETWORK")

            reopened.clear()
            assertEquals(0, reopened.entries.value.size)
            assertTrue(reopened.entries.value.isEmpty())
            val afterClear = ErrorStore(dir)
            afterClear.load()
            assertEquals(0, afterClear.entries.value.size, "clear must delete the local error log")
        } finally {
            dir.deleteRecursively()
        }
    }
}
