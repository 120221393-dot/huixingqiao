package com.gggateway.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A Google AI Studio free-tier Gemini API key (`AIza...` prefix). Stored inside the encrypted GatewayPreferences. */
@Serializable
data class GeminiApiKey(
    val id: String = UUID.randomUUID().toString(),
    val key: String = "",
    val label: String = "",
    val addedAt: Long = 0L,
    /** "manual" for a pasted key; empty otherwise. Reserved for future auto-provisioning. */
    val source: String = "",
) {
    val masked: String get() = maskVertexKey(key)
}

/** Next unused label for a pasted key, following the 密钥一 / 密钥二 style. */
object GeminiApiKeyLabels {
    fun next(existing: Collection<GeminiApiKey>): String {
        val used = existing.mapTo(HashSet()) { it.label }
        for (i in 1..999) {
            val label = "密钥" + VertexKeyLabels.chineseNumber(i)
            if (label !in used) return label
        }
        return "密钥${existing.size + 1}"
    }
}

/** Live runtime view of one per-model route of a Gemini API key (never persisted). */
data class GeminiApiRouteStatus(
    val model: String,
    val cooling: Boolean,
    val cooldownUntil: Long,
    val usedInWindow: Int,
    val limit: Int,
    val cap: Int,
    val dayRemaining: Int,
    val lastError: String = "",
)

/** Live runtime view of one Gemini API key (never persisted). */
data class GeminiApiKeyStatus(
    val id: String,
    val label: String,
    val masked: String,
    val cooling: Boolean,
    val cooldownUntil: Long,
    val uses: Long,
    val errors: Long,
    val lastError: String,
    val routes: List<GeminiApiRouteStatus> = emptyList(),
)

/** Free-tier rate limits for one model: requests/minute, tokens/minute and requests/day (per project). */
data class GeminiApiQuota(val rpm: Int, val tpm: Long, val rpd: Int, val source: String)

/**
 * Google AI Studio free-tier Gemini API models exposed through the gateway with the `ai-` prefix.
 * Unlike the account-pool channel (cookie-backed) and Vertex Express (billing-backed), this channel
 * calls the public `generativelanguage.googleapis.com` endpoint with a free API key. The request and
 * SSE response shapes match Vertex closely enough to reuse [RequestConversion] and [parseVertexResponse].
 */
object GeminiApiModels {
    const val PREFIX = "ai-"
    const val CHANNEL = "gemini-api"
    const val DISPLAY_CHANNEL = "Gemini API 免费 Key"

    /** Free-tier chat models (2026-12). Paid-only models (Neon/Carbon/Pro, Nano Banana, Veo, Lyria) are excluded. */
    val NAMES: List<String> = listOf(
        "gemini-4-hydrogen",
        "gemini-helium",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3-flash-preview",
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite",
    )

    private const val INPUT_LIMIT = 1_048_576L
    private const val OUTPUT_LIMIT = 65_536L

    fun isName(raw: String): Boolean =
        raw.trim().removePrefix("models/").startsWith(PREFIX)

    fun baseName(raw: String): String =
        raw.trim().removePrefix("models/").removePrefix(PREFIX)

    /**
     * Official free-tier rate limits per model (read from Google AI Studio Rate Limit page, 2026-12).
     * The two Flash-Lite models carry a much larger daily budget (500/day) than the Flash/Hydrogen
     * models (20/day); all share a 250K tokens/minute ceiling.
     */
    fun quotaFor(base: String): GeminiApiQuota {
        val name = base.trim().lowercase(Locale.ROOT).removePrefix("models/").removePrefix(PREFIX)
        return when (name) {
            "gemini-3.5-flash-lite", "gemini-3.1-flash-lite" ->
                GeminiApiQuota(15, 250_000L, 500, "官方免费层：15 次/分钟 · 25 万 token/分钟 · 500 次/天")
            else ->
                GeminiApiQuota(5, 250_000L, 20, "官方免费层：5 次/分钟 · 25 万 token/分钟 · 20 次/天")
        }
    }

    fun quotaSummary(base: String): String = quotaFor(base).source

