package com.gggateway.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gggateway.gateway.ExpressAcquireResult
import com.gggateway.gateway.ExpressProject
import com.gggateway.gateway.ExpressRegionCheck
import com.gggateway.gateway.VertexExpressAuto
import com.gggateway.gateway.VertexExpressAutoClient
import com.gggateway.gateway.VertexExpressAutoException
import com.gggateway.gateway.VertexKey
import com.gggateway.gateway.VertexKeyLabels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal HTTP server on 127.0.0.1 used as the OAuth redirect target (`http://127.0.0.1:<port>/`).
 * Google blocks OAuth inside embedded WebViews, so the authorization page is opened in the system
 * browser and the browser redirects back here with `?code=...&state=...`.
 */
internal class LoopbackOAuthServer(private val expectedState: String, private val packageName: String) {
    private class Outcome(val code: String?, val error: String?)

    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val closed = AtomicBoolean(false)
    private val result = CompletableDeferred<String>()
    val redirectUri: String = "http://127.0.0.1:${socket.localPort}/"

    private val thread = Thread(::runLoop, "vertex-oauth-callback").apply {
        isDaemon = true
        start()
    }

    suspend fun awaitCode(): String = result.await()

    /**
     * Feeds a redirect URL intercepted by the built-in OAuth WebView (or pasted manually) into the
     * same state check used by the loopback HTTP callback. Returns false when the URL is not a
     * callback for this server.
     */
    fun submitCallback(rawUrl: String): Boolean {
        if (closed.get()) return false
        val uri = runCatching { Uri.parse(rawUrl.trim()) }.getOrNull() ?: return false
        if (uri.path != "/") return false
        val state = uri.getQueryParameter("state")
        val code = uri.getQueryParameter("code")
        val error = uri.getQueryParameter("error")
        val description = uri.getQueryParameter("error_description") ?: "Google 未返回授权码。"
        if (state == null || !MessageDigest.isEqual(state.toByteArray(Charsets.UTF_8), expectedState.toByteArray(Charsets.UTF_8))) {
            result.completeExceptionally(VertexExpressAutoException("授权状态校验失败，请重试。"))
            return true
        }
        return when {
            !code.isNullOrEmpty() -> {
                result.complete(code)
                true
            }
            !error.isNullOrEmpty() -> {
                result.completeExceptionally(VertexExpressAutoException("授权失败：$description"))
                true
            }
            else -> {
                result.completeExceptionally(VertexExpressAutoException("回调中没有授权码，请重试。"))
                true
            }
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { socket.close() }
            result.cancel()
        }
    }

