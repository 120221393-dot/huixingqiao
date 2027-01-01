@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.gggateway.gateway

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.jvm.javaio.toOutputStream
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.BindException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.util.UUID

private const val REQUEST_BODY_LIMIT = 32 * 1024 * 1024
private const val REQUEST_HEADER_LIMIT = 64 * 1024
private const val RESPONSE_WRITE_SLICE = 64 * 1024

enum class GatewayPhase { STOPPED, STARTING, RUNNING }

fun interface StreamPower { fun acquire(): AutoCloseable }

class LocalGateway(
    private val state: GatewayState,
    val upstream: PlaygroundClient,
    val invocations: InvocationStore,
    val logs: RuntimeLogStore,
    val captures: RawTrafficStore,
    private val streamPower: StreamPower = StreamPower { AutoCloseable {} },
    private val elapsedTime: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sseKeepaliveIntervalMs: Long = 25_000L,
    private val ssePreHeaderKeepaliveMs: Long = 100_000L,
    /** Local/LAN SSE: commit 200 + keepalive comments after this wait if upstream has not produced a first event yet. */
    private val localPreHeaderKeepaliveMs: Long = 1_500L,
    /** Interval between pre-first-token keepalive comments while waiting for slow upstreams. */
    private val preTokenKeepaliveMs: Long = 2_000L,
    /** Vertex Express channel (`ver-` models). Runs inside this same service/port as the account pool. */
    private val vertex: VertexClient? = null,
    /** Robin channel (`rb-` models): Google OAuth accounts on the Gemini mobile app backend. */
    private val robin: RobinClient? = null,
    /** Gemini API free-tier channel (`ai-` models): pasted `AIza.` keys on the public Gemini API endpoint. */
    private val geminiApi: GeminiApiClient? = null,
    /** 本地错误中心：失败请求自动分类后写入 errors.jsonl。 */
    private val errors: ErrorStore? = null,
) {
    private val lifecycle = Mutex()
    private val listeners = mutableListOf<EmbeddedServer<GatewayCioEngine, CIOApplicationEngine.Configuration>>()
    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var preloadJob: Job? = null
    private val status = MutableStateFlow(GatewayPhase.STOPPED)
    private val startedAt = MutableStateFlow<Long?>(null)
    private val requests = mutableSetOf<Job>()
    val phase = status.asStateFlow()
    val runningSince = startedAt.asStateFlow()
    @Volatile private var generation = 0L
    @Volatile var boundPort: Int? = null
        private set
    val tunnelOriginToken: String = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val signatures = ThoughtSignatures()

    companion object {
        const val TUNNEL_ORIGIN_HEADER = "X-GG-Tunnel-Origin"
        /** 启动时最多等待模型目录刷新多久；超时后先进入 RUNNING，刷新在后台继续。 */
        private const val INITIAL_REFRESH_WAIT_MS = 6_000L
    }

    suspend fun start() {
        val session = lifecycle.withLock {
            if (status.value != GatewayPhase.STOPPED) return
            status.value = GatewayPhase.STARTING
            val id = ++generation
            val config = state.snapshot.config
            upstream.enable()
            try {
                val bindHost = if (config.allowLan) "0.0.0.0" else "127.0.0.1"
                open(bindHost, config.port, id)
                boundPort = config.port
                if (config.ipv6Loopback) {
                    try { open("::1", config.port, id) } catch (error: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (!config.allowLan || !error.isBindException()) {
                            logs.log("HTTP", "IPv6 回环监听失败：${error.message}", LogLevel.WARN)
                        }
                    }
                }
                if (config.allowLan) {
                    val lan = preferredLanIPv4()?.let { " · 局域网 http://$it:${config.port}" } ?: "（已开启局域网访问）"
                    logs.log("HTTP", "本地服务已启动：${config.baseUrl}$lan")
                } else {
                    logs.log("HTTP", "本地服务已启动：${config.baseUrl}")
                }
                preloadJob?.cancel()
                preloadJob = preloadScope.launch {
                    try {
                        upstream.refreshAll()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        logs.log("Upstream", "启动时刷新模型目录失败：${error.message ?: error.javaClass.simpleName}", LogLevel.WARN)
                    }
                }
                id
            } catch (error: Exception) {
                withContext(NonCancellable) { stopLocked() }
                throw error
            }
        }
        // 不无限等待上游刷新（网络不通/经代理时单次请求可能挂很久）。
        // 已保存模型目录时立即进入 RUNNING（刷新在后台继续），避免每次重启动都有数秒窗口返回 503「正在启动」；
        // 尚无保存目录时先等最多 6 秒，仍未完成就进入 RUNNING，刷新任务在后台继续。
        val hasSavedCatalog = !upstream.catalog().usesDefaults
        if (hasSavedCatalog) {
            logs.log("HTTP", "沿用已保存的模型目录，本地服务立即就绪，模型目录在后台刷新", LogLevel.DEBUG)
        } else {
            val finished = withTimeoutOrNull(INITIAL_REFRESH_WAIT_MS) { preloadJob?.join() }
            if (finished == null) {
                logs.log("HTTP", "模型目录刷新较慢，本地服务已先启动，稍后在后台继续加载", LogLevel.WARN)
            }
        }
        lifecycle.withLock {
            if (session == generation && status.value == GatewayPhase.STARTING) {
                startedAt.value = elapsedTime()
                status.value = GatewayPhase.RUNNING
            }
        }
    }

    suspend fun stop() = lifecycle.withLock { stopLocked() }

    private suspend fun stopLocked() = withContext(NonCancellable) {
        val active = status.value != GatewayPhase.STOPPED
        generation++
        preloadJob?.cancel()
        preloadJob = null
        status.value = GatewayPhase.STOPPED
        startedAt.value = null
        boundPort = null
        val pending = synchronized(requests) { requests.toList().also { requests.clear() } }
        withContext(cleanupDispatcher) {
            pending.forEach { it.cancel() }
            try {
                listeners.forEach { runCatching { it.stop(0, 1000) } }
                listeners.clear()
            } finally {
                upstream.stop()
            }
        }
        if (active) logs.log("HTTP", "本地服务已停止")
    }

    private suspend fun open(address: String, port: Int, id: Long) {
        val listenerConfig = serverConfig {
            parentCoroutineContext = CoroutineExceptionHandler { _, error ->
                if (!error.isBindException()) {
                    logs.log("HTTP", "监听 $address:$port 异常：${error.message ?: error.javaClass.simpleName}", LogLevel.ERROR)
                }
            }
            module {
                intercept(ApplicationCallPipeline.Call) {
                    val job = currentCoroutineContext().job
                    val accepted = synchronized(requests) { id == generation && requests.add(job) }
                    if (accepted) try {
                        route(call, port, id)
                    } finally {
                        synchronized(requests) { requests.remove(job) }
                    }
                    finish()
                }
            }
        }
        val server = embeddedServer(GatewayCio, listenerConfig) {
            connector { host = address; this.port = port }
            connectionIdleTimeoutSeconds = 1_830
            reuseAddress = true
        }
        try {
            withContext(Dispatchers.IO) {
                server.start(wait = false)
                withTimeout(5000) { server.engine.resolvedConnectors() }
            }
            listeners.add(server)
        } catch (error: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { server.stop(0, 500) }
            if (error is CancellationException) {
                currentCoroutineContext().ensureActive()
                val cause = generateSequence(error.cause) { it.cause }.take(8)
                    .firstOrNull { it is Exception && it !is CancellationException }
                throw (cause as? Exception ?: IOException("无法监听 $address:$port", error))
            }
            throw error
        }
    }

    private suspend fun route(call: ApplicationCall, port: Int, id: Long) {
        val method = call.request.httpMethod
        val rawPath = call.request.path()
        val config = state.snapshot.config
        val path = GatewayRoutePath.canonical(rawPath, config.compatibleRoutes)
        val protocol = ApiProtocol.infer(path)
        val safePath = diagnosticField(rawPath, 1024)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        try {
            val contentLength = try { validateRequestHeaders(call) } catch (error: GatewayFailure) {
                call.response.header(HttpHeaders.Connection, "close")
                throw error
            }
            val hasApiKey = LocalApiKey.valid(LocalApiKey.normalize(config.apiKey))
            val origin = localOrigin(call, port, config.allowLan, config.ipv6Loopback, hasApiKey)
            if (origin != null) {
                call.response.header(HttpHeaders.AccessControlAllowOrigin, origin)
                call.response.header(HttpHeaders.Vary, "Origin")
                call.response.header(HttpHeaders.AccessControlExposeHeaders, "Retry-After")
            }
            if (method == HttpMethod.Options) {
                if (origin != null) {
                    call.response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, OPTIONS")
                    call.response.header(HttpHeaders.AccessControlAllowHeaders, "*, Authorization")
                    if (call.request.headers["Access-Control-Request-Private-Network"]?.trim().equals("true", ignoreCase = true)) {
                        call.response.header("Access-Control-Allow-Private-Network", "true")
                    }
                } else call.response.header(HttpHeaders.Allow, "GET, POST, OPTIONS")
                call.respondText("", status = HttpStatusCode.NoContent)
                return
            }
            val query = call.request.queryParameters.entries().mapNotNull { (key, values) -> values.firstOrNull()?.let { key to it } }.toMap()
            if (!validKey(call, query["key"], config)) {
                throw GatewayFailure(401, "Invalid API key")
            }
            if (status.value != GatewayPhase.RUNNING) throw GatewayFailure(503, "本地服务正在启动，正在加载模型目录。")
            // All channels are listed by the same /v1/models and /v1beta/models endpoints.
            val extraModels = vertex?.models().orEmpty() + robin?.models().orEmpty() + geminiApi?.models().orEmpty()
            val baseCatalog = upstream.catalog().let { if (extraModels.isEmpty()) it else it.copy(vertexModels = extraModels) }
            val catalog = if (config.fusionMode || config.bareFusionMode) {
                val pgAvailable = baseCatalog.entries
                    .filter { it.requiresTier == null && it.accountIds.isNotEmpty() }
                    .map { it.model }
                baseCatalog.copy(
                    fusionEntries = if (config.fusionMode) FusionModels.build(pgAvailable, extraModels) else baseCatalog.fusionEntries,
                    bareEntries = if (config.bareFusionMode) FusionModels.build(pgAvailable, extraModels, bare = true) else baseCatalog.bareEntries,
                    bareFusion = config.bareFusionMode,
                )
            } else baseCatalog
            if (method == HttpMethod.Get && path.trimEnd('/') in setOf("/v1/models", "/v1beta/models")) {
                val payload = try { catalog.list(protocol, query) } catch (error: IllegalArgumentException) { throw GatewayFailure(400, error.message.orEmpty()) }
                call.json(payload)
                return
            }
            if (method == HttpMethod.Post && (path == "/v1/chat/completions" || target(path) != null)) {
                invoke(call, protocol, path, safePath, query, catalog, id, contentLength)
                return
            }
            throw GatewayFailure(404, "Unsupported route: ${method.value} $safePath")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ClientDisconnected) {
            return
        } catch (error: GatewayFailure) {
            if (call.response.isCommitted) return
            val payload = clientError(protocol, error)
            if (error.retryAfter != null) call.response.header(HttpHeaders.RetryAfter, error.retryAfter.toString())
            try { call.json(payload, error.status) } catch (_: ClientDisconnected) { return }
            val isModelList = method == HttpMethod.Get && path.trimEnd('/') in setOf("/v1/models", "/v1beta/models")
            if (protocol != ApiProtocol.DEBUG && error.status != 401 && !isModelList) {
                captureControl(port, method.value, safePath, protocol, error.status, payload)
            }
        } catch (error: Exception) {
            logs.log("HTTP", "${method.value} $safePath：${error.message}", LogLevel.WARN)
            if (!call.response.isCommitted) {
                try { call.json(clientError(protocol, GatewayFailure(500, "Local gateway error")), 500) }
                catch (_: ClientDisconnected) { return }
            }
        }
    }

    /**
     * Channel dispatch by model-id prefix: `ver-*` goes to Vertex Express, `rb-*` to the Robin
     * channel, `ai-*` to the Gemini API free-tier channel, everything else resolves through the
     * account-pool catalog exactly as before.
     */
    private fun resolveModel(name: String, catalog: Catalog): ModelSpec {
        if (FusionModels.isFusionName(name)) {
            if (!state.snapshot.config.fusionMode) {
                throw GatewayFailure(404, "Unknown model: ${diagnosticField(name, 256)}（融合模式未开启）")
            }
            return catalog.resolve(name) ?: throw GatewayFailure(404, "Unknown fusion model: ${diagnosticField(name, 256)}")
        }
        if (VertexModels.isVertexName(name)) {
            val client = vertex ?: throw GatewayFailure(503, "Vertex Express 渠道未启用。")
            return VertexModels.resolve(name) ?: throw GatewayFailure(404, "Unknown model: ${diagnosticField(name, 256)}")
        }
        if (RobinModels.isRobinName(name)) {
            val client = robin ?: throw GatewayFailure(503, "Robin 渠道未启用。")
            return client.resolve(name) ?: throw GatewayFailure(404, "Unknown Robin model: ${diagnosticField(name, 256)}")
        }
        if (GeminiApiModels.isName(name)) {
            val client = geminiApi ?: throw GatewayFailure(503, "Gemini API 免费 Key 渠道未启用。")
            return GeminiApiModels.resolve(name) ?: throw GatewayFailure(404, "Unknown Gemini API model: ${diagnosticField(name, 256)}")
        }
        return catalog.resolve(name) ?: throw GatewayFailure(404, "Unknown model: ${diagnosticField(name, 256)}")
    }

    private fun isVertexModel(spec: ModelSpec): Boolean = spec.model.prefix == VertexModels.PREFIX
    private fun isRobinModel(spec: ModelSpec): Boolean = spec.model.prefix == RobinModels.PREFIX
    private fun isGeminiApiModel(spec: ModelSpec): Boolean = spec.model.prefix == GeminiApiModels.PREFIX

    /** 融合模式：为 `fusion-<model>` 随机挑选一个可用渠道，并换成该渠道的真实模型规格。 */
    private fun fusionSpec(catalog: Catalog, spec: ModelSpec): ModelSpec =
        pickFusedSpec(catalog.fusionEntries, catalog, spec, FusionModels.displayId(spec.model.name), "Unknown fusion model")

    /** 同模型渠道融合：为无前缀模型名随机挑选一个可用渠道，并换成该渠道的真实模型规格。 */
    private fun bareSpec(catalog: Catalog, spec: ModelSpec): ModelSpec =
        pickFusedSpec(catalog.bareEntries, catalog, spec, spec.model.name, "未知的融合模型")

    private fun pickFusedSpec(entries: List<FusionEntry>, catalog: Catalog, spec: ModelSpec, label: String, unknown: String): ModelSpec {
        val entry = entries.firstOrNull { it.model.name == spec.model.name }
            ?: throw GatewayFailure(404, "$unknown: ${diagnosticField(spec.requestId, 256)}")
        val channel = entry.pick(spec.thinking) ?: throw GatewayFailure(
            400,
            "融合模型 $label 没有" +
                (if (spec.thinking != null) "支持思考等级 ${spec.thinking} " else "可用的") + "渠道",
        )
        val base = entry.model.name
        val resolved = when (channel) {
            FusionChannel.PLAYGROUND -> catalog.resolve("pg-$base")
            FusionChannel.VERTEX -> VertexModels.resolve("ver-$base")
            FusionChannel.ROBIN -> robin?.resolve("rb-$base")
            FusionChannel.GEMINI_API -> GeminiApiModels.resolve("ai-$base")
        } ?: throw GatewayFailure(502, "融合模型渠道解析失败：${channel.prefix}$base")
        return resolved.copy(requestId = spec.requestId, thinking = spec.thinking ?: resolved.thinking)
    }

    private fun target(path: String): MatchResult? = GatewayRoutePath.parseGeminiAction(path)

    private suspend fun invoke(call: ApplicationCall, protocol: ApiProtocol, path: String, safePath: String,
        query: Map<String, String>, catalog: Catalog, id: Long, contentLength: Long?) {
        val target = target(path)
        val requestedDelivery = target?.let {
            when {
                it.groupValues[2] == "generateContent" -> Delivery.ONE
                query["alt"].equals("sse", true) -> Delivery.SSE
                else -> Delivery.JSON_ARRAY
            }
        }
        val acceptsSse = call.request.headers.getAll(HttpHeaders.Accept).orEmpty()
            .any { header -> header.split(',').any { it.substringBefore(';').trim().equals("text/event-stream", true) } }
        val trace = InvocationTrace(invocations, InvocationRecord(path = safePath, protocol = protocol,
            model = diagnosticField(target?.groupValues?.get(1).orEmpty(), 256),
            delivery = (requestedDelivery ?: if (acceptsSse) Delivery.SSE else Delivery.ONE).label,
            status = InvocationStatus.ACTIVE, livePhase = "waiting"))
        val capturesOn = state.snapshot.config.saveCaptures
        var capture: RequestCapture? = null
        var response: ResponseConversion? = null
        var code = 200
        var end = InvocationStatus.SUCCESS
        var errorMessage: String? = null
        var clientResponse: String? = null
        var vertexSpec: ModelSpec? = null
        fun interrupted() {
            val stopped = id != generation || status.value == GatewayPhase.STOPPED
            code = if (stopped) 503 else 499
            end = if (stopped) InvocationStatus.ERROR else InvocationStatus.CANCELLED
            errorMessage = if (stopped) "本地服务已停止。" else "Client disconnected"
        }
        val requestJob = currentCoroutineContext().job
        var disconnect: DisposableHandle? = null
        try {
            try {
                if (capturesOn) {
                    val headers = call.request.headers.entries()
                        .filterNot { (key, _) -> key.equals(TUNNEL_ORIGIN_HEADER, ignoreCase = true) }
                        .joinToString("\n") { (key, fields) -> "$key: ${fields.joinToString(", ")}" }
                    capture = RequestCapture(DiagnosticRedaction.sanitize(headers))
                }
                val request = readRequest(call, contentLength, trace.record.id.takeIf { capturesOn })
                val name = target?.groupValues?.get(1)
                    ?: request["model"].text?.takeIf(String::isNotBlank)
                    ?: "pg-${Playground.BOOTSTRAP_MODEL}"
                val streamRequested = request["stream"].boolean == true ||
                    request["stream"].text.equals("true", ignoreCase = true)
                val delivery = requestedDelivery ?: if (streamRequested) Delivery.SSE else Delivery.ONE
                val safeName = diagnosticField(name, 256)
                trace.update { it.copy(model = safeName, delivery = delivery.label) }
                val spec = resolveModel(name, catalog).let { resolved ->
                    when {
                        resolved.model.prefix == FusionModels.PREFIX -> fusionSpec(catalog, resolved)
                        resolved.model.prefix.isEmpty() && catalog.bareFusion &&
                            catalog.bareEntries.any { it.model.name == resolved.model.name } -> bareSpec(catalog, resolved)
                        else -> resolved
                    }
                }
                val vSpec = if (isVertexModel(spec)) spec else null
                val rSpec = if (isRobinModel(spec)) spec else null
                val aiSpec = if (isGeminiApiModel(spec)) spec else null
                vertexSpec = vSpec
                val body = RequestConversion.gemini(protocol, request, spec, signatures)
                val search = body["tools"].items.any { it["googleSearch"].present != null }
                // The WAA wire format is only needed for the account-pool channel.
                val wire = if (vSpec == null && rSpec == null && aiSpec == null) WireEncoder.encode(body, VertexModels.upstreamModel(spec.model)) else JsonArray(emptyList())
                val thinkingConfig = body["generationConfig"]["thinkingConfig"]
                val thinkingLevel = thinkingConfig["thinkingLevel"].text
                val thinkingDisabled = thinkingLevel == null && thinkingConfig["thinkingBudget"].integer == 0
                val safeUpstreamModel = diagnosticField(when {
                    vSpec != null -> VertexModels.displayId(VertexModels.upstreamModel(spec.model))
                    rSpec != null -> RobinModels.PREFIX + spec.model.name
                    aiSpec != null -> GeminiApiModels.displayId(GeminiApiModels.upstreamModel(spec.model))
                    else -> spec.model.name
                }, 256)
                trace.update { it.copy(upstreamModel = safeUpstreamModel, thinking = thinkingLevel,
                    channel = when { vSpec != null -> VertexModels.CHANNEL; rSpec != null -> RobinModels.CHANNEL; aiSpec != null -> GeminiApiModels.CHANNEL; else -> "" },
                    imageInput = body["contents"].items.any { content -> content["parts"].items.any { part ->
                        val mime = part["inlineData"]["mimeType"].text ?: part["fileData"]["mimeType"].text
                        mime?.startsWith("image/") == true
                    } }) }
                trace.resolved(safeName, safeUpstreamModel, thinkingLevel ?: spec.thinking, thinkingDisabled)
                val conversion = ResponseConversion(protocol, spec, delivery != Delivery.ONE, request["stream_options"]["include_usage"].boolean ?: true,
                    search, capturesOn, signatures)
                response = conversion
                fun armDisconnect() {
                    disconnect?.dispose()
                    disconnect = call.attributes[ClientSocketReadJob].invokeOnCompletion {
                        requestJob.cancel(CancellationException("Client disconnected"))
                    }
                }
                fun disarmDisconnect() {
                    disconnect?.dispose()
                    disconnect = null
                }
                armDisconnect()
                currentCoroutineContext().ensureActive()
                // One producer abstraction for every channel: account pool (WAA wire), Vertex Express or Robin (gRPC).
                val produce: suspend (suspend (GenerationChunk) -> Unit) -> Unit = { emitChunk ->
                    if (vSpec != null && vertex != null) {
                        vertex.generate(spec, body, trace, emitChunk)
                    } else if (rSpec != null && robin != null) {
                        robin.generate(spec, body, trace, emitChunk)
                    } else if (aiSpec != null && geminiApi != null) {
                        geminiApi.generate(spec, body, trace, emitChunk)
                    } else {
                        upstream.generate(spec, wire, catalog, trace, capture, emitChunk)
                    }
                }
                streamPower.acquire().use {
                    if (delivery == Delivery.ONE) {
                        produce { conversion.accept(it) {} }
                        ensureLive(id)
                        val payload = conversion.clientResponse() ?: throw GatewayFailure(502, "上游响应为空。")
                        if (capturesOn) clientResponse = capturedJson(payload)
                        trace.returningBufferedResponse()
                        disarmDisconnect()
                        call.json(payload)
                        trace.observeClientResponse(payload)
                        ensureLive(id)
                        conversion.commitSignatures()
                    } else {
                        val streaming = streamGeneration(call, id, protocol, delivery, spec, trace, capture, conversion, produce,
                            armDisconnect = ::armDisconnect, disarmDisconnect = ::disarmDisconnect)
                        code = streaming.first
                        errorMessage = streaming.second
                        end = if (code == 200) InvocationStatus.SUCCESS else InvocationStatus.ERROR
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException || error is ClientDisconnected) throw error
                ensureLive(id)
                val failure = error as? GatewayFailure ?: GatewayFailure(if (error is IllegalArgumentException) 400 else 502,
                    error.message ?: "Generation failed")
                code = failure.status
                end = InvocationStatus.ERROR
                errorMessage = failure.message
                if (!call.response.isCommitted) {
                    disconnect?.dispose()
                    if (failure.retryAfter != null) call.response.header(HttpHeaders.RetryAfter, failure.retryAfter.toString())
                    val payload = clientError(protocol, failure)
                    if (capturesOn) clientResponse = capturedJson(payload)
                    call.json(payload, code)
                    trace.observeClientResponse(payload)
                }
            }
        } catch (cancelled: CancellationException) {
            interrupted()
            throw cancelled
        } catch (_: ClientDisconnected) {
            interrupted()
        } finally {
            disconnect?.dispose()
            val captured = capture
            withContext(NonCancellable) {
                val captureId = if (captured != null) runCatching {
                    val last = captured.lastRound
                    val summary = CaptureSummary(id = trace.record.id, invocationId = trace.record.id, category = CaptureCategory.CHAT,
                        method = "POST", clientPath = safePath, protocolKind = protocol.label, model = trace.record.model,
                        accountLabel = trace.record.accountLabel, stream = trace.record.stream, httpStatus = code,
                        durationMs = trace.durationMs, errorMessage = errorMessage?.let(DiagnosticRedaction::sanitize)?.takeUtf16Safe(2048))
                    captures.saveStaged(CapturedTraffic(summary = summary, clientRequestHeaders = captured.headers,
                        upstreamWireBody = last?.wireBody.orEmpty(), upstreamRawResponse = last?.rawResponse.orEmpty(),
                        upstreamRounds = captured.allRounds, upstreamChunks = captured.upstreamChunks,
                        upstreamMergedResponse = capturedJson(response?.mergedGemini()),
                        clientRawResponse = clientResponse ?: captured.clientRaw.text(), clientChunks = captured.clientChunks,
                        clientMergedResponse = clientResponse ?: capturedJson(response?.clientResponse())), captured.wireBodies)
                }.onFailure { logs.log("Capture", "请求与响应数据保存失败（${it.javaClass.simpleName}）", LogLevel.WARN) }.getOrNull() else null
                val vs = vertexSpec
                if (vs != null) {
                    val record = trace.record
                    val estimate = VertexCost.estimate(VertexModels.upstreamModel(vs.model), record.inputTokens ?: 0L, record.cacheTokens,
                        (record.outputTokens ?: 0L) + record.thinkingTokens)
                    if (estimate != null) trace.update { it.copy(estimatedUsd = estimate) }
                }
                trace.finish(end, code, errorMessage, captureId, response?.groundingSources ?: 0)
                if (end != InvocationStatus.SUCCESS) {
                    runCatching { errors?.record(ErrorEntry.from(trace.record)) }
                }
                if (end != InvocationStatus.SUCCESS) logs.log("Request", "[${trace.record.id.take(6)}] HTTP $code $errorMessage", LogLevel.WARN)
            }
        }
    }

    private suspend fun streamGeneration(
        call: ApplicationCall, id: Long, protocol: ApiProtocol, delivery: Delivery, spec: ModelSpec,
        trace: InvocationTrace, capture: RequestCapture?, conversion: ResponseConversion,
        produce: suspend (suspend (GenerationChunk) -> Unit) -> Unit,
        armDisconnect: () -> Unit, disarmDisconnect: () -> Unit,
    ): Pair<Int, String?> {
        var failure: GatewayFailure? = null
        var terminalDelivered = false
        try {
            coroutineScope {
                data class Message(val event: OutputEvent? = null, val failure: GatewayFailure? = null)
                val messages = Channel<Message>(32)
                val producer = launch {
                    suspend fun emit(event: OutputEvent) { messages.send(Message(event = event)) }
                    try {
                        produce { conversion.accept(it, ::emit) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        messages.send(Message(failure = error as? GatewayFailure ?: GatewayFailure(502, error.message ?: "Generation failed")))
                    } finally {
                        messages.close()
                    }
                }
                try {
                    val config = state.snapshot.config
                    val fromTunnel = isFromLocalTunnel(call)
                    val preHeaderKeepaliveMs = when {
                        delivery != Delivery.SSE -> 0L
                        fromTunnel -> if (config.tunnelPreHeaderKeepalive && ssePreHeaderKeepaliveMs > 0L) ssePreHeaderKeepaliveMs else 0L
                        // Long prompts/thinking can take 10s+ before the first upstream event. Without early
                        // headers local clients (e.g. SillyTavern/TauriTavern) only see a hanging connection
                        // and report "cannot connect to API". Gate on the existing SSE keepalive switch.
                        config.sseKeepalive && localPreHeaderKeepaliveMs > 0L -> localPreHeaderKeepaliveMs
                        else -> 0L
                    }

                    // Wait up to preHeaderKeepaliveMs before committing 200 (tunnel SSE only) so normal upstream errors keep their real HTTP status code.
                    var committedEarly = false
                    val first: Message? = if (preHeaderKeepaliveMs > 0L) {
                        val initial = select<kotlinx.coroutines.channels.ChannelResult<Message>?> {
                            messages.onReceiveCatching { it }
                            onTimeout(preHeaderKeepaliveMs) { null }
                        }
                        if (initial == null) {
                            committedEarly = true
                            null
                        } else {
                            initial.getOrNull()
                        }
                    } else {
                        messages.receiveCatching().getOrNull()
                    }
                    first?.failure?.let { throw it }
                    val immediateFinish = if (!committedEarly && first == null) {
                        disarmDisconnect()
                        ensureLive(id)
                        buildList { conversion.finish(::add) }.ifEmpty { throw GatewayFailure(502, "上游响应为空。") }
                    } else emptyList()
                    ensureLive(id)
                    val contentType = if (delivery == Delivery.SSE) ContentType.Text.EventStream else ContentType.Application.Json
                    call.response.header("X-Accel-Buffering", "no")
                    writingResponse {
                        call.respondBytesWriter(contentType, HttpStatusCode.OK) {
                            var any = false
                            suspend fun framing(frame: String) {
                                writeFrame(frame)
                                capture?.clientRaw?.append(frame)
                            }
                            if (delivery == Delivery.JSON_ARRAY) framing("[")
                            suspend fun write(event: OutputEvent) {
                                ensureLive(id)
                                val json = event.body.toString()
                                val payload = if (delivery == Delivery.SSE) "data: $json\n\n"
                                else (if (any) "," else "") + json
                                writeFrame(payload)
                                trace.observeClientResponse(event.body)
                                any = true
                                capture?.clientChunk(payload, json)
                            }
                            suspend fun writeStreamEvent(event: OutputEvent) {
                                val terminal = delivery == Delivery.SSE && event.isTerminal(protocol)
                                if (terminal) {
                                    // Pause callback strictly across the terminal flush so a loopback close cannot race before terminalDelivered is set.
                                    ensureLive(id)
                                    disarmDisconnect()
                                }
                                write(event)
                                if (terminal) {
                                    terminalDelivered = true
                                    trace.event("终局帧已送达", "不再等待上游断开，直接收尾")
                                    // Re-arm immediately so a client that stops right after the terminal frame still cancels
                                    // any trailing work (usage chunk / [DONE] / captures) while preserving the 200 result.
                                    armDisconnect()
                                    ensureLive(id)
                                }
                            }
                            if (committedEarly) {
                                ensureLive(id)
                                writeFrame(": keepalive\n\n")
                            }
                            if (first != null || committedEarly) {
                                first?.event?.let { writeStreamEvent(it) }
                                while (!terminalDelivered) {
                                    // Pre-header keepalive pulses ONLY until the first real event arrives (`!any`);
                                    // once real output starts, mid-stream heartbeats are governed strictly by `config.sseKeepalive`.
                                    val waitingFirstEvent = committedEarly && !any
                                    val waitKeepaliveMs =
                                        if (delivery == Delivery.SSE && sseKeepaliveIntervalMs > 0L &&
                                            (config.sseKeepalive || waitingFirstEvent)
                                        ) {
                                            if (waitingFirstEvent) minOf(sseKeepaliveIntervalMs, preTokenKeepaliveMs)
                                            else sseKeepaliveIntervalMs
                                        } else 0L
                                    val received = if (waitKeepaliveMs > 0L) {
                                        select<kotlinx.coroutines.channels.ChannelResult<Message>?> {
                                            messages.onReceiveCatching { it }
                                            onTimeout(waitKeepaliveMs) { null }
                                        }
                                    } else {
                                        messages.receiveCatching()
                                    }
                                    if (received == null) {
                                        ensureLive(id)
                                        writeFrame(": keepalive\n\n")
                                        continue
                                    }
                                    val message = received.getOrNull() ?: break
                                    message.failure?.let { failure = it }
                                    message.event?.let { writeStreamEvent(it) }
                                }
                                if (terminalDelivered) {
                                    // The finish chunk is followed immediately by the usage chunk
                                    // (choices: []) from the same terminal frame. Drain whatever
                                    // the producer already queued, with a short grace for it to
                                    // finish, instead of waiting for a hanging upstream to close.
                                    withTimeoutOrNull(150) {
                                        while (true) {
                                            val message = messages.receiveCatching().getOrNull() ?: break
                                            message.event?.let { writeStreamEvent(it) }
                                        }
                                    }
                                }
                            }
                            disarmDisconnect()
                            ensureLive(id)
                            val error = failure
                            if (error != null) {
                                write(OutputEvent(clientError(protocol, error)))
                            } else if (first != null || committedEarly) {
                                conversion.finish { writeStreamEvent(it) }
                                if (committedEarly && !any) {
                                    val emptyError = GatewayFailure(502, "上游响应为空。")
                                    failure = emptyError
                                    write(OutputEvent(clientError(protocol, emptyError)))
                                }
                            } else {
                                for (event in immediateFinish) writeStreamEvent(event)
                            }
                            if (delivery == Delivery.JSON_ARRAY) {
                                framing("]")
                                if (error == null) terminalDelivered = true
                            } else if (protocol == ApiProtocol.OPENAI) {
                                framing("data: [DONE]\n\n")
                                trace.event("收尾已发送", "data: [DONE]")
                            }
                        }
                    }
                } finally {
                    producer.cancel()
                    messages.cancel()
                    withContext(NonCancellable) { producer.cancelAndJoin() }
                }
            }
        } catch (error: ClientDisconnected) {
            if (!terminalDelivered || failure != null || !isLive(id)) throw error
        } catch (cancelled: CancellationException) {
            if (!terminalDelivered || failure != null || !isLive(id)) throw cancelled
        }
        if (!isLive(id)) throw CancellationException("本地服务已停止。")
        if (!terminalDelivered) currentCoroutineContext().ensureActive()
        if (failure == null) conversion.commitSignatures()
        return (failure?.status ?: 200) to failure?.message
    }

    private fun isLive(id: Long): Boolean = id == generation && status.value != GatewayPhase.STOPPED

    private fun OutputEvent.isTerminal(protocol: ApiProtocol): Boolean = when (protocol) {
        ApiProtocol.GEMINI -> !body["candidates"][0]["finishReason"].text.isNullOrBlank() ||
            !body["promptFeedback"]["blockReason"].text.isNullOrBlank()
        else -> !body["choices"][0]["finish_reason"].text.isNullOrBlank()
    }

    private suspend fun ensureLive(id: Long) {
        currentCoroutineContext().ensureActive()
        if (id != generation) throw CancellationException("本地服务已停止。")
    }

    private suspend fun writingResponse(write: suspend () -> Unit) {
        try { write() } catch (error: IOException) {
            if (error is ClientDisconnected) throw error
            throw ClientDisconnected(error)
        }
    }

    private suspend fun ByteWriteChannel.writeFrame(frame: String) = writeWithDeadline {
        // Bound each write so CIO can apply backpressure before the entire response is queued.
        var start = 0
        while (start < frame.length) {
            var end = minOf(frame.length, start + RESPONSE_WRITE_SLICE)
            if (end < frame.length && frame[end - 1].isHighSurrogate() && frame[end].isLowSurrogate()) end--
            writeStringUtf8(frame.substring(start, end))
            flush()
            closedCause?.let { throw ClientDisconnected(it) }
            start = end
        }
    }

    private suspend fun ByteWriteChannel.writeWithDeadline(write: suspend ByteWriteChannel.() -> Unit) {
        try {
            withTimeout(30_000) { write() }
        } catch (error: TimeoutCancellationException) {
            throw ClientDisconnected(error)
        } catch (error: IOException) {
            if (error is ClientDisconnected) throw error
            throw ClientDisconnected(error)
        }
    }

    private fun validateRequestHeaders(call: ApplicationCall): Long? {
        val headers = call.request.headers
        var bytes = 2
        for ((name, values) in headers.entries()) {
            val fieldBytes = name.toByteArray().size + 4
            for (value in values) {
                bytes += fieldBytes + value.toByteArray().size
                if (bytes > REQUEST_HEADER_LIMIT) throw GatewayFailure(431, "Request headers exceed 64 KiB")
            }
        }
        if (headers.getAll(HttpHeaders.Host).orEmpty().size != 1) throw GatewayFailure(400, "Expected one Host header")
        if (headers.getAll(HttpHeaders.Origin).orEmpty().size > 1) throw GatewayFailure(400, "Multiple Origin headers are not allowed")
        val lengths = headers.getAll(HttpHeaders.ContentLength).orEmpty()
        val encodings = headers.getAll(HttpHeaders.TransferEncoding).orEmpty()
        if (lengths.size > 1 || encodings.size > 1 || lengths.isNotEmpty() && encodings.isNotEmpty()) {
            throw GatewayFailure(400, "Ambiguous request body framing")
        }
        if (encodings.any { !it.equals("chunked", true) }) throw GatewayFailure(400, "Unsupported Transfer-Encoding")
        val length = lengths.singleOrNull()?.let { raw ->
            if (raw.isEmpty() || raw.any { it !in '0'..'9' }) throw GatewayFailure(400, "Invalid Content-Length")
            raw.toLongOrNull() ?: throw GatewayFailure(400, "Invalid Content-Length")
        }
        if (length != null && length > REQUEST_BODY_LIMIT) throw GatewayFailure(413, "Request body exceeds 32 MB")
        val expectations = headers.getAll(HttpHeaders.Expect).orEmpty()
        if (expectations.size > 1 || expectations.any { !it.equals("100-continue", true) }) {
            throw GatewayFailure(417, "Unsupported Expect header")
        }
        return length
    }

    private class RequestBody : ByteArrayOutputStream() {
        fun open() = ByteArrayInputStream(buf, 0, count)
        fun exceedsNestingDepth(maxDepth: Int = MAX_JSON_NESTING_DEPTH): Boolean =
            exceedsJsonNestingDepth(buf, count, maxDepth)
    }

    private suspend fun readRequest(call: ApplicationCall, length: Long?, captureId: String?): JsonObject {
        val body = readBody(call, length)
        if (captureId != null) {
            try {
                body.open().use { captures.stageRequest(captureId, it) }
            } catch (error: IOException) {
                logs.log("Capture", "原始请求保存失败（${error.javaClass.simpleName}）", LogLevel.WARN)
            }
        }
        if (body.exceedsNestingDepth()) {
            throw GatewayFailure(400, "JSON nesting depth exceeds limit")
        }
        return try {
            val decoded = body.open().use { gatewayJson.decodeFromStream<JsonObject>(it) }
            sanitizeJsonLoneSurrogates(decoded) as JsonObject
        } catch (_: IllegalArgumentException) {
            throw GatewayFailure(400, "Request body must be a JSON object")
        }
    }

    private suspend fun readBody(call: ApplicationCall, length: Long?): RequestBody {
        return try {
            withTimeout(30_000) {
                val channel = call.receiveChannel()
                val result = RequestBody()
                val bytes = ByteArray(65536)
                while (true) {
                    val read = channel.readAvailable(bytes, 0, bytes.size)
                    if (read < 0) break
                    if (read > REQUEST_BODY_LIMIT - result.size()) throw GatewayFailure(413, "Request body exceeds 32 MB")
                    if (read > 0) result.write(bytes, 0, read)
                }
                if (length != null && length != result.size().toLong()) throw GatewayFailure(400, "Incomplete request body")
                result
            }
        } catch (_: TimeoutCancellationException) {
            throw GatewayFailure(408, "Request read timed out")
        } catch (error: IOException) {
            throw ClientDisconnected(error)
        }
    }

    private suspend fun captureControl(port: Int, method: String, path: String, protocol: ApiProtocol, status: Int, json: JsonElement) {
        if (!state.snapshot.config.saveCaptures || boundPort != port) return
        val response = capturedJson(json)
        captures.save(CapturedTraffic(CaptureSummary(UUID.randomUUID().toString(), category = CaptureCategory.CONTROL,
            method = method, clientPath = path, protocolKind = protocol.label, httpStatus = status), clientRawResponse = response, clientMergedResponse = response))
    }

    private fun validKey(call: ApplicationCall, queryKey: String?, config: GatewayConfig): Boolean {
        val expected = LocalApiKey.normalize(config.apiKey)
        if (expected.isEmpty()) {
            return !config.allowLan &&
                !config.cloudflareTunnelEnabled &&
                isLoopbackIpAddress(call.request.local.localAddress) &&
                isLoopbackIpAddress(call.request.local.remoteAddress) &&
                !isFromLocalTunnel(call)
        }
        val headers = call.request.headers
        val bearer = headers.getAll(HttpHeaders.Authorization).orEmpty().mapNotNull { header ->
            header.takeIf { it.startsWith("Bearer ", true) }?.substring(7)
        }
        val candidates = bearer + headers.getAll("x-api-key").orEmpty() + headers.getAll("x-goog-api-key").orEmpty()
        return candidates.any { LocalApiKey.matches(expected, it) } || LocalApiKey.matches(expected, queryKey)
    }

    private fun isFromLocalTunnel(call: ApplicationCall): Boolean {
        if (!isLoopbackIpAddress(call.request.local.remoteAddress)) return false
        val provided = call.request.headers[TUNNEL_ORIGIN_HEADER]?.trim() ?: return false
        return java.security.MessageDigest.isEqual(
            tunnelOriginToken.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8),
        )
    }

    private fun diagnosticField(value: String, limit: Int): String = DiagnosticRedaction.sanitize(value.takeUtf16Safe(limit * 2))
        .filterNot(Char::isISOControl).takeUtf16Safe(limit)

    private fun localOrigin(
        call: ApplicationCall,
        port: Int,
        allowLan: Boolean,
        allowIpv6Loopback: Boolean,
        hasApiKey: Boolean,
    ): String? {
        val localIp = call.request.local.localAddress
        val remoteIp = call.request.local.remoteAddress
        val localV6 = parseIPv6Address(localIp)
        val remoteV6 = parseIPv6Address(remoteIp)
        if (localV6 != null || remoteV6 != null) {
            if (!allowIpv6Loopback) throw GatewayFailure(403, "IPv6 access is disabled")
            if ((localV6 != null && !localV6.isLoopbackAddress) || (remoteV6 != null && !remoteV6.isLoopbackAddress)) {
                throw GatewayFailure(403, "Only IPv6 loopback is allowed")
            }
        }
        if (!allowLan && (!isLoopbackIpAddress(localIp) || !isLoopbackIpAddress(remoteIp))) {
            throw GatewayFailure(403, "Only loopback connections are allowed")
        }
        val host = call.request.headers[HttpHeaders.Host]?.lowercase() ?: throw GatewayFailure(400, "Missing Host header")
        if (!isAllowedLocalHost(host, port, allowLan, allowIpv6Loopback)) {
            throw GatewayFailure(403, if (allowLan) "Host is not allowed" else "Only loopback hosts are allowed")
        }
        val origin = call.request.headers[HttpHeaders.Origin]
        val site = call.request.headers["sec-fetch-site"]?.lowercase()
        if (origin == null && site !in setOf("same-site", "cross-site")) return null
        val expectedHost = if (port == 80) host.removeSuffix(":80") else host
        if (origin.equals("http://$expectedHost", true)) return null
        if (!hasApiKey) throw GatewayFailure(403, "Cross-origin request denied")
        if (origin == "null") return "null"
        val uri = origin?.let { runCatching { URI(it) }.getOrNull() }
        if (uri?.scheme !in setOf("http", "https") || uri?.host.isNullOrBlank() || uri?.userInfo != null ||
            !uri?.path.isNullOrEmpty() || uri?.query != null || uri?.fragment != null) throw GatewayFailure(403, "Cross-origin request denied")
        return origin
    }

    private suspend fun ApplicationCall.json(value: JsonElement, status: Int = 200) {
        writingResponse {
            respondBytesWriter(ContentType.Application.Json, HttpStatusCode.fromValue(status)) {
                writeWithDeadline {
                    runInterruptible(Dispatchers.IO) {
                        val output = toOutputStream().writer().buffered(RESPONSE_WRITE_SLICE)
                        writeCaptureJson(value, output::write)
                        output.flush()
                    }
                }
            }
        }
    }
}

private fun Throwable.isBindException(): Boolean = generateSequence(this) { it.cause }.take(8).any { it is BindException }

internal object GatewayRoutePath {
    private val geminiTarget = Regex("^/v1(?:beta)?/models/([^/:]+):(generateContent|streamGenerateContent)$")

    fun parseGeminiAction(path: String): MatchResult? = geminiTarget.matchEntire(path)

    fun canonical(rawPath: String, compatible: Boolean): String {
        if (!compatible || !rawPath.startsWith("/")) return rawPath
        val collapsed = collapseSlashes(rawPath)
        if (collapsed.endsWith("/models")) {
            return if (isGeminiModelListPath(collapsed)) "/v1beta/models" else "/v1/models"
        }
        if (collapsed.endsWith("/chat/completions")) return "/v1/chat/completions"
        rewriteGeminiAction(collapsed)?.let { return it }
        return collapsed
    }

    private fun isGeminiModelListPath(collapsed: String): Boolean {
        val segments = collapsed.split('/')
        for (i in segments.lastIndex - 1 downTo 1) {
            when (segments[i]) {
                "v1beta" -> return true
                "v1" -> return false
            }
        }
        return false
    }

    private fun collapseSlashes(path: String): String {
        val out = StringBuilder(path.length)
        var previousSlash = false
        for (ch in path) {
            if (ch == '/') {
                if (!previousSlash) out.append('/')
                previousSlash = true
            } else {
                out.append(ch)
                previousSlash = false
            }
        }
        if (out.length > 1 && out[out.length - 1] == '/') {
            out.setLength(out.length - 1)
        }
        return out.toString()
    }

    private fun rewriteGeminiAction(collapsed: String): String? {
        val action = when {
            collapsed.endsWith(":streamGenerateContent") -> "streamGenerateContent"
            collapsed.endsWith(":generateContent") -> "generateContent"
            else -> return null
        }
        val lastSlash = collapsed.lastIndexOf('/')
        if (lastSlash < 0) return null
        val tail = collapsed.substring(lastSlash + 1)
        val model = tail.substring(0, tail.length - action.length - 1)
        if (model.isEmpty() || ':' in model) return null
        val prefix = collapsed.substring(0, lastSlash)
        return when {
            prefix.endsWith("/v1beta/models") -> "/v1beta/models/$model:$action"
            prefix.endsWith("/v1/models") -> "/v1/models/$model:$action"
            prefix.endsWith("/models") -> "/v1beta/models/$model:$action"
            else -> null
        }
    }
}

private fun parseIPv6Address(raw: String): Inet6Address? {
    val trimmed = raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
    if (':' !in trimmed || !trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
        return null
    }
    return runCatching { InetAddress.getByName(trimmed) as? Inet6Address }.getOrNull()
}

internal fun isLoopbackIpAddress(raw: String): Boolean {
    val trimmed = raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
    if (trimmed.isEmpty()) return false
    if (':' in trimmed) {
        if (!trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
        return runCatching { InetAddress.getByName(trimmed).isLoopbackAddress }.getOrDefault(false)
    }
    val parts = trimmed.split('.')
    if (parts.size != 4) return false
    for (i in 0..3) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || (part.length > 1 && part[0] == '0')) return false
        if (!part.all { it in '0'..'9' }) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..255) return false
        if (i == 0 && value != 127) return false
    }
    return true
}

