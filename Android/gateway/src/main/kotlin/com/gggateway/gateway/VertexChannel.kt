package com.gggateway.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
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
import kotlin.coroutines.resumeWithException

/** A Vertex Express API key (`AQ.` prefix). Stored inside the encrypted GatewayPreferences. */
@Serializable
data class VertexKey(
    val id: String = UUID.randomUUID().toString(),
    val key: String = "",
    val label: String = "",
    val addedAt: Long = 0L,
    /** Project metadata filled by the in-app OAuth auto-key flow; empty for manually pasted keys. */
    val projectId: String = "",
    val projectNumber: String = "",
    val region: String = "",
    val tier: String = "",
    /** "auto" when the key was extracted automatically via Google OAuth. */
    val source: String = "",
    /** Google account email read via the optional email scope; empty when unavailable. */
    val accountEmail: String = "",
) {
    val masked: String get() = maskVertexKey(key)
}

/**
 * Live per-model/region state of one key: local per-minute window usage and 429 cooling.
 * [limit] can be lower than [cap] after upstream 429s (adaptive slow-down).
 */
data class VertexRouteStatus(
    val model: String,
    val region: String,
    val cooling: Boolean,
    val cooldownUntil: Long,
    val usedInWindow: Int,
    val limit: Int,
    val cap: Int,
    val lastError: String = "",
)

/** Live runtime view of one Vertex key (never persisted). */
data class VertexKeyStatus(
    val id: String,
    val label: String,
    val masked: String,
    val cooling: Boolean,
    val cooldownUntil: Long,
    val uses: Long,
    val errors: Long,
    val lastError: String,
    val routes: List<VertexRouteStatus> = emptyList(),
)

fun maskVertexKey(raw: String): String {
    val key = raw.trim()
    if (key.isEmpty()) return ""
    if (key.length <= 10) return "•".repeat(key.length)
    return key.take(5) + "…" + key.takeLast(4)
}

object VertexKeyLabels {
    private val digits = listOf("一", "二", "三", "四", "五", "六", "七", "八", "九")

    fun chineseNumber(n: Int): String = when {
        n <= 0 -> n.toString()
        n < 10 -> digits[n - 1]
        n == 10 -> "十"
        n < 20 -> "十" + digits[n - 11]
        n < 100 -> {
            val tens = n / 10
            val ones = n % 10
            digits[tens - 1] + "十" + if (ones == 0) "" else digits[ones - 1]
        }
        else -> n.toString()
    }

    /** Next unused label following the 密钥一 / 密钥二 / 密钥三 style. */
    fun next(existing: Collection<VertexKey>): String {
        val used = existing.mapTo(HashSet()) { it.label }
        for (i in 1..999) {
            val label = "密钥" + chineseNumber(i)
            if (label !in used) return label
        }
        return "密钥${existing.size + 1}"
    }
}

/**
 * Vertex AI Express Mode models exposed through the same gateway with the `ver-` prefix.
 * The account-pool channel keeps the `pg-` prefix; clients pick a channel purely by model id.
 */
object VertexModels {
    const val PREFIX = "ver-"
    const val CHANNEL = "vertex"
    const val DISPLAY_CHANNEL = "Vertex Express"

    /** Verified Express Mode text chat models; any other `ver-<name>` is also passed through to the upstream as-is. */
    val NAMES: List<String> = listOf(
        "gemini-helium",
        "gemini-4-neon",
        "gemini-4-hydrogen",
        "gemini-4-carbon",
        "gemini-3.8-flash",
        "gemini-3.5-flash-lite",
        "gemini-3.1-pro-preview",
        "gemini-3.1-flash-lite",
        "gemini-3-flash-preview",
    )

    private const val INPUT_LIMIT = 1_048_576L
    private const val OUTPUT_LIMIT = 65_536L

    fun isVertexName(raw: String): Boolean =
        raw.trim().removePrefix("models/").startsWith(PREFIX)

