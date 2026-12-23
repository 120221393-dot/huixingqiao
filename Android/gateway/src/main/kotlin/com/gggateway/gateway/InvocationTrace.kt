package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.Reader
import java.util.Locale

private const val THOUGHT_PREVIEW_CHARS = 1600
private const val ANSWER_PREVIEW_CHARS = 800
private const val LIVE_PUBLISH_INTERVAL_MS = 150L

/** Keeps only the newest [limit] characters (plus a bounded overrun) while counting every received character. */
private class RollingText(private val limit: Int) {
    private val builder = StringBuilder()
    var total: Long = 0L
        private set

    fun append(text: String) {
        if (text.isEmpty()) return
        total += text.length
        builder.append(text)
        if (builder.length > limit * 2) builder.delete(0, builder.length - limit)
    }

    fun tail(): String =
        if (builder.length <= limit) builder.toString() else builder.substring(builder.length - limit)
}

internal class InvocationTrace(
    private val store: InvocationStore,
    initial: InvocationRecord,
    private val clockMs: () -> Long = defaultClock(),
) {
    internal var wallClockMs: () -> Long = System::currentTimeMillis
    private var lastPublished = 0L
    private val protocol = initial.protocol
    private var clientFinishReason: String? = null
    private var errorStatus: String? = null
    private val seenToolCallIds = HashSet<String>()
    private val seenGroundingUrls = HashSet<String>()
    private val thoughtText = RollingText(THOUGHT_PREVIEW_CHARS)
    private val answerText = RollingText(ANSWER_PREVIEW_CHARS)
    var record = initial
        private set
    val durationMs: Long get() = clockMs()

    init { event("收到请求", if (initial.path.isNotBlank()) "POST ${initial.path}" else "") }

    companion object {
        private fun defaultClock(): () -> Long {
            val started = System.nanoTime()
            return { (System.nanoTime() - started) / 1_000_000L }
        }
    }

    fun update(change: (InvocationRecord) -> InvocationRecord) {
        record = change(record)
        lastPublished = durationMs
        store.publish(record)
    }

    fun event(title: String, detail: String = "") = update { current ->
        val next = InvocationEvent(durationMs, title, DiagnosticRedaction.sanitize(detail).takeUtf16Safe(512))
        current.copy(events = appendEvent(current.events, next))
    }

    private fun appendEvent(existing: List<InvocationEvent>, next: InvocationEvent): List<InvocationEvent> {
        if (existing.size < 128) return existing + next
        // Retain the beginning ("收到请求", "解析模型", initial scheduling) and latest events.
        return buildList(128) {
            addAll(existing.subList(0, 96))
            addAll(existing.subList(97, existing.size))
            add(next)
        }
    }

    fun enableQuotaTracking() {
        if (record.quotaAttempts == null) {
            update { it.copy(quotaAttempts = emptyList()) }
        }
    }

    fun recordUpstreamCallAccepted(
        accountId: String,
        upstreamModel: String,
        accountLabel: String = "",
        tier: AccountTier = AccountTier.UNKNOWN,
    ) {
        val now = wallClockMs()
        update { current ->
            val list = current.quotaAttempts.orEmpty().toMutableList()
            val resolvedLabel = accountLabel.ifEmpty { if (current.accountId == accountId) current.accountLabel else "" }
            val resolvedTier = if (tier != AccountTier.UNKNOWN) tier else if (current.accountId == accountId) current.tier else AccountTier.UNKNOWN
            val idx = list.indexOfLast { it.accountId == accountId && it.upstreamModel == upstreamModel && it.countedCall }
            val stubIdx = list.indexOfLast {
                it.accountId == accountId && (it.upstreamModel == upstreamModel || it.upstreamModel.isEmpty()) &&
                    !it.countedCall && !it.hitRequestLimit && !it.hitTokenLimit
            }
            when {
                idx >= 0 -> {
                    val prev = list[idx]
                    list[idx] = prev.copy(
                        startedAt = prev.startedAt ?: now,
                        accountLabel = prev.accountLabel.ifEmpty { resolvedLabel },
                        tier = if (prev.tier != AccountTier.UNKNOWN) prev.tier else resolvedTier,
                    )
                }
                stubIdx >= 0 -> {
                    val prev = list[stubIdx]
                    list[stubIdx] = prev.copy(
                        upstreamModel = upstreamModel,
                        startedAt = now,
                        countedCall = true,
                        accountLabel = resolvedLabel.ifEmpty { prev.accountLabel },
                        tier = if (resolvedTier != AccountTier.UNKNOWN) resolvedTier else prev.tier,
                    )
                }
                else -> {
                    list += QuotaAttempt(
                        accountId = accountId,
                        upstreamModel = upstreamModel,
                        accountLabel = resolvedLabel,
                        tier = resolvedTier,
                        startedAt = now,
                        countedCall = true,
                    )
                }
            }
            current.copy(quotaAttempts = list)
        }
    }

    fun recordDailyQuotaHit(
        accountId: String,
        upstreamModel: String,
        hitRequests: Boolean,
        hitTokens: Boolean,
        accountLabel: String = "",
        tier: AccountTier = AccountTier.UNKNOWN,
    ) {
        if (!hitRequests && !hitTokens) return
        val now = wallClockMs()
        update { current ->
            val list = current.quotaAttempts.orEmpty().toMutableList()
            val resolvedLabel = accountLabel.ifEmpty { if (current.accountId == accountId) current.accountLabel else "" }
            val resolvedTier = if (tier != AccountTier.UNKNOWN) tier else if (current.accountId == accountId) current.tier else AccountTier.UNKNOWN
            val idx = list.indexOfLast {
                it.accountId == accountId && (it.upstreamModel == upstreamModel || it.upstreamModel.isEmpty()) && !it.countedCall
            }
            if (idx >= 0) {
                val prev = list[idx]
                list[idx] = prev.copy(
                    upstreamModel = upstreamModel,
                    startedAt = now,
                    accountLabel = resolvedLabel.ifEmpty { prev.accountLabel },
                    tier = if (resolvedTier != AccountTier.UNKNOWN) resolvedTier else prev.tier,
                    hitRequestLimit = prev.hitRequestLimit || hitRequests,
                    hitTokenLimit = prev.hitTokenLimit || hitTokens,
                )
            } else {
                list += QuotaAttempt(
                    accountId = accountId,
                    upstreamModel = upstreamModel,
                    accountLabel = resolvedLabel,
                    tier = resolvedTier,
                    startedAt = now,
                    countedCall = false,
                    tokens = 0L,
                    hitRequestLimit = hitRequests,
                    hitTokenLimit = hitTokens,
                )
            }
            current.copy(quotaAttempts = list)
        }
    }

    fun select(account: Account, strategy: RoutingStrategy) {
        val now = wallClockMs()
        val switched = record.accountId != null && record.accountId != account.id
        update { current ->
            val attempts = current.quotaAttempts
            val nextAttempts = if (attempts != null) {
                val modelName = current.upstreamModel.ifBlank { current.model }
                val hasPendingStub = attempts.lastOrNull()?.let {
                    it.accountId == account.id && !it.countedCall && !it.hitRequestLimit && !it.hitTokenLimit
                } == true
                if (hasPendingStub) attempts else attempts + QuotaAttempt(
                    accountId = account.id,
                    upstreamModel = modelName,
                    accountLabel = account.label,
                    tier = account.tier,
                    startedAt = now,
                    countedCall = false,
                )
            } else null
            current.copy(
                accountId = account.id,
                accountLabel = account.label,
                tier = account.tier,
                switchCount = current.switchCount + if (switched) 1 else 0,
                quotaAttempts = nextAttempts,
            )
        }
        event(if (switched) "切换账号" else "选中账号", "${strategy.label} · ${account.label}")
    }

    fun resolved(
        requestedModel: String,
        upstreamModel: String,
        thinkingLevel: String? = null,
        thinkingDisabled: Boolean = false,
    ) {
        val thought = when {
            !thinkingLevel.isNullOrBlank() -> " · 思考 $thinkingLevel"
            thinkingDisabled -> " · 关闭思考"
            else -> ""
        }
        event("解析模型", "$requestedModel → $upstreamModel$thought")
    }

    fun skipped(accountLabel: String, reason: String) = event("跳过账号", "$accountLabel · $reason")

    /**
     * The upstream actually replied with HTTP response headers. Until this fires the live card must not
     * claim the upstream is connected — the request may still be in DNS / TCP / TLS / waiting for headers.
     */
    fun headersReceived(status: Int) {
        if (record.ttftMs != null) return
        update { current ->
            if (current.livePhase == "waiting" || current.livePhase == "headers") current.copy(livePhase = "headers")
            else current
        }
        event("收到响应头", "HTTP $status")
    }

    fun attemptFailed(accountLabel: String, message: String) = event("上游尝试失败", "$accountLabel · $message")

    fun cooledDown(accountLabel: String, model: String, recoveryTime: String) =
        event("模型冷却", "$accountLabel · $model · $recoveryTime 恢复")

    fun retry(reason: String) {
        update { it.copy(retryCount = it.retryCount + 1) }
        event("重试", reason)
    }

    fun continued(number: Int, ceiling: Long) {
        if (record.continued >= number - 1) return
        update { it.copy(continued = number - 1) }
        event("长输出续写", "第 $number 轮 · 输出上限 $ceiling tokens")
    }

    fun signed(duration: Long) {
        update { it.copy(signingMs = (it.signingMs ?: 0) + duration) }
        val formatted = if (duration < 1_000L) "$duration ms" else String.format(Locale.ROOT, "%.2f s", duration / 1000.0)
        event("签名完成", formatted)
    }

    fun observe(chunk: GenerationChunk) {
        val publishedBefore = lastPublished
        val hasRenderablePart = chunk.parts.any { part ->
            !part["text"].text.isNullOrEmpty() ||
                part["inlineData"].present != null ||
                part["fileData"].present != null ||
                part["executableCode"].present != null ||
                part["codeExecutionResult"].present != null ||
                !part["functionCall"]["name"].text?.trim().isNullOrEmpty()
        }
        if (record.ttftMs == null && (!record.stream || hasRenderablePart)) {
            firstContent(if (record.stream) "收到首包" else "收到上游首段响应")
        }
        var addedTools = 0
        val newToolNames = mutableListOf<String>()
        for (part in chunk.parts) {
            val fn = part["functionCall"]
            val rawName = fn["name"].text?.trim()?.takeIf(String::isNotEmpty) ?: continue
            val callId = fn["id"].text?.trim().orEmpty()
            if (callId.isNotEmpty()) {
                if (seenToolCallIds.size >= 256 || !seenToolCallIds.add(callId.takeUtf16Safe(256))) continue
            }
            addedTools++
            val safeName = DiagnosticRedaction.sanitize(rawName).takeUtf16Safe(128)
            newToolNames += safeName
        }
        val previousGroundingCount = seenGroundingUrls.size
        if (chunk.grounding != null && seenGroundingUrls.size < 256) {
            for (raw in chunk.grounding.at(1).items) {
                val uri = raw[0][0].text?.trim()?.takeIf(String::isNotEmpty) ?: continue
                seenGroundingUrls.add(uri.takeUtf16Safe(2_048))
                if (seenGroundingUrls.size >= 256) break
            }
        }
        // Live preview: keep the newest thought / answer text so the app can show what the model is doing
        // while the client (e.g. SillyTavern) is still waiting for visible content.
        var livePhase = record.livePhase
        for (part in chunk.parts) {
            val text = part["text"].text
            if (!text.isNullOrEmpty()) {
                if (part["thought"].boolean == true) {
                    thoughtText.append(text)
                    livePhase = "thinking"
                } else {
                    answerText.append(text)
                    livePhase = "answering"
                }
            } else if (!part["functionCall"]["name"].text.isNullOrBlank()) {
                livePhase = "tool"
            }
        }
        val usage = chunk.usage
        val previousGenerated = record.outputTotal ?: 0L
        val nextOutput = usage?.let { maxOf(record.outputTokens ?: 0L, it.output) } ?: record.outputTokens
        val nextThinking = usage?.let { maxOf(record.thinkingTokens, it.thoughts) } ?: record.thinkingTokens
        val nextGenerated = nextOutput?.let { Usage.count(it, nextThinking) } ?: 0L
        var startMs = record.generationStartMs
        var startTokens = record.generationStartTokens
        var endMs = record.generationEndMs
        if (usage != null && nextGenerated > 0L) {
            val nowMs = durationMs
            if (startMs == null) {
                startMs = nowMs
                startTokens = nextGenerated
                endMs = nowMs
            } else if (nextGenerated > previousGenerated) {
                endMs = nowMs
            }
        }
        val nextToolCount = if (addedTools > 0) (record.toolCallCount ?: 0) + addedTools else record.toolCallCount
        record = record.copy(finishReason = chunk.finish ?: record.finishReason,
            blocked = record.blocked || chunk.promptBlocked || isSafetyFinish(chunk.finish),
            tools = (record.tools + newToolNames).distinct().take(32),
            toolCallCount = nextToolCount,
            groundingSources = maxOf(record.groundingSources, seenGroundingUrls.size),
            inputTokens = usage?.let { maxOf(record.inputTokens ?: 0L, it.input) } ?: record.inputTokens,
            toolInputTokens = usage?.let { maxOf(record.toolInputTokens, it.tools) } ?: record.toolInputTokens,
            cacheTokens = usage?.let { maxOf(record.cacheTokens, it.cached) } ?: record.cacheTokens,
            outputTokens = nextOutput,
            thinkingTokens = nextThinking,
            totalTokens = usage?.let { maxOf(record.totalTokens ?: 0L, it.total) } ?: record.totalTokens,
            generationStartMs = startMs,
            generationStartTokens = startTokens,
            generationEndMs = endMs,
            livePhase = livePhase,
            thoughtPreview = thoughtText.tail(),
            answerPreview = answerText.tail(),
            thoughtChars = thoughtText.total,
            answerChars = answerText.total).let { updated ->
            val attempts = updated.quotaAttempts
            val accId = updated.accountId
            if (attempts != null && accId != null) {
                val idx = attempts.indexOfLast { it.countedCall && it.accountId == accId }
                if (idx >= 0) {
                    val copyList = attempts.toMutableList()
                    copyList[idx] = copyList[idx].copy(tokens = updated.effectiveQuotaTokens)
                    updated.copy(quotaAttempts = copyList)
                } else updated
            } else updated
        }
        for (name in newToolNames) {
            event("工具调用", name)
        }
        if (previousGroundingCount == 0 && seenGroundingUrls.isNotEmpty()) {
            event("搜索来源", "收到搜索来源")
        }
        // Publish at most every 150 ms, but always flush when something was already published during this
        // chunk (first-content / tool events), otherwise the fresh live text would wait for the next chunk.
        if (durationMs - publishedBefore > LIVE_PUBLISH_INTERVAL_MS || lastPublished != publishedBefore) update { it }
    }

    fun returningBufferedResponse() {
        if (!record.stream) firstContent("收到上游首段响应")
    }

    fun observeClientResponse(body: JsonElement) {
        val finish = when (protocol) {
            ApiProtocol.GEMINI -> body["candidates"][0]["finishReason"].text ?: body["promptFeedback"]["blockReason"].text
            else -> body["choices"][0]["finish_reason"].text
        }
        val error = body["error"]
        val kind = error["status"].text ?: error["type"].text
        finish?.takeIf(String::isNotBlank)?.let { clientFinishReason = DiagnosticRedaction.sanitize(it).takeUtf16Safe(128) }
        kind?.takeIf(String::isNotBlank)?.let { errorStatus = DiagnosticRedaction.sanitize(it).takeUtf16Safe(128) }
    }

    private fun firstContent(title: String = "收到首包") {
        if (record.ttftMs != null) return
        update { it.copy(ttftMs = durationMs) }
        event(title)
    }

    suspend fun finish(status: InvocationStatus, httpStatus: Int, error: String?, captureId: String?, grounding: Int) {
        val label = when (status) {
            InvocationStatus.SUCCESS -> "请求完成"
            InvocationStatus.CANCELLED -> "请求取消"
            else -> "请求失败"
        }
        val sanitized = error?.let(DiagnosticRedaction::sanitize)?.takeUtf16Safe(4096)
        val completed = record.copy(status = status, httpStatus = httpStatus, error = sanitized, durationMs = durationMs,
            clientFinishReason = clientFinishReason, errorStatus = errorStatus,
            captureId = captureId, groundingSources = grounding, livePhase = "",
            thoughtPreview = thoughtText.tail(), answerPreview = answerText.tail(),
            thoughtChars = thoughtText.total, answerChars = answerText.total,
            events = appendEvent(record.events, InvocationEvent(durationMs, label, sanitized?.takeUtf16Safe(512) ?: "HTTP $httpStatus")))
        store.finish(completed)
    }
}