internal fun isAllowedLocalHost(host: String, port: Int, allowLan: Boolean, allowIpv6Loopback: Boolean = true): Boolean {
    val portSuffix = ":$port"
    val hostname = when {
        host.endsWith(portSuffix) -> host.removeSuffix(portSuffix)
        port == 80 -> host
        else -> return false
    }
    if (hostname == "localhost" || hostname == "127.0.0.1") return true
    if (hostname == "[::1]") return allowIpv6Loopback
    return allowLan && isPrivateLanIPv4(hostname)
}

fun isPrivateLanIPv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = IntArray(4)
    for (i in 0..3) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || (part.length > 1 && part[0] == '0')) return false
        if (!part.all { it in '0'..'9' }) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..255) return false
        octets[i] = value
    }
    val a = octets[0]
    val b = octets[1]
    return a == 10 ||
        (a == 172 && b in 16..31) ||
        (a == 192 && b == 168) ||
        (a == 169 && b == 254) ||
        (a == 100 && b in 64..127)
}

fun preferredLanIPv4(): String? = runCatching {
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
    val candidates = mutableListOf<Triple<Int, String, String>>()
    while (interfaces.hasMoreElements()) {
        val iface = interfaces.nextElement()
        val name = iface.name?.lowercase() ?: continue
        if (!iface.isUp || iface.isLoopback) continue
        if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") ||
            name.startsWith("wwan") || name.startsWith("dummy")) continue
        val priority = when {
            name.startsWith("wlan") -> 0
            name.startsWith("swlan") || name.startsWith("ap") -> 1
            name.startsWith("eth") || name.startsWith("rndis") || name.startsWith("usb") -> 2
            else -> 3
        }
        val addresses = iface.inetAddresses
        while (addresses.hasMoreElements()) {
            val addr = addresses.nextElement()
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                val ip = addr.hostAddress ?: continue
                if (isPrivateLanIPv4(ip)) candidates.add(Triple(priority, name, ip))
            }
        }
    }
    candidates.minWithOrNull(compareBy<Triple<Int, String, String>>({ it.first }, { it.second }, { it.third }))?.third
}.getOrNull()
