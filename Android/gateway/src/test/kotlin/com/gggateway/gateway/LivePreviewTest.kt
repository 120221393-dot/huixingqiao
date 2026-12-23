package com.gggateway.gateway

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LivePreviewTest {

    @Test fun livePreviewTracksThinkingAnswerAndClearsPhaseOnFinish() = runBlocking {
        val dir = Files.createTempDirectory("gg-live-preview").toFile()
        try {
            val store = InvocationStore(dir) { GatewayConfig(retainInvocations = true) }
            var now = 0L
            val trace = InvocationTrace(
                store,
                InvocationRecord(status = InvocationStatus.ACTIVE, livePhase = "waiting", delivery = "SSE"),
                clockMs = { now },
            )

            now += 200
            trace.observe(GenerationChunk(parts = listOf(objectOf("text" to value("先想"), "thought" to value(true)))))
            var live = store.visible.value.getValue(trace.record.id)
            assertEquals("thinking", live.livePhase)
            assertEquals("先想", live.thoughtPreview)
            assertEquals(2L, live.thoughtChars)
            assertEquals(0L, live.answerChars)

            now += 200
            trace.observe(GenerationChunk(parts = listOf(objectOf("text" to value("你好")))))
            live = store.visible.value.getValue(trace.record.id)
            assertEquals("answering", live.livePhase)
            assertEquals("先想", live.thoughtPreview)
            assertEquals("你好", live.answerPreview)
            assertEquals(2L, live.answerChars)

            now += 200
            trace.observe(GenerationChunk(parts = listOf(objectOf("functionCall" to objectOf("name" to value("search"))))))
            live = store.visible.value.getValue(trace.record.id)
            assertEquals("tool", live.livePhase)

            // A long thinking stream keeps only the newest tail, while the counter keeps growing.
            repeat(300) { index ->
                now += 200
                trace.observe(GenerationChunk(parts = listOf(objectOf("text" to value("片段%03d；".format(index)), "thought" to value(true)))))
            }
            live = store.visible.value.getValue(trace.record.id)
            assertEquals("thinking", live.livePhase)
            assertEquals(1600, live.thoughtPreview.length)
            assertTrue(live.thoughtPreview.endsWith("片段299；"))
            assertEquals(2L + 300L * 6L, live.thoughtChars)

            trace.finish(InvocationStatus.SUCCESS, 200, null, null, 0)
            val saved = assertNotNull(store.detail(trace.record.id))
            assertEquals("", saved.livePhase)
            assertEquals(1600, saved.thoughtPreview.length)
            assertEquals("你好", saved.answerPreview)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun headersReceivedMovesLivePhaseBeforeFirstContent() = runBlocking {
        val dir = Files.createTempDirectory("gg-live-headers").toFile()
        try {
            val store = InvocationStore(dir) { GatewayConfig(retainInvocations = true) }
            var now = 0L
            val trace = InvocationTrace(
                store,
                InvocationRecord(status = InvocationStatus.ACTIVE, livePhase = "waiting", delivery = "SSE"),
                clockMs = { now },
            )
            now += 150
            trace.headersReceived(200)
            var live = store.visible.value.getValue(trace.record.id)
            assertEquals("headers", live.livePhase)
            assertTrue(live.events.any { it.title == "收到响应头" && it.detail == "HTTP 200" })

            now += 150
            trace.observe(GenerationChunk(parts = listOf(objectOf("text" to value("hi")))))
            live = store.visible.value.getValue(trace.record.id)
            assertEquals("answering", live.livePhase)

            // A continuation round sends another response header; the live phase must stay on the answer.
            now += 150
            trace.headersReceived(200)
            live = store.visible.value.getValue(trace.record.id)
            assertEquals("answering", live.livePhase)
        } finally {
            dir.deleteRecursively()
        }
    }
}