    fun model(base: String): CatalogModel {
        val name = base.trim().lowercase(Locale.ROOT)
        return CatalogModel(
            name = name,
            displayName = name,
            description = "Gemini API 免费层 · $name",
            inputLimit = INPUT_LIMIT,
            outputLimit = OUTPUT_LIMIT,
            thinkingLevels = Catalog.fallbackThinkingLevels(name),
            prefix = PREFIX,
        )
    }

    fun list(): List<CatalogModel> = NAMES.map(::model)

    fun displayId(base: String): String = PREFIX + base

    /** Resolves an `ai-...` model id (with an optional `-low/-high/...` thinking suffix), or null when not this channel. */
    fun resolve(raw: String): ModelSpec? {
        if (!isName(raw)) return null
        val requested = raw.trim().removePrefix("models/")
        var base = requested.removePrefix(PREFIX)
        if (base.isEmpty()) return null
        val suffix = Catalog.thinkingSuffixes.firstOrNull { base.endsWith(it, ignoreCase = true) }
        if (suffix != null) {
            val stripped = base.dropLast(suffix.length)
            val level = suffix.removePrefix("-").uppercase(Locale.ROOT)
            if (stripped.isNotEmpty()) {
                val candidate = model(stripped)
                if (candidate.effectiveThinkingLevels.contains(level)) {
                    return ModelSpec(requested, candidate, level)
                }
            }
        }
        return ModelSpec(requested, model(base), null)
    }

    fun upstreamModel(model: CatalogModel): String = model.name.removePrefix(PREFIX)
}

/**
 * Gemini API free-tier channel. Rotates through configured `AIza.` keys and enforces a **three-way
 * local quota guard per (key × model) before a request is sent**, so the free-tier 429 ceiling is
 * hit as rarely as possible:
 *
 *  - RPM — requests in the last 60s (sliding window, adaptive on 429);
 *  - TPM — tokens in the last 60s (sliding window, fed by upstream usage metadata);
 *  - RPD — requests since the Pacific-midnight day boundary ([QuotaDay]).
 *
 * When a route's local budget is exhausted the next key is used; 429 / 401 / 403 / 5xx / IO errors
 * cool the route (and key) exactly like the Vertex Express channel.
 */
