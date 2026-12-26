package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieJar
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.AccountTier
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.InvocationStore
import com.gggateway.gateway.LocalGateway
import com.gggateway.gateway.ModelQuotaStore
import com.gggateway.gateway.Playground
import com.gggateway.gateway.PlaygroundClient
import com.gggateway.gateway.RawTrafficStore
import com.gggateway.gateway.RobinAuthSession
import com.gggateway.gateway.RobinClient
import com.gggateway.gateway.RobinIdentity
import com.gggateway.gateway.RobinOAuth
import com.gggateway.gateway.RuntimeLogStore
import com.gggateway.gateway.SessionMaterial
import com.gggateway.gateway.VertexClient
import com.gggateway.gateway.GeminiApiClient
import com.gggateway.gateway.GeminiApiKey
import com.gggateway.gateway.GatewayPreferences
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.VertexKey
import com.gggateway.gateway.VertexKeyLabels
import com.gggateway.gateway.GeminiApiKeyLabels
import com.gggateway.gateway.StreamPower
import com.gggateway.gateway.WaaCookieBridge
import com.gggateway.gateway.WaaNetworkClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.Executors

/**
 * 桌面端运行时：承载纯 JVM 的 gateway 引擎（与 Android 版同源），提供本地设置持久化、
 * 渠道客户端装配、本地服务启停与 Robin OAuth 浏览器授权。
 */