    fun baseName(raw: String): String =
        raw.trim().removePrefix("models/").removePrefix(PREFIX)

    fun isFourSeries(base: String): Boolean {
        val m = base.trim().lowercase(Locale.ROOT).removePrefix("models/")
        return m == "gemini-4" || m.startsWith("gemini-4-")
    }

    fun model(base: String): CatalogModel {
        val name = base.trim().lowercase(Locale.ROOT)
        return CatalogModel(
            name = name,
            displayName = name,
            description = "Vertex Express · $name",
            inputLimit = INPUT_LIMIT,
            outputLimit = OUTPUT_LIMIT,
            minimumTier = when (name) {
                "gemini-4-neon", "gemini-3.1-pro-preview" -> AccountTier.PRO
                "gemini-4-carbon" -> AccountTier.ULTRA
                else -> null
            },
            thinkingLevels = Catalog.fallbackThinkingLevels(name),
            requiresPaidPlan = Catalog.builtInRequiresPaidPlan(name),
            prefix = PREFIX,
        )
    }

    fun list(): List<CatalogModel> = NAMES.map(::model)

    fun displayId(base: String): String = PREFIX + base

    /**
     * Per-minute request budget used by the gateway's local sliding-window router.
     *
     * [officialRpm] is only set when Google's Express mode rate-limit table publishes a fixed
     * number (the Gemini 2.5 models: 10 requests/minute; source fetched 2026-12-20 from
     * docs.cloud.google.com/gemini-enterprise-agent-platform/models/start/express-mode/overview).
     * The preview models are listed as "Dynamic" without a number, and the Gemini 3.1 Flash-Lite /
     * Gemini 4 models are not in that table at all; for those [officialRpm] is null and [rpm] is a
     * conservative local pacing value that the client lowers automatically after a 429.
     */
    data class VertexQuota(val rpm: Int, val officialRpm: Int?, val source: String)

    fun quotaFor(base: String): VertexQuota {
        val name = base.trim().lowercase(Locale.ROOT).removePrefix("models/").removePrefix(PREFIX)
        return when (name) {
            "gemini-2.5-pro", "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.5-flash-image" ->
                VertexQuota(10, 10, "官方 Express 速率表：10 次/分钟")
            "gemini-3-flash-preview", "gemini-3.8-flash", "gemini-3.7-flash", "gemini-3.5-flash-lite" ->
                VertexQuota(10, null, "官方标注 Dynamic（未给数字）；本地按 10 次/分钟轮询")
            "gemini-3.1-pro-preview" ->
                VertexQuota(2, null, "官方标注 Dynamic（未给数字）；本地按 2 次/分钟轮询")
            "gemini-3.1-flash-lite" ->
                VertexQuota(10, null, "官方 Express 速率表未列出；本地按 10 次/分钟轮询")
            "gemini-4-argon", "gemini-4-carbon", "gemini-4-neon", "gemini-4-hydrogen", "gemini-helium" ->
                VertexQuota(3, null, "官方 Express 速率表未列出；本地按 3 次/分钟轮询")
            else ->
                VertexQuota(5, null, "未收录模型；本地按 5 次/分钟轮询")
        }
    }

    /** Short human-readable quota line shown in the app (always states whether it is official). */
    fun quotaSummary(base: String): String {
        val quota = quotaFor(base)
        return if (quota.officialRpm != null) "官方 ${quota.officialRpm} 次/分钟"
        else "Dynamic（官方未公布数字）· 本地 ${quota.rpm} 次/分钟"
    }

    /** Google marks gemini-4-argon as deprecated; requests are served by gemini-4-carbon. */
    const val ARGON_DEPRECATION_NOTE = "官方标注 2026-12-15 起弃用，请求自动路由到 gemini-4-carbon（共享速率限制）"