internal const val TRUNCATION = "\n\n[内容过长，已截断]"
internal const val CAPTURE_FIELD_LIMIT = 512 * 1024
internal const val CAPTURE_CHUNK_LIMIT = 64 * 1024
internal const val CAPTURE_CHUNK_COUNT = 500
private val truncationBytes = TRUNCATION.toByteArray().size
private val fragmentLimitNotice = TRUNCATION.trim()
private val fragmentLimitNoticeBytes = fragmentLimitNotice.toByteArray().size

internal fun writeCaptureJson(
    json: JsonElement, write: (String) -> Unit, requestBody: Reader? = null,
    wireBodies: List<JsonArray> = emptyList(), canWrite: () -> Boolean = { true },
) {
    fun escapedSlice(text: String) {
        val escaped = JsonPrimitive(text).toString()
        write(escaped.substring(1, escaped.length - 1))
    }

    fun quoted(text: String) {
        write("\"")
        var offset = 0
        // Escape a small slice at a time. A single JSON string can contain a full image.
        while (offset < text.length && canWrite()) {
            var end = minOf(offset + 2048, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
            escapedSlice(text.substring(offset, end))
            offset = end
        }
        if (canWrite()) write("\"")
    }

    fun quoted(source: Reader) {
        write("\"")
        val buffer = CharArray(8192)
        var carry = 0
        while (canWrite()) {
            val count = source.read(buffer, carry, buffer.size - carry)
            if (count < 0) {
                if (carry > 0) escapedSlice(String(buffer, 0, carry))
                break
            }
            val length = carry + count
            carry = if (length > 0 && buffer[length - 1].isHighSurrogate()) 1 else 0
            escapedSlice(String(buffer, 0, length - carry))
            if (carry > 0) buffer[0] = buffer[length - 1]
        }
        if (canWrite()) write("\"")
    }

    var roundIndex = 0

    // Encode the already redacted immutable wire directly into the outer JSON
    // string. Large inline images stay shared with the request until this write.
    fun quotedWire(wire: JsonArray) {
        write("\"")
        writeCaptureJson(wire, ::escapedSlice, canWrite = canWrite)
        write("\"")
    }

    fun emit(node: JsonElement, depth: Int) {
        if (!canWrite()) return
        if (depth >= 128) throw CaptureDepthExceeded()
        when (node) {
            is JsonObject -> {
                write("{")
                for ((index, entry) in node.entries.withIndex()) {
                    if (!canWrite()) return
                    if (index > 0) write(",")
                    quoted(entry.key)
                    write(":")
                    when {
                        depth == 0 && entry.key == "clientRequestBody" && requestBody != null -> quoted(requestBody)
                        depth == 0 && entry.key == "upstreamWireBody" && wireBodies.size == 1 -> quotedWire(wireBodies.single())
                        depth == 2 && entry.key == "wireBody" && wireBodies.size > 1 -> quotedWire(wireBodies[roundIndex++])
                        else -> emit(entry.value, depth + 1)
                    }
                }
                write("}")
            }
            is JsonArray -> {
                write("[")
                for ((index, item) in node.withIndex()) {
                    if (!canWrite()) return
                    if (index > 0) write(",")
                    emit(item, depth + 1)
                }
                write("]")
            }
            is JsonPrimitive -> if (node.isString) quoted(node.content) else write(node.content)
        }
    }
    emit(json, 0)
}

private class CaptureDepthExceeded : IllegalArgumentException()

internal class CaptureBuffer(private val limit: Int = CAPTURE_FIELD_LIMIT) {
    private val out = ByteArrayOutputStream()
    private var truncated = false
    val size: Int get() = out.size()

    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        val keep = minOf(length, limit - size)
        if (keep > 0) out.write(bytes, offset, keep)
        if (keep < length) truncated = true
    }

    fun append(text: String) {
        if (text.isEmpty()) return
        var end = minOf(text.length, limit - size)
        if (end < text.length && end > 0 && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        if (end > 0) append(text.substring(0, end).toByteArray())
        if (end != text.length) truncated = true
    }

    fun appendJson(json: JsonElement) {
        try {
            writeCaptureJson(json, ::append) { !truncated }
        } catch (_: CaptureDepthExceeded) {
            truncated = true
        }
    }

    fun text(): String {
        val bytes = out.toByteArray()
        val suffix = if (truncated && limit >= truncationBytes) TRUNCATION else ""
        var end = minOf(bytes.size, limit - if (suffix.isEmpty()) 0 else truncationBytes)
        if (truncated && end > 0) {
            var start = end - 1
            while (start >= 0 && bytes[start].toInt() and 0xc0 == 0x80) start--
            if (start >= 0) {
                val count = when (bytes[start].toInt() and 0xff) {
                    in 0x00..0x7f -> 1
                    in 0xc2..0xdf -> 2
                    in 0xe0..0xef -> 3
                    in 0xf0..0xf4 -> 4
                    else -> 1
                }
                if (start + count > end) end = start
            } else end = 0
        }
        return bytes.decodeToString(0, end) + suffix
    }

    fun wrap(source: InputStream): InputStream = object : FilterInputStream(source) {
        override fun read(bytes: ByteArray, off: Int, len: Int): Int = super.read(bytes, off, len).also {
            if (it > 0) append(bytes, off, it)
        }

        override fun read(): Int = super.read().also { if (it >= 0) append(byteArrayOf(it.toByte())) }
    }
}

internal fun capturedJson(json: JsonElement?): String =
    if (json == null) "" else CaptureBuffer().apply { appendJson(json) }.text()

internal class RequestCapture(val headers: String) {
    private data class SavedRound(val value: CaptureRound, val wire: JsonArray, val bytes: Int)
    private val rounds = ArrayDeque<SavedRound>()
    private var retainedResponseBytes = 0
    val clientRaw = CaptureBuffer()
    private val clientFragments = Fragments()
    private val upstreamFragments = Fragments()
    val clientChunks: List<String> get() = clientFragments.items
    val upstreamChunks: List<String> get() = upstreamFragments.items
    val lastRound: CaptureRound? get() = rounds.lastOrNull()?.value
    val wireBodies: List<JsonArray> get() = rounds.map { it.wire }
    val allRounds: List<CaptureRound> get() = if (rounds.size > 1) rounds.map { it.value } else emptyList()

    fun round(number: Int, wire: JsonArray, raw: CaptureBuffer) {
        val redacted = wire.toMutableList()
        if (redacted.size > WireEncoder.PROOF) redacted[WireEncoder.PROOF] = requireNotNull(value("<redacted_signature>"))
        if (redacted.size > WireEncoder.CHECKPOINT) redacted[WireEncoder.CHECKPOINT] = requireNotNull(value("<redacted_continuation_token>"))
        if (number == 1) {
            rounds.clear()
            retainedResponseBytes = 0
        } else if (rounds.lastOrNull()?.value?.number == number) {
            retainedResponseBytes -= rounds.removeLast().bytes
        }
        // Preserve the original request and the first continuations, plus the latest round.
        if (rounds.size == 16) retainedResponseBytes -= rounds.removeLast().bytes
        // Discard older response previews before dropping a request. Each wire
        // reuses the same immutable parts, so a large image cannot evict other rounds.
        for (i in rounds.indices) {
            if (retainedResponseBytes + raw.size <= 4 * 1024 * 1024) break
            val old = rounds[i]
            if (old.bytes > 0) {
                retainedResponseBytes -= old.bytes
                rounds[i] = old.copy(value = old.value.copy(rawResponse = TRUNCATION), bytes = 0)
            }
        }
        rounds.addLast(SavedRound(CaptureRound(number, rawResponse = raw.text()), JsonArray(redacted), raw.size))
        retainedResponseBytes += raw.size
    }

    fun clientChunk(payload: String, json: String) {
        clientRaw.append(payload)
        clientFragments.append { append(json) }
    }

    fun upstreamChunk(decoded: JsonElement) { upstreamFragments.append { appendJson(decoded) } }

    private class Fragments {
        private var bytes = 0
        private var limitReached = false
        val items = mutableListOf<String>()

        fun append(write: CaptureBuffer.() -> Unit) {
            if (limitReached) return
            val remaining = CAPTURE_FIELD_LIMIT - bytes - fragmentLimitNoticeBytes
            if (items.size == CAPTURE_CHUNK_COUNT - 1 || remaining < truncationBytes) {
                items.add(fragmentLimitNotice)
                limitReached = true
                return
            }
            val fragment = CaptureBuffer(minOf(CAPTURE_CHUNK_LIMIT, remaining))
            fragment.write()
            items.add(fragment.text())
            bytes += fragment.size
        }
    }
}