    private fun runLoop() {
        try {
            while (!closed.get()) {
                val connection = try {
                    socket.accept()
                } catch (_: Exception) {
                    if (closed.get()) return else continue
                }
                val outcome = runCatching { connection.use { handle(it) } }.getOrNull() ?: continue
                if (outcome.code != null) {
                    result.complete(outcome.code)
                    return
                }
                if (outcome.error != null) {
                    result.completeExceptionally(VertexExpressAutoException(outcome.error))
                    return
                }
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun handle(connection: java.net.Socket): Outcome? {
        connection.soTimeout = 5000
        val reader = BufferedReader(InputStreamReader(connection.getInputStream(), Charsets.UTF_8))
        val requestLine = reader.readLine() ?: return null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }
        val target = requestLine.split(' ').getOrNull(1) ?: return null
        val uri = runCatching { Uri.parse("http://127.0.0.1$target") }.getOrNull() ?: return null
        if (uri.path != "/") {
            respond(connection, 404, page("未找到", "<p>此地址无效。</p>", autoReturn = false))
            return null
        }
        val state = uri.getQueryParameter("state")
        val code = uri.getQueryParameter("code")
        val error = uri.getQueryParameter("error")
        val description = uri.getQueryParameter("error_description") ?: "Google 未返回授权码。"
        if (state == null || !MessageDigest.isEqual(state.toByteArray(Charsets.UTF_8), expectedState.toByteArray(Charsets.UTF_8))) {
            respond(connection, 400, page("授权失败", "<p>授权状态校验失败，请返回 App 重试。</p>", autoReturn = false))
            return Outcome(null, "授权状态校验失败，请重试。")
        }
        return when {
            !code.isNullOrEmpty() -> {
                respond(connection, 200, page("授权成功", "<p>授权已完成，正在返回汇星桥…</p>", autoReturn = true))
                Outcome(code, null)
            }
            !error.isNullOrEmpty() -> {
                respond(connection, 400, page("授权失败", "<p>${escapeHtml(description)}</p>", autoReturn = false))
                Outcome(null, "授权失败：$description")
            }
            else -> {
                respond(connection, 400, page("授权失败", "<p>回调中没有授权码，请返回 App 重试。</p>", autoReturn = false))
                Outcome(null, "回调中没有授权码，请重试。")
            }
        }
    }

    private fun respond(connection: java.net.Socket, status: Int, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val reason = if (status == 200) "OK" else "Bad Request"
        val headers = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            val out = connection.getOutputStream()
            out.write(headers.toByteArray(Charsets.US_ASCII))
            out.write(body)
            out.flush()
        }
    }

    private fun page(title: String, body: String, autoReturn: Boolean): String {
        val intentUrl = "intent:#Intent;package=$packageName;action=android.intent.action.MAIN;" +
            "category=android.intent.category.LAUNCHER;end"
        val link = "<p><a href=\"$intentUrl\" style=\"display:inline-block;padding:12px 22px;border-radius:10px;" +
            "background:#1a73e8;color:#ffffff;text-decoration:none\">返回汇星桥</a></p>"
        val script = if (autoReturn) {
            "<script>setTimeout(function(){window.location.href='$intentUrl';},500);</script>"
        } else ""
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>$title</title></head>" +
            "<body style=\"font-family:sans-serif;padding:32px 20px;text-align:center;line-height:1.6\">" +
            "<h1 style=\"font-size:22px\">$title</h1>$body$link$script</body></html>"
    }

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}

internal enum class AutoStage { IDLE, WAITING_BROWSER, EXCHANGING, CHECKING, SAVING, DONE, FAILED }

internal data class AutoOutcome(
    val project: ExpressProject,
    val reused: Boolean,
    val region: String,
    val added: Boolean,
    val keyLabel: String,
    val email: String = "",
)

/**
 * Drives the fully automatic Vertex Express key flow from the app: OAuth via the system browser +
 * loopback callback, token exchange, project reuse/sign-up, and adding the extracted key to the pool.
 * Every step after the browser consent is automatic and retries are offered without re-authorizing.
 */
internal class VertexAutoController(private val runtime: BridgeRuntime, private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val client = VertexExpressAutoClient()
    private var server: LoopbackOAuthServer? = null
    private var job: Job? = null
    private var accessToken: String? = null
    private var accountEmail: String = ""

    var stage by mutableStateOf(AutoStage.IDLE); private set
    var progress by mutableStateOf(""); private set
    var error by mutableStateOf(""); private set
    var canRetryWithToken by mutableStateOf(false); private set
    var secondsLeft by mutableIntStateOf(0); private set
    var authUrl by mutableStateOf(""); private set
    /** True while the active authorization attempt is rendered in the built-in WebView page. */
    var builtInMode by mutableStateOf(false); private set
    var outcome by mutableStateOf<AutoOutcome?>(null); private set
    /** Per-region eligibility / sign-up outcomes of the last failed extraction (empty when not applicable). */
    var regionChecks by mutableStateOf<List<ExpressRegionCheck>>(emptyList()); private set
    /** Stage log without any token or key material, used by the "copy diagnostics" action. */
    var diagnostics by mutableStateOf<List<String>>(emptyList()); private set

    fun diagnosticReport(): String = buildString {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        appendLine("汇星桥 · Vertex Express 自动出 Key 诊断")
        appendLine("时间：$stamp")
        appendLine("阶段：${stage.name}")
        if (error.isNotBlank()) appendLine("错误：$error")
        if (regionChecks.isNotEmpty()) {
            appendLine("各区域结果：")
            regionChecks.forEach { check ->
                val detail = if (check.detail.isBlank()) "" else " · ${check.detail}"
                appendLine("- ${check.region}：${check.eligibility}$detail")
            }
        }
        if (diagnostics.isNotEmpty()) {
            appendLine("流程记录：")
            diagnostics.forEach { appendLine("- $it") }
        }
    }.trimEnd()

    val busy: Boolean
        get() = stage == AutoStage.WAITING_BROWSER || stage == AutoStage.EXCHANGING ||
            stage == AutoStage.CHECKING || stage == AutoStage.SAVING

    fun start(selectAccount: Boolean = false, useBuiltIn: Boolean = false) {
        if (job?.isActive == true) return
        job = scope.launch { runFlow(selectAccount, useBuiltIn) }
    }

    /** Hand a loopback callback URL (captured by the built-in WebView or pasted by the user) to the pending flow. */
    fun completeBuiltIn(rawUrl: String): Boolean = server?.submitCallback(rawUrl) ?: false

    fun retryWithToken() {
        if (job?.isActive == true) return
        val token = accessToken ?: return
        job = scope.launch { extract(token) }
    }

    fun openBrowserAgain() {
        val url = authUrl
        if (url.isNotBlank()) openInBrowser(url)
    }

    fun cancel() {
        server?.close()
        job?.cancel()
    }

    fun dispose() {
        server?.close()
        scope.cancel()
    }

    private fun openInBrowser(url: String): Boolean = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }

    private suspend fun runFlow(selectAccount: Boolean, useBuiltIn: Boolean) {
        server?.close()
        server = null
        outcome = null
        error = ""
        canRetryWithToken = false
        regionChecks = emptyList()
        diagnostics = emptyList()
        accountEmail = ""
        builtInMode = useBuiltIn
        stage = AutoStage.WAITING_BROWSER
        progress = "正在准备 Google 授权…"
        val pkce = VertexExpressAuto.pkce()
        val state = VertexExpressAuto.state()
        val prompt = when {
            selectAccount -> VertexExpressAuto.AuthPrompt.SELECT_ACCOUNT
            runtime.state.snapshot.vertexAutoAuthorizedAt == 0L -> VertexExpressAuto.AuthPrompt.CONSENT
            else -> VertexExpressAuto.AuthPrompt.DEFAULT
        }
        val callback = LoopbackOAuthServer(state, context.packageName)
        server = callback
        try {
            val url = VertexExpressAuto.authUrl(callback.redirectUri, state, pkce.challenge, prompt)
            authUrl = url
            if (useBuiltIn) {
                progress = "请在内置授权页选择 Google 账号并点「继续 / 允许」"
                diagnostics = diagnostics + "使用内置授权页（WebView），回调由内置页截获"
            } else {
                if (!openInBrowser(url)) {
                    throw VertexExpressAutoException("未找到可用的浏览器，无法完成 Google 授权。请安装 Chrome 或系统浏览器后重试。")
                }
                progress = "已打开浏览器：选择 Google 账号并点「继续 / 允许」，完成后会自动返回"
            }
            secondsLeft = AUTH_TIMEOUT_SECONDS
            val code = waitForCode(callback)
            stage = AutoStage.EXCHANGING
            progress = "已收到授权码，正在换取访问令牌…"
            val token = client.exchangeCode(code, pkce.verifier, callback.redirectUri)
            accessToken = token
            callback.close()
            server = null
            diagnostics = diagnostics + "已换取在线访问令牌（不保存）"
            accountEmail = client.fetchEmail(token)
            diagnostics = diagnostics + if (accountEmail.isNotBlank()) {
                "已读取 Google 账号邮箱（仅用于 Key 卡片标注）"
            } else {
                "未读取到账号邮箱，Key 卡片将改用「自动 · 项目 ID」标注"
            }
            extract(token)
        } catch (cancelled: CancellationException) {
            if (stage != AutoStage.DONE) {
                stage = AutoStage.IDLE
                progress = ""
            }
            throw cancelled
        } catch (failure: VertexExpressAutoException) {
            fail(failure.message ?: "自动获取失败")
        } catch (failure: Exception) {
            fail(failure.message ?: failure.javaClass.simpleName)
        } finally {
            callback.close()
            if (server === callback) server = null
        }
    }

