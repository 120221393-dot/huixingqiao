package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieJar
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.AccountSigner
import com.gggateway.gateway.AuthRequiredFailure
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.Playground
import com.gggateway.gateway.RegionPaused
import com.gggateway.gateway.RuntimeLogStore
import com.gggateway.gateway.SessionMaterial
import com.gggateway.gateway.SignedRequest
import com.gggateway.gateway.VerificationRequiredFailure
import com.gggateway.gateway.WaaCookieBridge
import com.gggateway.gateway.WaaFailure
import com.gggateway.gateway.WaaInterpreterCache
import com.gggateway.gateway.WaaNetworkClient
import com.gggateway.gateway.WaaPendingTermsAcceptance
import com.gggateway.gateway.WaaProtocol
import com.gggateway.gateway.WaaShellBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 桌面端 Playground（pg-）签名器：基于内嵌 Chromium 的 WAA 空壳 + gateway 的 WAA 网络/解释器缓存。
 * 登录在可见的内嵌浏览器完成并导出 Cookie（cookieSource = JAR），登录后签名完全由本地空壳页面与
 * gateway 的 [WaaNetworkClient] 完成，与 Android 版 WAA_BRIDGE 模式同源。
 */
internal class DesktopAccountSigner(
    private val state: GatewayState,
    private val logs: RuntimeLogStore,
    private val cef: DesktopChromium,
    paths: DesktopPaths,
) : AccountSigner {
    private data class Meta(
        var authUser: Int? = null,
        var email: String = "",
        var apiKey: String = "",
        var headers: Map<String, String> = emptyMap(),
        var visitId: String = "",
        var scriptDigest: String? = null,
        var expiresAt: Long = 0L,
        var signed: Boolean = false,
    )

    private val metas = ConcurrentHashMap<String, Meta>()
    private val shells = ConcurrentHashMap<String, DesktopChromium.Page>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val waaClient = WaaNetworkClient()
    private val waaCache = WaaInterpreterCache(File(paths.root, "waa-interpreters"))
    private val fallbackApiKey: String by lazy {
        runCatching {
            javaClass.getResourceAsStream("/assets/playground-site-key.txt")?.bufferedReader(Charsets.UTF_8)?.use { it.readText().trim() }.orEmpty()
        }.getOrDefault("")
    }
    private val generationUrl = "${Playground.RPC}/GenerateContent"

    private fun lockFor(accountId: String): Mutex = locks.getOrPut(accountId) { Mutex() }

    private fun metaFor(account: Account): Meta = metas.getOrPut(account.id) { Meta(authUser = account.authUser, email = account.email) }

    override fun supportsAccount(account: Account): Boolean = true

    private fun cookiesFor(accountId: String, fallback: Account, url: String): String {
        val current = state.account(accountId) ?: fallback
        val cookies = current.storedCookies
        if (cookies.isNotEmpty()) return AccountCookieJar.header(cookies, url)
        return cef.cookieHeader(url)
    }

    private fun buildMaterial(account: Account, meta: Meta?): SessionMaterial = SessionMaterial(
        upstreamCookies = cookiesFor(account.id, account, generationUrl),
        studioCookies = cookiesFor(account.id, account, Playground.ORIGIN),
        authUser = meta?.authUser ?: account.authUser,
        userAgent = cef.chromiumUserAgent(),
        apiKey = meta?.apiKey?.takeIf { it.isNotBlank() } ?: fallbackApiKey,
        templateHeaders = meta?.headers.orEmpty(),
    )

    override suspend fun material(account: Account): SessionMaterial = material(account, allowOffline = false)

    override suspend fun material(account: Account, allowOffline: Boolean): SessionMaterial {
        val current = state.account(account.id) ?: account
        return buildMaterial(current, metas[current.id])
    }

    override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = acceptCookies(account, url, headers, allowOffline = false)

    override suspend fun acceptCookies(account: Account, url: String, headers: List<String>, allowOffline: Boolean) {
        val current = state.account(account.id) ?: account
        if (current.cookieSource != AccountCookieSource.JAR) return
        if (headers.isEmpty()) return
        state.updateAccount(account.id, null) { it.copy(storedCookies = AccountCookieJar.accept(it.storedCookies, url, headers)) }
    }

    override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String): SignedRequest = lockFor(account.id).withLock {
        val current = state.account(account.id) ?: account
        if (current.cookieSource != AccountCookieSource.JAR) {
            throw GatewayFailure(400, "桌面版仅支持 Cookie 方式保存的 AI Studio 账号，请在「渠道密钥」重新登录。")
        }
        if (current.storedCookies.isEmpty()) {
            throw AuthRequiredFailure("当前账号尚未登录 Google AI Studio，请在「渠道密钥」中登录或导入 Cookie。")
        }
        val proof = try {
            signOnce(current, digest, reload, promptSample)
        } catch (error: CancellationException) {
            throw error
        } catch (error: GatewayFailure) {
            throw error
        } catch (error: Exception) {
            throw GatewayFailure(502, "WAA 签名失败：${error.message ?: error.javaClass.simpleName}")
        }
        val latest = state.account(account.id) ?: current
        val meta = metas[current.id]
        SignedRequest(proof, buildMaterial(latest, meta))
    }

    private suspend fun signOnce(account: Account, digest: String, reload: Boolean, promptSample: String): String {
        val meta = metaFor(account)
        val userAgent = cef.chromiumUserAgent()
        val bridge = cookieBridge(account)
        val expired = meta.expiresAt <= System.currentTimeMillis()
        if (reload || !meta.signed || expired || shells[account.id] == null) {
            try {
                prepareWaa(account, meta, bridge, userAgent)
            } catch (error: WaaFailure) {
                throw mapWaa(error)
            }
        }
        return try {
            snapshotWaa(account, meta, digest, promptSample)
        } catch (error: CancellationException) {
            throw error
        } catch (error: WaaFailure) {
            throw mapWaa(error)
        } catch (error: RegionPaused) {
            throw error
        } catch (error: Exception) {
            // 与 Android 一致：空壳/解释器状态失效时重建后重试一次
            logs.log("Session", "[${account.label}] WAA 签名异常，重建空壳后重试：${error.message?.take(200)}", LogLevel.WARN)
            closeShell(account.id)
            meta.signed = false
            try {
                prepareWaa(account, meta, bridge, userAgent)
            } catch (e: WaaFailure) {
                throw mapWaa(e)
            }
            try {
                snapshotWaa(account, meta, digest, promptSample)
            } catch (e: WaaFailure) {
                throw mapWaa(e)
            } catch (e: Exception) {
                throw GatewayFailure(502, "WAA 签名失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun cookieBridge(account: Account): WaaCookieBridge = object : WaaCookieBridge {
        override suspend fun cookiesFor(url: String): String = cookiesFor(account.id, account, url)

        override suspend fun acceptSetCookies(url: String, headers: List<String>) {
            val latest = state.account(account.id) ?: account
            acceptCookies(latest, url, headers, allowOffline = true)
        }
    }

    private suspend fun ensureShell(account: Account, authUser: Int): DesktopChromium.Page {
        shells[account.id]?.let { return it }
        if (!cef.isReady() && cef.ensureApp() == null) {
            throw GatewayFailure(503, "内嵌 Chromium 初始化失败：${cef.initError ?: "未知错误"}")
        }
        val page = cef.openPage(Playground.chatUrl(authUser), WaaShellBridge.COMPATIBILITY_SHELL_HTML)
        try {
            cef.awaitLoad(page, 25_000)
        } catch (error: Exception) {
            page.close()
            throw GatewayFailure(502, "WAA 空壳加载失败：${error.message ?: error.javaClass.simpleName}")
        }
        shells[account.id] = page
        return page
    }

    private fun closeShell(accountId: String) {
        shells.remove(accountId)?.let { runCatching { it.close() } }
    }

    private suspend fun prepareWaa(account: Account, meta: Meta, bridge: WaaCookieBridge, userAgent: String) {
        closeShell(account.id)
        meta.signed = false
        meta.scriptDigest = null
        if (meta.visitId.isEmpty()) meta.visitId = WaaProtocol.makeVisitToken()
        var authUser = meta.authUser ?: account.authUser
        ensureShell(account, authUser)

        var pendingTerms: WaaPendingTermsAcceptance? = null
        val nextHeaders = meta.headers.toMutableMap()
        nextHeaders["x-aistudio-visit-id"] = meta.visitId
        var headersToCommit: Map<String, String>? = null

        try {
            val pageMeta = waaClient.fetchPageMetadata(authUser, userAgent, bridge)
            if (pageMeta.authUser != null) authUser = pageMeta.authUser ?: authUser
            meta.authUser = authUser
            if (pageMeta.email.isNotBlank()) meta.email = pageMeta.email
            if (pageMeta.apiKey.isNotBlank()) meta.apiKey = pageMeta.apiKey
            if (meta.email.isNotBlank() || pageMeta.authUser != null) {
                state.updateAccount(account.id, null) { current ->
                    current.copy(email = meta.email.ifBlank { current.email }, authUser = authUser)
                }
            }
        } catch (error: WaaFailure) {
            throw mapWaa(error)
        }

        val effectiveApiKey = meta.apiKey.ifBlank { fallbackApiKey }
        try {
            val logCtx = waaClient.fetchLoggingContext(authUser, effectiveApiKey, meta.visitId, userAgent, bridge)
            if (logCtx.extensionHeader.isNotEmpty()) nextHeaders["x-goog-ext-519733851-bin"] = logCtx.extensionHeader
            pendingTerms = logCtx.pendingTerms
        } catch (error: WaaFailure) {
            throw mapWaa(error)
        }

        if (pendingTerms != null) {
            meta.headers = meta.headers - setOf("x-aistudio-visit-id", "x-goog-ext-519733851-bin")
            headersToCommit = nextHeaders.toMap()
        } else {
            meta.headers = nextHeaders.toMap()
        }

        val challenge = try {
            waaClient.createChallenge(authUser, null, userAgent, bridge)
        } catch (error: WaaFailure) {
            throw mapWaa(error)
        }
        val interpreter = try {
            waaClient.loadInterpreter(challenge, userAgent, bridge, waaCache)
        } catch (error: WaaFailure) {
            throw mapWaa(error)
        }
        val flags = WaaProtocol.decodeBootstrapFlags(challenge.bootstrapPayload)
        val initExpr = WaaShellBridge.initVmExpression(
            scriptDigest = challenge.scriptDigest,
            interpreterSource = interpreter,
            entryGlobal = challenge.entryGlobal,
            bytecode = challenge.bytecode,
            flags = flags,
        )
        val page = shells[account.id] ?: throw GatewayFailure(502, "WAA 空壳尚未就绪。")
        try {
            cef.evaluate(page, initExpr, 30_000)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw GatewayFailure(502, "WAA VM 初始化失败：${error.message?.take(240)}")
        }

        if (pendingTerms != null) {
            try {
                val termsProof = snapshotWaa(account, meta, pendingTerms.signingDigest, "")
                val acceptBody = pendingTerms.payloadJson(termsProof)
                waaClient.submitAcceptTerms(
                    authUser,
                    effectiveApiKey,
                    meta.visitId,
                    acceptBody,
                    userAgent,
                    bridge,
                    loggingExtensionHeader = headersToCommit?.get("x-goog-ext-519733851-bin"),
                )
                headersToCommit?.let { meta.headers = it }
                logs.log("Session", "[${account.label}] 已自动确认 AI Studio 使用条款")
            } catch (error: WaaFailure) {
                throw mapWaa(error)
            }
        }

        meta.scriptDigest = challenge.scriptDigest
        meta.expiresAt = System.currentTimeMillis() + WaaProtocol.VM_LIFETIME_MS
        meta.signed = true
        logs.log("Session", "[${account.label}] WAA 桥接已就绪（解释器 ${challenge.scriptDigest.take(8)}，progLen=${challenge.bytecode.length}）")
    }

    private suspend fun snapshotWaa(account: Account, meta: Meta, digest: String, promptSample: String): String {
        val page = shells[account.id] ?: throw GatewayFailure(502, "WAA 空壳尚未就绪。")
        val result = try {
            cef.evaluate(page, WaaShellBridge.snapshotExpression(digest, promptSample), 25_000)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw GatewayFailure(502, "WAA 签名计算失败：${error.message?.take(240)}")
        }
        val proof = result.optString("proof")
        if (!proof.startsWith('!')) {
            val detail = WaaShellBridge.classifyInvalidProof(proof)
            logs.log("Session", "[${account.label}] WAA snapshot 返回无效值（$detail）", LogLevel.WARN)
            throw GatewayFailure(502, "WAA 签名结果无效（$detail）。")
        }
        return proof
    }

    private fun mapWaa(error: WaaFailure): GatewayFailure = when (error) {
        is WaaFailure.RegionUnsupported -> RegionPaused(error.message.orEmpty().ifBlank { Playground.REGION_PAUSE_NOTICE })
        is WaaFailure.VerificationRequired -> VerificationRequiredFailure(error.message.orEmpty().ifBlank { "Google 账号需要验证后才能继续使用。" })
        is WaaFailure.AuthRequired, is WaaFailure.NotSignedIn -> AuthRequiredFailure(error.message.orEmpty().ifBlank { "当前账号登录已失效，请重新登录 Google 账号。" })
        is WaaFailure.HttpFailure -> if (error.statusCode == 403) {
            GatewayFailure(403, error.message.orEmpty().ifBlank { "WAA 初始化被拒绝。" })
        } else {
            GatewayFailure(502, error.message.orEmpty().ifBlank { "WAA 初始化失败。" })
        }
        else -> GatewayFailure(502, error.message.orEmpty().ifBlank { "WAA 初始化失败。" })
    }

    fun forget(accountId: String) {
        closeShell(accountId)
        metas.remove(accountId)
    }

    fun shutdown() {
        shells.keys.toList().forEach { closeShell(it) }
        metas.clear()
    }
}