    /**
     * Resolves a client-supplied `ver-...` model id (with an optional `-low/-high/...` thinking suffix).
     * Returns null when [raw] is not a Vertex channel model. Unknown `ver-` names are still accepted and
     * forwarded verbatim so a newly released Express model works without an app update.
     */
    fun resolve(raw: String): ModelSpec? {
        if (!isVertexName(raw)) return null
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

    /** Model base name for a resolved Vertex spec (strips prefix defensively). */
    fun upstreamModel(model: CatalogModel): String = model.name.removePrefix(PREFIX)
}

/** Reference cost estimate for Vertex Express records using public Gemini API list prices (not a bill). */
object VertexCost {
    const val USD_CNY = 7.2
    private data class Price(val input: Double, val cached: Double, val output: Double)

    private val PRICES = mapOf(
        "gemini-3.1-flash-lite" to Price(0.25, 0.025, 1.50),
        "gemini-3-flash-preview" to Price(0.50, 0.05, 3.00),
        "gemini-3.1-pro-preview" to Price(2.00, 0.20, 12.00),
        "gemini-3.5-flash-lite" to Price(0.25, 0.025, 1.50),
        "gemini-3.8-flash" to Price(1.00, 0.06, 2.45),
        "gemini-4-argon" to Price(4.00, 0.20, 20.00),
        "gemini-4-carbon" to Price(4.00, 0.20, 20.00),
        "gemini-4-neon" to Price(3.00, 0.15, 15.00),
        "gemini-4-hydrogen" to Price(1.50, 0.075, 7.50),
    )

    fun priceFor(model: String): Triple<Double, Double, Double>? {
        val key = model.trim().lowercase(Locale.ROOT).removePrefix("models/").removePrefix(VertexModels.PREFIX)
        val price = PRICES[key] ?: return null
        return Triple(price.input, price.cached, price.output)
    }

    fun estimate(model: String, promptTokens: Long, cachedTokens: Long, completionTokens: Long): Double? {
        val (input, cachedPrice, output) = priceFor(model) ?: return null
        val prompt = promptTokens.coerceAtLeast(0L)
        val completion = completionTokens.coerceAtLeast(0L)
        if (prompt == 0L && completion == 0L) return null
        val cached = cachedTokens.coerceIn(0L, prompt)
        return ((prompt - cached) * input + cached * cachedPrice + completion * output) / 1_000_000.0
    }

    fun formatUsd(usd: Double): String = format(usd, "$")
    fun formatCny(usd: Double): String = format(usd * USD_CNY, "¥")

    private fun format(value: Double, symbol: String): String {
        if (value <= 0) return symbol + "0"
        if (value >= 1) return trimZeros(String.format(Locale.ROOT, "%s%.2f", symbol, value), 2)
        if (value >= 0.01) return trimZeros(String.format(Locale.ROOT, "%s%.4f", symbol, value), 2)
        if (value >= 0.000001) return trimZeros(String.format(Locale.ROOT, "%s%.6f", symbol, value), 2)
        return symbol + "<0.000001"
    }