class GeminiApiClient(
    private val state: GatewayState,
    private val logs: RuntimeLogStore,
    private val baseUrl: String = GLOBAL_BASE,
    connectTimeoutSeconds: Long = 15L,
    /** null = 使用设置里的「等待响应头」超时；测试可显式传入覆盖值。 */
    private val headerTimeoutSeconds: Long? = null,
    /** null = 使用设置里的「流空闲」超时；测试可显式传入覆盖值。 */
    private val streamIdleTimeoutSeconds: Long? = null,
) {
    private class KeyRuntime {
        @Volatile var cooldownUntil: Long = 0L   // key-level cooldown (401/403 only)
        @Volatile var lastError: String = ""
        @Volatile var uses: Long = 0L
        @Volatile var errors: Long = 0L
    }

    private class Route(
        val key: GeminiApiKey,
        val keyRt: KeyRuntime,
        val keyIndex: Int,
        val keyLabel: String,
        val runtime: GeminiApiQuotaState,
    )

    private class RetryableFailure(val failure: GatewayFailure, val status: Int) : Exception(failure.message)

    private val keyRuntime = ConcurrentHashMap<String, KeyRuntime>()
    private val routeRuntime = ConcurrentHashMap<String, GeminiApiQuotaState>()
    private val keyCursor = AtomicInteger(0)
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // 读超时只作兜底：空闲判定由 readStream 的滑动看门狗按设置值执行（可调，最长 600s）。
        .readTimeout(STREAM_READ_BACKSTOP_SECONDS, TimeUnit.SECONDS)
        // HTTP/2 keepalive while waiting for the first chunk (see VertexChannel).
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    fun keys(): List<GeminiApiKey> = state.snapshot.geminiApiKeys.filter { it.key.isNotBlank() }

    fun hasKeys(): Boolean = state.snapshot.geminiApiKeys.any { it.key.isNotBlank() }

    fun models(): List<CatalogModel> = if (hasKeys()) GeminiApiModels.list() else emptyList()

    /** Runtime status for the settings screen: usage, per-model quota/cooldown and last error of every saved key. */
    fun keyStatuses(now: Long = System.currentTimeMillis()): List<GeminiApiKeyStatus> =
        state.snapshot.geminiApiKeys.mapIndexed { index, key ->
            val rt = keyRuntime[key.id]
            val dayKey = QuotaDay.key()
            val routes = routeRuntime.entries.mapNotNull { (id, routeRt) ->
                val parts = id.split('|')
                if (parts.size != 2 || parts[0] != key.id) return@mapNotNull null
                GeminiApiRouteStatus(
                    model = parts[1],
                    cooling = routeRt.cooldownUntil > now,
                    cooldownUntil = routeRt.cooldownUntil,
                    usedInWindow = routeRt.usedInWindow(now),
                    limit = routeRt.limit,
                    cap = routeRt.quota.rpm,
                    dayRemaining = routeRt.dayRemaining(dayKey),
                    lastError = routeRt.lastError,
                )
            }.sortedBy { it.model }
            GeminiApiKeyStatus(
                id = key.id,
                label = key.label.ifBlank { "密钥${index + 1}" },
                masked = key.masked,
                cooling = (rt?.cooldownUntil ?: 0L) > now,
                cooldownUntil = rt?.cooldownUntil ?: 0L,
                uses = rt?.uses ?: 0L,
                errors = rt?.errors ?: 0L,
                lastError = rt?.lastError.orEmpty(),
                routes = routes,
            )
        }

    private fun runtimeOf(key: GeminiApiKey): KeyRuntime = keyRuntime.getOrPut(key.id) { KeyRuntime() }

    private fun routeOf(key: GeminiApiKey, model: String): GeminiApiQuotaState {
        val id = "${key.id}|$model"
        return routeRuntime.getOrPut(id) { GeminiApiQuotaState(GeminiApiModels.quotaFor(model)) }
    }

    /**
     * Orders every key route for one request: ready → limited (budget exhausted, oldest first) → cooling.
     * Keys rotate round-robin so no single project eats the whole request budget.
     */
    private fun routes(keys: List<GeminiApiKey>, allKeys: List<GeminiApiKey>, base: String, now: Long): List<Route> {
        if (keys.isEmpty()) return emptyList()
        val model = base.lowercase(Locale.ROOT)
        val dayKey = QuotaDay.key()
        val start = Math.floorMod(keyCursor.getAndIncrement(), keys.size)
        val ready = ArrayList<Route>()
        val limited = ArrayList<Route>()
        val cooling = ArrayList<Route>()
        for (i in keys.indices) {
            val key = keys[(start + i) % keys.size]
            val keyRt = runtimeOf(key)
            val rt = routeOf(key, model)
            val keyIndex = allKeys.indexOfFirst { it.id == key.id }.let { if (it < 0) 0 else it } + 1
            val route = Route(key, keyRt, keyIndex, key.label.ifBlank { "Key$keyIndex" }, rt)
            when {
                keyRt.cooldownUntil > now || rt.cooldownUntil > now -> cooling += route
                !rt.canAccept(now, dayKey) -> limited += route
                else -> ready += route
            }
        }
        limited.sortBy { it.runtime.oldestHit(now) }
        cooling.sortBy { maxOf(it.keyRt.cooldownUntil, it.runtime.cooldownUntil) }
        return ready + limited + cooling
    }

    private fun markRouteSuccess(route: Route) {
        route.keyRt.lastError = ""
        val rt = route.runtime
        synchronized(rt) {
            rt.cooldownUntil = 0L
            rt.strikes = 0
            rt.lastError = ""
            rt.successes++
            if (rt.successes >= GEMINI_API_RECOVERY_SUCCESSES && rt.limit < rt.quota.rpm) {
                rt.limit++
                rt.successes = 0
            }
        }
    }

    private fun markRouteFailure(route: Route, status: Int, error: String, now: Long) {
        val keyRt = route.keyRt
        keyRt.errors++
        keyRt.lastError = error.takeUtf16Safe(200)
        val rt = route.runtime
        when (status) {
            429 -> synchronized(rt) {
                rt.strikes++
                val cooldown = (60_000L shl (rt.strikes - 1).coerceIn(0, 2)).coerceAtMost(300_000L)
                rt.cooldownUntil = now + cooldown
                rt.limit = ((rt.limit + 1) / 2).coerceAtLeast(1)
                rt.successes = 0
                rt.lastError = error.takeUtf16Safe(200)
            }
            401, 403 -> keyRt.cooldownUntil = now + 300_000L
            in 500..599 -> synchronized(rt) {
                rt.cooldownUntil = now + 20_000L
                rt.lastError = error.takeUtf16Safe(200)
            }
            else -> synchronized(rt) {
                rt.cooldownUntil = now + 15_000L
                rt.lastError = error.takeUtf16Safe(200)
            }
        }
    }

    private fun markRouteRetryable(route: Route, now: Long, cooldownMs: Long, error: String) {
        route.keyRt.errors++
        route.keyRt.lastError = error.takeUtf16Safe(200)
        val rt = route.runtime
        synchronized(rt) {
            rt.cooldownUntil = now + cooldownMs
            rt.limit = ((rt.limit + 1) / 2).coerceAtLeast(1)
            rt.successes = 0
            rt.lastError = error.takeUtf16Safe(200)
        }
    }

    internal suspend fun generate(
        spec: ModelSpec,
        body: JsonObject,
        trace: InvocationTrace,
        emit: suspend (GenerationChunk) -> Unit,
    ) {
        val base = GeminiApiModels.upstreamModel(spec.model)
        val allKeys = state.snapshot.geminiApiKeys
        val keys = allKeys.filter { it.key.isNotBlank() }
        if (keys.isEmpty()) {
            throw GatewayFailure(503, "尚未配置 Gemini API 免费 Key，请在「设置 → Gemini API 免费 Key」添加。")
        }
        val payload = JsonObject(body - "model").toString().toRequestBody(JSON_MEDIA)
        val config = state.snapshot.config
        val headerTimeout = headerTimeoutSeconds ?: config.headerTimeoutSeconds.toLong()
        val idleTimeout = streamIdleTimeoutSeconds ?: config.streamIdleTimeoutSeconds.toLong()
        val routes = routes(keys, allKeys, base, System.currentTimeMillis())
        val attempts = minOf(routes.size, GEMINI_API_MAX_ROUTES_PER_REQUEST)
        var lastFailure: GatewayFailure? = null
        var activeKeyId: String? = null
        var emittedAny = false
        val sink: suspend (GenerationChunk) -> Unit = { chunk ->
            emittedAny = true
            emit(chunk)
        }
        for (i in 0 until attempts) {
            currentCoroutineContext().ensureActive()
            val route = routes[i]
            val now = System.currentTimeMillis()
            if (route.keyRt.cooldownUntil > now) continue
            val switchedKey = activeKeyId != null && activeKeyId != route.key.id
            if (activeKeyId == null || switchedKey) {
                activeKeyId = route.key.id
                trace.update {
                    it.copy(accountId = route.key.id, accountLabel = "${GeminiApiModels.DISPLAY_CHANNEL} · ${route.keyLabel}",
                        channel = GeminiApiModels.CHANNEL,
                        switchCount = if (switchedKey) maxOf(it.switchCount, i) else it.switchCount,
                        tier = AccountTier.FREE, livePhase = "waiting")
                }
                trace.event(if (!switchedKey) "选中渠道" else "切换 Key",
                    "${GeminiApiModels.DISPLAY_CHANNEL} · ${route.keyLabel}（Key #${route.keyIndex}）")
            }
            logs.log("GeminiApi", "${spec.requestId} → ${route.keyLabel}（Key #${route.keyIndex}，第 ${i + 1} 条路由）", LogLevel.DEBUG)
            route.keyRt.uses++
            route.runtime.recordRequest(now, QuotaDay.key())
            val url = baseUrl.trimEnd('/') + "/models/" + base + ":streamGenerateContent?alt=sse"
            val request = Request.Builder().url(url)
                .header("x-goog-api-key", route.key.key)
                .header("Accept", "text/event-stream")
                .header("Accept-Encoding", "identity")
                .header("User-Agent", "gggateway-geminiapi/1.0")
                .post(payload)
                .build()
            val call = http.newCall(request)
            try {
                val response = withTimeoutOrNull(headerTimeout * 1_000L) { call.await() }
                    ?: throw IOException("等待上游响应头超时（${headerTimeout}s 内未收到响应头）")
                response.use {
                    trace.headersReceived(response.code)
                    if (!response.isSuccessful) {
                        val raw = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                        val message = geminiApiErrorMessage(raw, response.code)
                        val failure = GatewayFailure(response.code.takeIf { it in 400..599 } ?: 502, message)
                        if (response.code == 429 || response.code == 401 || response.code == 403 || response.code >= 500) {
                            throw RetryableFailure(failure, response.code)
                        }
                        throw failure
                    }
                    markRouteSuccess(route)
                    val totalTokens = withCallCancellation(call) { readStream(call, response, trace, sink, idleTimeout) }
                    if (totalTokens < 0L) throw IOException("上游返回空流")
                    route.runtime.recordTokens(System.currentTimeMillis(), totalTokens)
                    return
                }
            } catch (cancelled: CancellationException) {
                call.cancel()
                throw cancelled
            } catch (retry: RetryableFailure) {
                if (emittedAny) throw retry.failure
                val status = retry.status
                markRouteFailure(route, status, retry.failure.message.orEmpty(), System.currentTimeMillis())
                trace.attemptFailed(route.keyLabel, "HTTP $status · ${retry.failure.message.orEmpty().takeUtf16Safe(120)}")
                logs.log("GeminiApi", "${route.keyLabel} HTTP $status：${retry.failure.message.orEmpty().takeUtf16Safe(160)}", LogLevel.WARN)
                lastFailure = retry.failure
            } catch (failure: GatewayFailure) {
                throw failure
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (emittedAny) throw GatewayFailure(502, "Gemini API 上游连接中断：${streamInterruptedText(error, idleTimeout)}")
                markRouteRetryable(route, System.currentTimeMillis(), 15_000L, error.toString())
                trace.attemptFailed(route.keyLabel, "连接失败 · ${error.message.orEmpty().takeUtf16Safe(120)}")
                logs.log("GeminiApi", "${route.keyLabel} 连接失败：${error.message ?: error.javaClass.simpleName}", LogLevel.WARN)
                lastFailure = GatewayFailure(502, "Gemini API 上游连接失败：${error.message ?: error.javaClass.simpleName}")
            }
        }
        throw lastFailure ?: GatewayFailure(502, "Gemini API 免费层上游请求失败")
    }

    private fun streamInterruptedText(error: IOException, idleTimeoutSeconds: Long): String = when {
        error is SocketTimeoutException ->
            "生成中途超过 ${idleTimeoutSeconds}s 没有新内容（可能仍在思考或上游卡住），连接已中断"
        else -> error.message ?: error.javaClass.simpleName
    }

    /** Reads the SSE stream; returns the final cumulative token total (>= 0), or -1 when the stream was empty. */
    private suspend fun readStream(
        call: Call,
        response: Response,
        trace: InvocationTrace,
        emit: suspend (GenerationChunk) -> Unit,
        idleTimeoutSeconds: Long,
    ): Long {
        val source = response.body?.source() ?: return -1L
        var sawChunk = false
        var lastTotal = 0L
        val idleNanos = TimeUnit.SECONDS.toNanos(idleTimeoutSeconds)
        val lastContentAt = AtomicLong(System.nanoTime())
        val idleTimedOut = AtomicBoolean(false)
        return coroutineScope {
            val watchdog = launch {
                while (isActive) {
                    val remaining = idleNanos - (System.nanoTime() - lastContentAt.get())
                    if (remaining <= 0) {
                        idleTimedOut.set(true)
                        runCatching { call.cancel() }
                        break
                    }
                    delay((remaining / 1_000_000L).coerceIn(1L, 500L))
                }
            }
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.substring(5).trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    val json = runCatching { parseJson(data) as? JsonObject }.getOrNull() ?: continue
                    val chunk = parseVertexResponse(json) ?: continue
                    sawChunk = true
                    lastContentAt.set(System.nanoTime())
                    val total = chunk.usage?.total ?: 0L
                    if (total > 0L) lastTotal = total
                    trace.observe(chunk)
                    emit(chunk)
                    if (chunk.finish != null || chunk.promptBlocked) {
                        runCatching { call.cancel() }
                        break
                    }
                }
                if (idleTimedOut.get()) throw SocketTimeoutException("idle timeout")
                if (!sawChunk) -1L else lastTotal
            } catch (error: SocketTimeoutException) {
                throw error
            } catch (error: IOException) {
                if (idleTimedOut.get()) throw SocketTimeoutException("idle timeout")
                throw error
            } finally {
                watchdog.cancel()
            }
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) continuation.resume(response) { _, value, _ -> runCatching { value.close() } }
                else runCatching { response.close() }
            }
        })
    }

    private fun geminiApiErrorMessage(raw: String, status: Int): String {
        val parsed = runCatching { parseJson(raw) }.getOrNull()
        val error = parsed["error"]
        val message = error["message"].text?.trim().orEmpty()
        val kind = error["status"].text?.trim().orEmpty()
        if (message.isNotEmpty()) return (if (kind.isEmpty()) "" else "$kind: ") + message.takeUtf16Safe(600)
        val trimmed = raw.trim().takeUtf16Safe(600)
        return trimmed.ifEmpty { "HTTP $status" }
    }

    companion object {
        const val GLOBAL_BASE = "https://generativelanguage.googleapis.com/v1beta"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

/** Local sliding-window length for per-minute quota accounting (matches the official RPM/TPM unit). */
private const val GEMINI_API_WINDOW_MS = 60_000L

/** Consecutive successes needed before a throttled route raises its local limit by one. */
private const val GEMINI_API_RECOVERY_SUCCESSES = 8

/** Upper bound of key routes tried inside one request. */
private const val GEMINI_API_MAX_ROUTES_PER_REQUEST = 8

/** OkHttp 读超时兜底（秒）；真正的流空闲超时由看门狗按设置值执行。 */
private const val STREAM_READ_BACKSTOP_SECONDS = 600L

/**
 * Per-(key × model) local quota state for the Gemini API free-tier channel. Enforces the three
 * official free-tier dimensions before a request is sent, so the upstream 429 ceiling is avoided:
 *
 *  - RPM: requests in the last 60s (adaptive [limit] lowered on 429, recovered on successes);
 *  - TPM: tokens in the last 60s (fed by upstream usage metadata);
 *  - RPD: requests since the Pacific-midnight day boundary ([QuotaDay]).
 *
 * Exposed as an internal class so the guard logic is directly unit-testable.
 */
internal class GeminiApiQuotaState(val quota: GeminiApiQuota) {
    private val rpmHits = ArrayDeque<Long>()
    private val tpmEvents = ArrayDeque<Pair<Long, Long>>()
    private var rpdDay = ""
    private var rpdCount = 0
    @Volatile var limit: Int = quota.rpm
    @Volatile var cooldownUntil: Long = 0L
    @Volatile var strikes: Int = 0
    @Volatile var successes: Int = 0
    @Volatile var lastError: String = ""

    /** Pre-flight guard: rejects when the route is cooling or any of RPM / RPD / TPM is exhausted. */
    fun canAccept(now: Long, dayKey: String): Boolean = synchronized(this) {
        if (cooldownUntil > now) return false
        prune(now)
        rollDay(dayKey)
        rpmHits.size < limit && rpdCount < quota.rpd && tpmEvents.sumOf { it.second } < quota.tpm
    }

    fun recordRequest(now: Long, dayKey: String) = synchronized(this) {
        rollDay(dayKey)
        rpmHits.addLast(now)
        rpdCount++
    }

    fun recordTokens(now: Long, tokens: Long) = synchronized(this) {
        if (tokens <= 0L) return
        tpmEvents.addLast(now to tokens)
        pruneTokens(now)
    }

    fun usedInWindow(now: Long): Int = synchronized(this) { prune(now); rpmHits.size }

    fun oldestHit(now: Long): Long = synchronized(this) { prune(now); rpmHits.firstOrNull() ?: Long.MAX_VALUE }

    fun dayRemaining(dayKey: String): Int = synchronized(this) { rollDay(dayKey); maxOf(0, quota.rpd - rpdCount) }

    private fun rollDay(dayKey: String) {
        if (rpdDay != dayKey) {
            rpdDay = dayKey
            rpdCount = 0
        }
    }

    private fun prune(now: Long) {
        while (rpmHits.isNotEmpty() && now - rpmHits.first() >= GEMINI_API_WINDOW_MS) rpmHits.removeFirst()
    }

    private fun pruneTokens(now: Long) {
        while (tpmEvents.isNotEmpty() && now - tpmEvents.first().first >= GEMINI_API_WINDOW_MS) tpmEvents.removeFirst()
    }
}