internal class DesktopRuntime(private val paths: DesktopPaths = DesktopPaths) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    private fun loadInitial(): GatewayPreferences {
        val file = paths.settingsFile
        val loaded = if (file.isFile) runCatching {
            json.decodeFromString(GatewayPreferences.serializer(), file.readText())
        }.getOrNull() else null
        val base = loaded ?: GatewayPreferences()
        return base.copy(config = base.config.normalized())
    }

    private suspend fun savePreferences(preferences: GatewayPreferences) = withContext(Dispatchers.IO) {
        ensureFileDir(paths.settingsFile)
        val tmp = File(paths.settingsFile.parentFile, "settings.json.tmp")
        tmp.writeText(json.encodeToString(GatewayPreferences.serializer(), preferences))
        if (!tmp.renameTo(paths.settingsFile)) {
            paths.settingsFile.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun ensureFileDir(file: File) {
        file.parentFile?.mkdirs()
    }

    val state = GatewayState(loadInitial(), ::savePreferences)
    private val config = { state.snapshot.config }

    val logs = RuntimeLogStore(paths.logsDir, config, scope)
    val invocations = InvocationStore(paths.invocationsDir, config)
    val captures = RawTrafficStore(paths.capturesDir, config)
    val quotas = ModelQuotaStore(paths.quotaFile)

    val chromium = DesktopChromium(File(paths.root, "chromium"))
    val signer = DesktopAccountSigner(state, logs, chromium, paths)
    val playground = PlaygroundClient(state, signer, logs, captures)
    val vertex = VertexClient(state, logs)
    val robin = RobinClient(state, logs)
    val geminiApi = GeminiApiClient(state, logs)

    val gateway = LocalGateway(
        state = state,
        upstream = playground,
        invocations = invocations,
        logs = logs,
        captures = captures,
        streamPower = StreamPower { AutoCloseable { } },
        vertex = vertex,
        robin = robin,
        geminiApi = geminiApi,
    )

    val gatewayError = MutableStateFlow<String?>(null)
    val gatewayBusy = MutableStateFlow(false)

    val proxy = DesktopProxyManager(scope, paths)

    init {
        scope.launch {
            runCatching { captures.load() }
            runCatching { invocations.prune() }
            runCatching { logs.prune() }
            logs.log("Desktop", "桌面端已启动，数据目录：${paths.root.absolutePath}")
        }
    }

    /** 启动本地网关（幂等：已在运行或启动中时直接返回）。 */
    fun startGateway() {
        if (gatewayBusy.value) return
        gatewayBusy.value = true
        gatewayError.value = null
        scope.launch {
            try {
                gateway.start()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                gatewayError.value = error.message ?: error.javaClass.simpleName
                logs.log("HTTP", "本地服务启动失败：${gatewayError.value}", com.gggateway.gateway.LogLevel.ERROR)
            } finally {
                gatewayBusy.value = false
            }
        }
    }

    fun stopGateway() {
        if (gatewayBusy.value) return
        gatewayBusy.value = true
        scope.launch {
            try {
                gateway.stop()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                gatewayError.value = error.message ?: error.javaClass.simpleName
            } finally {
                gatewayBusy.value = false
            }
        }
    }

    suspend fun updateConfig(change: (com.gggateway.gateway.GatewayConfig) -> com.gggateway.gateway.GatewayConfig) {
        state.update { it.copy(config = change(it.config).normalized()) }
    }

    suspend fun addGeminiKey(raw: String, label: String = ""): String {
        val key = raw.trim()
        require(key.isNotEmpty()) { "请输入 Gemini API Key（AIza 开头）" }
        val current = state.snapshot.geminiApiKeys
        require(current.none { it.key == key }) { "这个 Key 已经添加过了" }
        val name = label.trim().ifEmpty { GeminiApiKeyLabels.next(current) }
        state.update {
            it.copy(geminiApiKeys = it.geminiApiKeys + GeminiApiKey(key = key, label = name, addedAt = System.currentTimeMillis(), source = "manual"))
        }
        logs.log("GeminiAPI", "已添加密钥：$name")
        return name
    }

    suspend fun removeGeminiKey(id: String) {
        state.update { current -> current.copy(geminiApiKeys = current.geminiApiKeys.filterNot { it.id == id }) }
    }

    suspend fun addVertexKey(raw: String, label: String = ""): String {
        val key = raw.trim()
        require(key.isNotEmpty()) { "请输入 Vertex Express API Key（AQ. 开头）" }
        val current = state.snapshot.vertexKeys
        require(current.none { it.key == key }) { "这个 Key 已经添加过了" }
        val name = label.trim().ifEmpty { VertexKeyLabels.next(current) }
        state.update {
            it.copy(vertexKeys = it.vertexKeys + VertexKey(key = key, label = name, addedAt = System.currentTimeMillis()))
        }
        logs.log("Vertex", "已添加密钥：$name")
        return name
    }

    suspend fun removeVertexKey(id: String) {
        state.update { current -> current.copy(vertexKeys = current.vertexKeys.filterNot { it.id == id }) }
    }

    suspend fun refreshVertexAll() {
        runCatching { vertex.keyStatuses() }
    }

    // ---------------- Robin OAuth（本机回环 + 系统浏览器） ----------------

    val robinAuthUrl = MutableStateFlow<String?>(null)
    val robinAuthMessage = MutableStateFlow<String?>(null)
    val robinAuthRunning = MutableStateFlow(false)
    private var robinSession: RobinAuthSession? = null
    private var robinServer: HttpServer? = null

    fun beginRobinAuth() {
        cancelRobinAuth()
        val session = RobinOAuth.begin(RobinOAuth.REDIRECT_PORT)
        robinSession = session
        robinAuthUrl.value = session.authUrl
        robinAuthMessage.value = "请在浏览器中完成 Google 授权（授权后本页会自动继续）…"
        robinAuthRunning.value = true
        try {
            val server = HttpServer.create(InetSocketAddress(RobinOAuth.REDIRECT_HOST, session.port), 0)
            server.createContext("/") { exchange ->
                val uri = exchange.requestURI
                val raw = "http://127.0.0.1:${session.port}${uri.rawPath}?${uri.rawQuery.orEmpty()}"
                val html = """
                    <!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><title>汇星桥 · Google 授权</title>
                    <style>body{font-family:system-ui,sans-serif;background:#16131f;color:#eee;display:flex;align-items:center;justify-content:center;height:100vh;margin:0}
                    .card{background:#231f33;padding:32px 40px;border-radius:16px;text-align:center;max-width:480px}
                    h3{margin:0 0 8px}p{color:#bbb;margin:0}</style></head>
                    <body><div class="card"><h3>汇星桥 · Google 授权</h3><p>授权信息已收到，可以关闭此页面并返回桌面应用。</p></div></body></html>
                """.trimIndent()
                val bytes = html.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                robinServer = null
                runCatching { server.stop(0) }
                scope.launch { completeRobinAuth(session, raw) }
            }
            server.executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "hxq-robin-oauth").apply { isDaemon = true } }
            server.start()
            robinServer = server
            runCatching {
                if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop().browse(URI(session.authUrl))
            }.onFailure {
                robinAuthMessage.value = "未能自动打开浏览器，请复制授权链接到浏览器中打开。"
            }
        } catch (error: Exception) {
            robinAuthMessage.value = "无法启动本地授权回调服务：${error.message ?: error.javaClass.simpleName}"
            robinAuthRunning.value = false
            robinAuthUrl.value = null
            robinSession = null
        }
    }

    fun cancelRobinAuth() {
        runCatching { robinServer?.stop(0) }
        robinServer = null
        robinAuthRunning.value = false
        robinAuthUrl.value = null
        if (robinSession != null) robinAuthMessage.value = "已取消授权"
        robinSession = null
    }

    private suspend fun completeRobinAuth(session: RobinAuthSession, callbackUrl: String) {
        try {
            val tokens = RobinOAuth.complete(session, callbackUrl)
            val identity = runCatching { RobinOAuth.identity(tokens.accessToken) }.getOrElse {
                RobinIdentity(
                    email = callbackUrl.substringAfter("authuser=", "").substringBefore('&'),
                    subject = "",
                    name = "",
                )
            }
            val account = robin.saveAccount(tokens, identity)
            robinAuthMessage.value = "授权成功：${account.displayLabel}${if (account.tier.isNotBlank()) "（档位 ${account.tier}）" else ""}"
            logs.log("Robin", "已授权账号：${account.displayLabel}")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            robinAuthMessage.value = "授权失败：${error.message ?: error.javaClass.simpleName}"
            logs.log("Robin", "授权失败：${error.message}", com.gggateway.gateway.LogLevel.WARN)
        } finally {
            robinAuthRunning.value = false
            robinAuthUrl.value = null
            robinSession = null
            afterRobinAccountsChanged()
        }
    }

    suspend fun refreshRobinAccount(id: String) {
        val result = robin.refresh(id)
        robinAuthMessage.value = result.message
    }

    suspend fun removeRobinAccount(id: String) {
        state.update { current -> current.copy(robinAccounts = current.robinAccounts.filterNot { it.id == id }) }
        afterRobinAccountsChanged()
    }

    suspend fun setRobinEnabled(id: String, enabled: Boolean) {
        state.update { current ->
            current.copy(robinAccounts = current.robinAccounts.map { if (it.id == id) it.copy(enabled = enabled) else it })
        }
        afterRobinAccountsChanged()
    }

    /** 账号变更后若网关正在运行，按新目录重启，让新渠道模型立即生效。 */
    private fun afterRobinAccountsChanged() {
        if (gateway.phase.value == com.gggateway.gateway.GatewayPhase.RUNNING && !gatewayBusy.value) {
            gatewayBusy.value = true
            scope.launch {
                try {
                    gateway.stop()
                    gateway.start()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    gatewayError.value = error.message ?: error.javaClass.simpleName
                } finally {
                    gatewayBusy.value = false
                }
            }
        }
    }

    // ---------------- Playground（pg-）账号：内嵌 Chromium 登录 ----------------

    val playgroundMessage = MutableStateFlow<String?>(null)
    val playgroundBusy = MutableStateFlow(false)

    /** 内嵌浏览器完成 Google 登录后，导出 Cookie 并创建/更新 AI Studio 账号。 */
    suspend fun savePlaygroundLogin(cookies: List<CookieSeed>, labelHint: String = ""): Account {
        require(cookies.isNotEmpty()) { "未读取到浏览器 Cookie，请先在页面完成 Google 登录。" }
        var cookieState = cookies
        val bridge = object : WaaCookieBridge {
            override suspend fun cookiesFor(url: String): String = AccountCookieJar.header(cookieState, url)

            override suspend fun acceptSetCookies(url: String, headers: List<String>) {
                cookieState = AccountCookieJar.accept(cookieState, url, headers)
            }
        }
        val userAgent = chromium.chromiumUserAgent()
        val probe = SessionMaterial(
            upstreamCookies = AccountCookieJar.header(cookieState, "${Playground.RPC}/GenerateContent"),
            studioCookies = AccountCookieJar.header(cookieState, Playground.ORIGIN),
            authUser = 0,
            userAgent = userAgent,
            apiKey = "",
        )
        if (!probe.hasLogin) {
            error("未检测到 Google 登录态：请确认已在页面登录 AI Studio（看到账号头像/对话输入页）后再点「完成登录」。")
        }
        val pageMeta = runCatching { WaaNetworkClient().fetchPageMetadata(0, userAgent, bridge) }.getOrNull()
        val email = pageMeta?.email.orEmpty()
        val authUser = pageMeta?.authUser ?: 0
        val existing = if (email.isNotBlank()) {
            state.snapshot.accounts.firstOrNull { it.cookieSource == AccountCookieSource.JAR && it.email.equals(email, ignoreCase = true) }
        } else null
        val account: Account
        if (existing != null) {
            val label = labelHint.trim().ifEmpty { existing.label }
            state.updateAccount(existing.id, null) { current ->
                current.copy(
                    label = label,
                    cookieSource = AccountCookieSource.JAR,
                    storedCookies = cookieState,
                    email = email.ifBlank { current.email },
                    authUser = authUser,
                    signedIn = true,
                    loginRequired = false,
                    verification = null,
                    enabled = true,
                    tier = AccountTier.UNKNOWN,
                    cooldowns = emptyMap(),
                    revision = java.util.UUID.randomUUID().toString(),
                )
            }
            account = state.account(existing.id) ?: existing
        } else {
            val id = java.util.UUID.randomUUID().toString()
            val label = labelHint.trim().ifEmpty {
                "AI Studio ${state.snapshot.accounts.count { it.cookieSource == AccountCookieSource.JAR } + 1}"
            }
            account = Account(
                id = id,
                label = label,
                profileId = id,
                enabled = true,
                signedIn = true,
                email = email,
                authUser = authUser,
                cookieSource = AccountCookieSource.JAR,
                storedCookies = cookieState,
            )
            state.update { it.copy(accounts = it.accounts + account) }
        }
        signer.forget(account.id)
        val message = "已保存 Playground 账号：${account.label}" + if (email.isNotBlank()) "（$email）" else ""
        playgroundMessage.value = message
        logs.log("Playground", message)
        return account
    }

    suspend fun removePlaygroundAccount(id: String) {
        val target = state.snapshot.accounts.firstOrNull { it.id == id }
        state.update { current -> current.copy(accounts = current.accounts.filterNot { it.id == id }) }
        signer.forget(id)
        playgroundMessage.value = "已删除 Playground 账号${target?.let { "：${it.label}" } ?: ""}"
    }

    suspend fun setPlaygroundAccountEnabled(id: String, enabled: Boolean) {
        state.updateAccount(id, null) { it.copy(enabled = enabled) }
    }

    suspend fun refreshPlaygroundAccount(id: String): String {
        playground.refresh(id)
        val latest = state.account(id)
        val message = "已刷新 Playground 账号：${latest?.label ?: id}"
        playgroundMessage.value = message
        return message
    }

    fun shutdown() {
        cancelRobinAuth()
        runCatching { signer.shutdown() }
        runCatching { chromium.dispose() }
        runCatching { proxy.shutdown() }
        runCatching {
            kotlinx.coroutines.runBlocking(NonCancellable) { runCatching { gateway.stop() } }
        }
        scope.cancel()
    }
}