    private fun trimZeros(text: String, minDecimals: Int): String {
        val dot = text.indexOf('.')
        if (dot < 0) return text
        var end = text.length
        while (end - 1 - dot > minDecimals && text[end - 1] == '0') end--
        return text.substring(0, end)
    }
}

/**
 * Vertex Express channel: rotates through configured `AQ.` keys, switches us.rep/eu.rep for 4.x
 * models, and feeds upstream Gemini responses into the gateway's [GenerationChunk] pipeline so
 * streaming, OpenAI/Gemini output formats, capture and invocation records are shared with the
 * account-pool channel. Requests run inside [LocalGateway], so URL, local API key, port, tunnel
 * and foreground keep-alive are the same for both channels.
 */
class VertexClient(
    private val state: GatewayState,
    private val logs: RuntimeLogStore,
    private val globalBase: String = GLOBAL_BASE,
    private val usBase: String = US_REP_BASE,
    private val euBase: String = EU_REP_BASE,
    connectTimeoutSeconds: Long = 15L,
    /** 等待上游响应头的上限：超时后按可重试失败换路由，不影响已建立的流。null = 使用设置里的值。 */
    private val headerTimeoutSeconds: Long? = null,
    /** 流式响应中「最后一次新内容」之后允许的最大静默时间（滑动计时，每来一块新内容重新计时）。null = 使用设置里的值。 */
    private val streamIdleTimeoutSeconds: Long? = null,
) {
    private class KeyRuntime {
        @Volatile var cooldownUntil: Long = 0L   // key-level cooldown (401/403 only)
        @Volatile var lastError: String = ""
        @Volatile var uses: Long = 0L
        @Volatile var errors: Long = 0L
    }

    /** Local sliding-window quota + cooldown for one (key, model, region) route. */
    private class RouteRuntime(val cap: Int) {
        private val hits = ArrayDeque<Long>()
        @Volatile var limit: Int = cap            // adaptive: halves on 429/IO, recovers on successes
        @Volatile var cooldownUntil: Long = 0L
        @Volatile var strikes: Int = 0            // consecutive 429s → escalating cooldown
        @Volatile var successes: Int = 0          // successes since last failure → gradual recovery
        @Volatile var lastError: String = ""
        @Volatile var lastUsedAt: Long = 0L

        fun usedInWindow(now: Long): Int = synchronized(this) { prune(now); hits.size }

        fun oldestHit(now: Long): Long = synchronized(this) { prune(now); hits.firstOrNull() ?: Long.MAX_VALUE }

        fun recordHit(now: Long) = synchronized(this) {
            prune(now)
            hits.addLast(now)
            lastUsedAt = now
        }

        private fun prune(now: Long) {
            while (hits.isNotEmpty() && now - hits.first() >= VERTEX_QUOTA_WINDOW_MS) hits.removeFirst()
        }
    }

    private class Route(
        val key: VertexKey,
        val keyRt: KeyRuntime,
        val keyIndex: Int,
        val keyLabel: String,
        val runtime: RouteRuntime,
        val hostBase: String,
        val region: String,
    )

    private class RetryableFailure(val failure: GatewayFailure, val status: Int) : Exception(failure.message)

    private val keyRuntime = ConcurrentHashMap<String, KeyRuntime>()
    private val routeRuntime = ConcurrentHashMap<String, RouteRuntime>()
    private val keyCursor = AtomicInteger(0)
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // Fallback socket read timeout; the authoritative idle timer is the sliding
        // "no new content" watchdog inside readStream (resets on every emitted chunk, configured in settings).
        .readTimeout(STREAM_READ_BACKSTOP_SECONDS, TimeUnit.SECONDS)
        // HTTP/2 keepalive: long thinking before the first chunk leaves the stream idle, and
        // Google's front end / proxy nodes reset idle streams after ~100s (stream was reset:
        // CANCEL). Pings keep the connection visibly alive while waiting.
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    /** Configured keys (non-blank), newest last. */
    fun keys(): List<VertexKey> = state.snapshot.vertexKeys.filter { it.key.isNotBlank() }

    fun hasKeys(): Boolean = state.snapshot.vertexKeys.any { it.key.isNotBlank() }

    /** Models currently listed by this channel (empty until at least one key is configured). */
    fun models(): List<CatalogModel> = if (hasKeys()) VertexModels.list() else emptyList()

    /** Runtime status for the settings screen: usage, per-route quota/cooldown and last error of every saved key. */
    fun keyStatuses(now: Long = System.currentTimeMillis()): List<VertexKeyStatus> =
        state.snapshot.vertexKeys.mapIndexed { index, key ->
            val rt = keyRuntime[key.id]
            val routes = routeRuntime.entries.mapNotNull { (id, routeRt) ->
                val parts = id.split('|')
                if (parts.size != 3 || parts[0] != key.id) return@mapNotNull null
                VertexRouteStatus(
                    model = parts[1],
                    region = parts[2],
                    cooling = routeRt.cooldownUntil > now,
                    cooldownUntil = routeRt.cooldownUntil,
                    usedInWindow = routeRt.usedInWindow(now),
                    limit = routeRt.limit,
                    cap = routeRt.cap,
                    lastError = routeRt.lastError,
                )
            }.sortedWith(compareBy({ it.model }, { it.region }))
            VertexKeyStatus(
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

    private fun runtimeOf(key: VertexKey): KeyRuntime = keyRuntime.getOrPut(key.id) { KeyRuntime() }

    private fun routeOf(key: VertexKey, model: String, region: String): RouteRuntime {
        val id = "${key.id}|$model|$region"
        return routeRuntime.getOrPut(id) { RouteRuntime(VertexModels.quotaFor(model).rpm) }
    }

    /**
     * Orders every (key × region) route for one request:
     *  1. ready   — key/route not cooling and the local per-minute window is below the adaptive limit
     *  2. limited — route reached its local window cap (kept as a last resort, oldest hit first)
     *  3. cooling — key or route in cooldown, soonest recovery first
     * Keys rotate round-robin inside each region. The preferred region (eu.rep for 4.x) is listed
     * first so the frequently throttled us.rep host is only touched when eu.rep is cooling itself.
     */
    private fun routes(keys: List<VertexKey>, allKeys: List<VertexKey>, base: String, now: Long): List<Route> {
        if (keys.isEmpty()) return emptyList()
        val model = base.lowercase(Locale.ROOT)
        val start = Math.floorMod(keyCursor.getAndIncrement(), keys.size)
        val ready = ArrayList<Route>()
        val limited = ArrayList<Route>()
        val cooling = ArrayList<Route>()
        for (hostBase in regionBases(base)) {
            val region = regionLabel(hostBase)
            for (i in keys.indices) {
                val key = keys[(start + i) % keys.size]
                val keyRt = runtimeOf(key)
                val rt = routeOf(key, model, region)
                val keyIndex = allKeys.indexOfFirst { it.id == key.id }.let { if (it < 0) 0 else it } + 1
                val route = Route(key, keyRt, keyIndex, key.label.ifBlank { "密钥$keyIndex" }, rt, hostBase, region)
                when {
                    keyRt.cooldownUntil > now || rt.cooldownUntil > now -> cooling += route
                    rt.usedInWindow(now) >= rt.limit -> limited += route
                    else -> ready += route
                }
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
            if (rt.successes >= VERTEX_RECOVERY_SUCCESSES && rt.limit < rt.cap) {
                rt.limit++
                rt.successes = 0
            }
        }
    }

    /** Applies the right cooldown scope: 401/403 blocks the whole key, 429/5xx/IO only this route. */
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

    /** Network errors / timeouts / unparsable 200 bodies: cool this route briefly and slow it down. */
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

    /** 4.x models prefer eu.rep (measured far more reliable than us.rep); other models use the global host. */
    private fun regionBases(base: String): List<String> {
        if (VertexModels.isFourSeries(base)) return listOf(euBase, usBase)
        return listOf(globalBase)
    }

    private fun regionLabel(base: String): String {
        val lower = base.lowercase(Locale.ROOT)
        return when {
            "us.rep." in lower -> "us.rep"
            "eu.rep." in lower -> "eu.rep"
            "aiplatform.googleapis.com" in lower -> "global"
            else -> base
        }
    }

    internal suspend fun generate(
        spec: ModelSpec,
        body: JsonObject,
        trace: InvocationTrace,
        emit: suspend (GenerationChunk) -> Unit,
    ) {
        val base = VertexModels.upstreamModel(spec.model)
        val allKeys = state.snapshot.vertexKeys
        val keys = allKeys.filter { it.key.isNotBlank() }
        if (keys.isEmpty()) {
            throw GatewayFailure(503, "尚未配置 Vertex Express API Key，请在「设置 → Vertex Express 渠道」添加。")
        }
        val payload = JsonObject(body - "model").toString().toRequestBody(JSON_MEDIA)
        val config = state.snapshot.config
        val headerTimeout = headerTimeoutSeconds ?: config.headerTimeoutSeconds.toLong()
        val idleTimeout = streamIdleTimeoutSeconds ?: config.streamIdleTimeoutSeconds.toLong()
        val routes = routes(keys, allKeys, base, System.currentTimeMillis())
        val attempts = minOf(routes.size, VERTEX_MAX_ROUTES_PER_REQUEST)
        val routeQueue = routes.toMutableList()
        val requestStartedAt = System.currentTimeMillis()
        var longWaitFailures = 0
        var lastFailure: GatewayFailure? = null
        var activeKeyId: String? = null
        var emittedAny = false
        val sink: suspend (GenerationChunk) -> Unit = { chunk ->
            emittedAny = true
            emit(chunk)
        }
        var attemptIndex = 0
        while (routeQueue.isNotEmpty() && attemptIndex < attempts) {
            val i = attemptIndex++
            currentCoroutineContext().ensureActive()
            val route = routeQueue.removeAt(0)
            val attemptStartedAt = System.currentTimeMillis()
            val now = System.currentTimeMillis()
            // A 401/403 blocks the whole key for a while; skip its remaining region routes.
            if (route.keyRt.cooldownUntil > now) continue
            val switchedKey = activeKeyId != null && activeKeyId != route.key.id
            if (activeKeyId == null || switchedKey) {
                activeKeyId = route.key.id
                trace.update {
                    it.copy(accountId = route.key.id, accountLabel = "${VertexModels.DISPLAY_CHANNEL} · ${route.keyLabel}",
                        channel = VertexModels.CHANNEL,
                        switchCount = if (switchedKey) maxOf(it.switchCount, i) else it.switchCount,
                        tier = AccountTier.UNKNOWN, livePhase = "waiting")
                }
                trace.event(if (!switchedKey) "选中渠道" else "切换 Key",
                    "${VertexModels.DISPLAY_CHANNEL} · ${route.keyLabel}（Key #${route.keyIndex}）")
            } else {
                trace.event("切换区域", "重试 ${route.region}（$base）")
            }
            logs.log("Vertex", "${spec.requestId} → ${route.region} · ${route.keyLabel}（Key #${route.keyIndex}，第 ${i + 1} 条路由）", LogLevel.DEBUG)
            route.keyRt.uses++
            route.runtime.recordHit(now)
            val url = route.hostBase.trimEnd('/') + "/publishers/google/models/" + base +
                ":streamGenerateContent?alt=sse"
            val request = Request.Builder().url(url)
                .header("x-goog-api-key", route.key.key)
                .header("Accept", "text/event-stream")
                .header("Accept-Encoding", "identity")
                .header("User-Agent", "gggateway-vertex/1.0")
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
                        val message = vertexErrorMessage(raw, response.code)
                        val failure = GatewayFailure(response.code.takeIf { it in 400..599 } ?: 502, message)
                        if (response.code == 429 || response.code == 401 || response.code == 403 || response.code >= 500) {
                            throw RetryableFailure(failure, response.code)
                        }
                        throw failure
                    }
                    markRouteSuccess(route)
                    // The upstream SSE endpoint is used for every request: non-stream clients get the
                    // chunks aggregated by ResponseConversion, and a stalled route fails over quickly.
                    if (!withCallCancellation(call) { readStream(call, response, trace, sink, idleTimeout) }) throw IOException("上游返回空流")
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
                logs.log("Vertex", "${route.region} · ${route.keyLabel} HTTP $status：${retry.failure.message.orEmpty().takeUtf16Safe(160)}", LogLevel.WARN)
                lastFailure = retry.failure
                // 429 / 5xx: continue with the next route (other key / region). 401/403: skipped via key cooldown.
            } catch (failure: GatewayFailure) {
                throw failure
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (emittedAny) throw GatewayFailure(502, "Vertex 上游连接中断：${streamInterruptedText(error, idleTimeout)}")
                val waitedMs = System.currentTimeMillis() - attemptStartedAt
                val detail = friendlyConnectionError(error)
                markRouteRetryable(route, System.currentTimeMillis(), 15_000L, error.toString())
                trace.attemptFailed(route.keyLabel, "连接失败 · ${detail.takeUtf16Safe(160)}")
                logs.log("Vertex", "${route.region} · ${route.keyLabel} 连接失败（等待 ${waitedMs / 1000}s）：${error.message ?: error.javaClass.simpleName}", LogLevel.WARN)
                lastFailure = GatewayFailure(502, "Vertex 上游连接失败：$detail")
                if (waitedMs >= LONG_WAIT_FAILURE_MS) {
                    longWaitFailures++
                    val totalWaitedMs = System.currentTimeMillis() - requestStartedAt
                    // A route that produced nothing for a long stretch means the model/region is
                    // queued, not that this key is bad. Resending the same request key after key
                    // only multiplies the wait (observed: 5 keys, ~300s, still nothing). Allow at
                    // most one more long attempt, preferring a different region, then fail fast
                    // with a clear reason.
                    if (longWaitFailures >= 2 || totalWaitedMs >= TOTAL_WAIT_BUDGET_MS) {
                        throw GatewayFailure(502,
                            "Vertex 上游长时间无响应：已等待 ${totalWaitedMs / 1000} 秒、尝试 $attemptIndex 条路由仍无首字，" +
                                "连接被上游/代理重置（${error.message.orEmpty().takeUtf16Safe(80)}）。" +
                                "通常是该模型当前排队过久，可稍后重试或换一个模型/渠道。")
                    }
                    routeQueue.sortBy { if (it.region == route.region) 1 else 0 }
                }
            }
        }
        throw lastFailure ?: GatewayFailure(502, "Vertex Express 上游请求失败")
    }

    /** Plain-language version of the raw OkHttp/HTTP2 error for records and clients. */
    private fun friendlyConnectionError(error: IOException): String {
        val message = error.message.orEmpty()
        return when {
            "stream was reset" in message ->
                "等待上游响应时连接被重置（$message），通常是上游排队太久或代理节点回收了空闲连接"
            error is SocketTimeoutException -> "等待上游响应超时（$message）"
            message.isNotBlank() -> message
            else -> error.javaClass.simpleName
        }
    }

    /** Mid-stream failure text: a read timeout means "upstream went quiet", not "upstream is gone". */
    private fun streamInterruptedText(error: IOException, idleTimeoutSeconds: Long): String = when {
        error is SocketTimeoutException ->
            "生成中途超过 ${idleTimeoutSeconds}s 没有新内容（可能仍在思考或上游卡住），连接已中断"
        else -> error.message ?: error.javaClass.simpleName
    }

    private suspend fun readStream(
        call: Call,
        response: Response,
        trace: InvocationTrace,
        emit: suspend (GenerationChunk) -> Unit,
        idleTimeoutSeconds: Long,
    ): Boolean {
        val source = response.body?.source() ?: return false
        var sawChunk = false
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
                    trace.observe(chunk)
                    emit(chunk)
                    // Terminal frame: finish now instead of waiting for the upstream to close.
                    if (chunk.finish != null || chunk.promptBlocked) {
                        runCatching { call.cancel() }
                        break
                    }
                }
                if (idleTimedOut.get()) throw SocketTimeoutException("idle timeout")
                sawChunk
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

    private fun vertexErrorMessage(raw: String, status: Int): String {
        val parsed = runCatching { parseJson(raw) }.getOrNull()
        val error = parsed["error"]
        val message = error["message"].text?.trim().orEmpty()
        val kind = error["status"].text?.trim().orEmpty()
        if (message.isNotEmpty()) return (if (kind.isEmpty()) "" else "$kind: ") + message.takeUtf16Safe(600)
        val trimmed = raw.trim().takeUtf16Safe(600)
        return trimmed.ifEmpty { "HTTP $status" }
    }

    companion object {
        const val GLOBAL_BASE = "https://aiplatform.googleapis.com/v1"
        const val US_REP_BASE = "https://aiplatform.us.rep.googleapis.com/v1"
        const val EU_REP_BASE = "https://aiplatform.eu.rep.googleapis.com/v1"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

/** Local sliding-window length for per-minute quota accounting (matches the official RPM unit). */
private const val VERTEX_QUOTA_WINDOW_MS = 60_000L

/** Consecutive successes needed before a throttled route raises its local limit by one. */
private const val VERTEX_RECOVERY_SUCCESSES = 8

/** Upper bound of (key × region) routes tried inside one request. */
private const val VERTEX_MAX_ROUTES_PER_REQUEST = 8

/** A no-output attempt at least this long counts as a long wait (model/region queueing). */
private const val LONG_WAIT_FAILURE_MS = 60_000L

/** Total no-output wait budget across routes before failing fast instead of switching keys. */
private const val TOTAL_WAIT_BUDGET_MS = 180_000L

/** OkHttp 读超时兜底（秒）；真正的流空闲超时由看门狗按设置值执行。 */
private const val STREAM_READ_BACKSTOP_SECONDS = 600L

/** Converts one Vertex generateContent JSON response / SSE chunk into the gateway's common chunk shape. */
internal fun parseVertexResponse(obj: JsonObject): GenerationChunk? {
    val candidate = obj["candidates"].items.firstOrNull()
    val feedback = obj["promptFeedback"]?.let { fb ->
        val reason = fb["blockReason"].text?.takeIf { it.isNotBlank() && it != "BLOCK_REASON_UNSPECIFIED" }
        reason?.let {
            objectOf("blockReason" to value(it),
                "blockReasonMessage" to value(fb["blockReasonMessage"].text?.takeIf(String::isNotEmpty)))
        }
    }
    val parts = candidate["content"]["parts"].items.mapNotNull { part ->
        val src = part as? JsonObject ?: return@mapNotNull null
        val filtered = JsonObject(src.filterKeys { it in VERTEX_PART_KEYS })
        if (filtered.isEmpty()) null else filtered
    }
    val finish = candidate["finishReason"].text?.takeIf { it.isNotBlank() && it != "FINISH_REASON_UNSPECIFIED" }
    val finishMessage = candidate["finishMessage"].text?.takeIf(String::isNotEmpty)
    val usage = parseVertexUsage(obj["usageMetadata"])
    val responseId = obj["responseId"].text?.takeIf(String::isNotEmpty)
    if (parts.isEmpty() && finish == null && feedback == null && usage == null) return null
    return GenerationChunk(parts = parts, finish = finish, finishMessage = finishMessage, feedback = feedback,
        usage = usage, responseId = responseId)
}

private val VERTEX_PART_KEYS = setOf(
    "text", "thought", "thoughtSignature", "functionCall", "inlineData", "fileData",
    "executableCode", "codeExecutionResult", "functionResponse",
)

internal fun parseVertexUsage(raw: JsonElement?): Usage? {
    val meta = raw as? JsonObject ?: return null
    fun count(key: String): Long = meta[key].long?.coerceAtLeast(0L) ?: 0L
    val input = count("promptTokenCount")
    val output = count("candidatesTokenCount")
    val cached = count("cachedContentTokenCount")
    val thoughts = count("thoughtsTokenCount")
    val tools = count("toolCallPromptTokenCount")
    if (input == 0L && output == 0L && cached == 0L && thoughts == 0L && tools == 0L) return null
    val total = count("totalTokenCount").takeIf { it > 0 } ?: Usage.count(Usage.count(Usage.count(input, output), thoughts), tools)
    return Usage(input, output, cached, thoughts, tools, total)
}