    private suspend fun waitForCode(callback: LoopbackOAuthServer): String {
        val deadline = System.currentTimeMillis() + AUTH_TIMEOUT_SECONDS * 1000L
        val ticker = scope.launch {
            while (isActive) {
                secondsLeft = ((deadline - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L).toInt()
                delay(500)
            }
        }
        try {
            return withTimeout(AUTH_TIMEOUT_SECONDS * 1000L) { callback.awaitCode() }
        } catch (timeout: TimeoutCancellationException) {
            throw VertexExpressAutoException("等待浏览器授权超时（15 分钟），请重试。")
        } finally {
            ticker.cancel()
        }
    }

    private suspend fun extract(token: String) {
        stage = AutoStage.CHECKING
        error = ""
        canRetryWithToken = false
        outcome = null
        regionChecks = emptyList()
        diagnostics = diagnostics + "开始读取已有项目 / 鉴定资格"
        if (accountEmail.isBlank()) accountEmail = client.fetchEmail(token)
        progress = "正在读取该账号的 Express 项目…"
        try {
            val acquired = client.acquire(token) { message ->
                progress = message
                diagnostics = diagnostics + message
            }
            stage = AutoStage.SAVING
            progress = "正在加入 Vertex Key 池…"
            val saved = saveKey(acquired, accountEmail)
            outcome = saved
            runtime.state.update { it.copy(vertexAutoAuthorizedAt = System.currentTimeMillis()) }
            runtime.logs.log(
                "Vertex",
                "OAuth 自动获取 Key：${if (saved.email.isNotBlank()) "${saved.email} · " else ""}项目 ${saved.project.projectId} · 区域 ${saved.region} · " +
                    if (saved.added) "已加入 Key 池（${saved.keyLabel}）" else "已在 Key 池中",
            )
            stage = AutoStage.DONE
            progress = ""
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: VertexExpressAutoException) {
            regionChecks = failure.regions
            fail(failure.message ?: "自动获取失败", retryable = accessToken != null)
        } catch (failure: Exception) {
            fail(failure.message ?: failure.javaClass.simpleName, retryable = accessToken != null)
        }
    }

    private suspend fun saveKey(acquired: ExpressAcquireResult, email: String): AutoOutcome {
        val project = acquired.project
        val keyText = project.apiKey.trim()
        var added = false
        var label = ""
        runtime.state.update { current ->
            val existing = current.vertexKeys
            val index = existing.indexOfFirst { it.key == keyText }
            if (index >= 0) {
                val old = existing[index]
                label = old.label
                val merged = old.copy(
                    projectId = old.projectId.ifBlank { project.projectId },
                    projectNumber = old.projectNumber.ifBlank { project.projectNumber },
                    region = old.region.ifBlank { acquired.region },
                    tier = old.tier.ifBlank { project.tier },
                    source = old.source.ifBlank { "auto" },
                    accountEmail = old.accountEmail.ifBlank { email },
                )
                if (merged == old) current
                else current.copy(vertexKeys = existing.toMutableList().also { it[index] = merged })
            } else {
                val fresh = VertexKey(
                    key = keyText,
                    label = VertexKeyLabels.next(existing),
                    addedAt = System.currentTimeMillis(),
                    projectId = project.projectId,
                    projectNumber = project.projectNumber,
                    region = acquired.region,
                    tier = project.tier,
                    source = "auto",
                    accountEmail = email,
                )
                label = fresh.label
                added = true
                current.copy(vertexKeys = existing + fresh)
            }
        }
        return AutoOutcome(
            project = project,
            reused = acquired.reused,
            region = acquired.region,
            added = added,
            keyLabel = label,
            email = email,
        )
    }

    private fun fail(message: String, retryable: Boolean = false) {
        error = message
        diagnostics = diagnostics + "失败：$message"
        canRetryWithToken = retryable && accessToken != null
        stage = AutoStage.FAILED
        progress = ""
    }

    private companion object {
        const val AUTH_TIMEOUT_SECONDS = 15 * 60
    }
}
