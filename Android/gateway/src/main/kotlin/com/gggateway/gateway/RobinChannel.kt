package com.gggateway.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resumeWithException

/**
 * One Google account authorized for the Robin channel (Gemini mobile app backend).
 * Tokens are stored in the same encrypted preferences file as the other channels and are only
 * refreshed in place; the OAuth grant uses PKCE with the native loopback redirect.
 */
@Serializable
data class RobinAccount(
    val id: String = UUID.randomUUID().toString(),
    val label: String = "",
    val email: String = "",
    val enabled: Boolean = true,
    val signedIn: Boolean = false,
    val loginRequired: Boolean = false,
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAt: Long = 0L,
    /** free / plus / pro / ultra / ultra_pro, or unknown before the first probe. */
    val tier: String = "unknown",
    val addedAt: Long = 0L,
) {
    val available: Boolean get() = enabled && signedIn && !loginRequired
    val displayLabel: String get() = label.ifBlank { email.ifBlank { "Robin 账号" } }
}

@Serializable
data class RobinAccountStatus(
    val id: String,
    val label: String,
    val email: String,
    val enabled: Boolean,
    val signedIn: Boolean,
    val loginRequired: Boolean,
    val tier: String,
    val cooling: Boolean,
    val cooldownUntil: Long,
    val uses: Long,
    val errors: Long,
    val lastError: String,
)

data class RobinRefreshResult(val ok: Boolean, val message: String)

data class RobinTokens(val accessToken: String, val refreshToken: String, val expiresInSeconds: Long, val scope: String = "")

data class RobinIdentity(val email: String, val subject: String = "", val name: String = "")

data class RobinAuthSession(
    val authUrl: String,
    val redirectUri: String,
    val verifier: String,
    val state: String,
    val port: Int,
)

/** Model catalog + tier rules mirrored from Robin2API's models.json (v1.2.4, 2026-12-18). */
object RobinModels {
    const val PREFIX = "rb-"
    const val CHANNEL = "robin"
    const val DISPLAY_CHANNEL = "Robin 渠道"

    data class Spec(
        val id: String,
        val displayName: String,
        /** null = smart model selection (gemini-auto), otherwise the upstream mode category. */
        val modeCategory: Int?,
        val minTier: String,
        val contextWindow: Int,
        val maxOutput: Int,
        val reasoning: Boolean,
        val aliases: List<String> = emptyList(),
    )

    // Canonical IDs carry the concrete Gemini version (mirroring pg-gemini-4-* / pg-gemini-3.x-*).
    // The original Robin2API codes (gemini-flash-lite / gemini-neon / gemini-carbon / gemini-hydrogen)
    // stay accepted as request aliases so existing clients keep working.
    val SPECS: List<Spec> = listOf(
        Spec("gemini-auto", "Gemini Auto · 智能选模", null, "free", 128_000, 8_192, false),
        Spec("gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite", 6, "free", 128_000, 8_192, true, listOf("gemini-flash-lite")),
        Spec("gemini-helium", "Gemini Helium（原 Gemini 4 Hydrogen）", 1, "free", 512_000, 16_384, true,
            listOf("gemini-hydrogen", "gemini-4-hydrogen", "gemini-4-helium")),
        Spec("gemini-4-neon", "Gemini 4 Neon", 3, "pro", 512_000, 16_384, true, listOf("gemini-neon")),
        Spec("gemini-4-carbon", "Gemini 4 Carbon", 8, "ultra", 512_000, 16_384, true, listOf("gemini-carbon")),
    )

    fun isRobinName(raw: String): Boolean =
        raw.trim().removePrefix("models/").startsWith(PREFIX)

    fun baseName(raw: String): String =
        raw.trim().removePrefix("models/").removePrefix(PREFIX)

    fun lookup(raw: String): Spec? {
        val base = baseName(raw).trim().lowercase(Locale.ROOT)
        return SPECS.firstOrNull { it.id == base }
            ?: SPECS.firstOrNull { spec -> spec.aliases.any { it == base } }
    }

    fun tierRank(tier: String): Int = when (tier.trim().lowercase(Locale.ROOT)) {
        "ultra", "ultra_pro", "ultra-pro" -> 3
        "pro" -> 2
        "plus" -> 1
        else -> 0 // free and unknown both allow free models only
    }

    fun tierAllows(accountTier: String, minTier: String): Boolean = tierRank(accountTier) >= tierRank(minTier)

    fun catalogModel(spec: Spec): CatalogModel = CatalogModel(
        name = spec.id,
        displayName = spec.displayName,
        description = "Robin 渠道 · ${spec.displayName}（${spec.minTier}+）",
        inputLimit = spec.contextWindow.toLong(),
        outputLimit = spec.maxOutput.toLong(),
        minimumTier = when (spec.minTier) {
            "ultra" -> AccountTier.ULTRA
            "pro" -> AccountTier.PRO
            else -> null
        },
        thinkingLevels = if (spec.reasoning) listOf("LOW", "MEDIUM", "HIGH") else emptyList(),
        requiresPaidPlan = spec.minTier != "free",
        prefix = PREFIX,
    )

    fun resolve(raw: String): ModelSpec? {
        if (!isRobinName(raw)) return null
        val requested = raw.trim().removePrefix("models/")
        val spec = lookup(requested) ?: return null
        return ModelSpec(requested, catalogModel(spec), null)
    }

    fun catalogModelFor(raw: String): CatalogModel? = lookup(raw)?.let(::catalogModel)
}

/** Google OAuth 2.0 PKCE flow used by the Robin channel. */
object RobinOAuth {
    val CLIENT_ID: String = RobinCredentials.CLIENT_ID
    val CLIENT_SECRET: String = RobinCredentials.CLIENT_SECRET
    const val REDIRECT_HOST = "127.0.0.1"
    const val REDIRECT_PORT = 18765
    const val AUTH_URL = "https://accounts.google.com/o/oauth2/auth"
    const val TOKEN_URL = "https://www.googleapis.com/oauth2/v4/token"
    const val USERINFO_URL = "https://www.googleapis.com/oauth2/v3/userinfo"

    val SCOPES: List<String> = listOf(
        "openid",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/userinfo.profile",
        "https://www.googleapis.com/auth/assistant",
        "https://www.googleapis.com/auth/client_channel",
        "https://www.googleapis.com/auth/gemini",
        "https://www.googleapis.com/auth/calendar",
        "https://www.googleapis.com/auth/drive",
        "https://www.googleapis.com/auth/photos.image.readonly",
        "https://www.googleapis.com/auth/photospicker.mediaitems.readonly",
        "https://www.googleapis.com/auth/oauth_integrations",
        "https://www.googleapis.com/auth/experimentsandconfigs",
        "https://www.googleapis.com/auth/cclog",
        "https://www.googleapis.com/auth/supportcontent",
        "https://www.googleapis.com/auth/mobile_user_preferences",
        "https://www.googleapis.com/auth/notifications",
        "https://www.googleapis.com/auth/cloud-platform",
        "https://www.googleapis.com/auth/aicode",
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun randomBase64Url(bytes: Int): String {
        val data = ByteArray(bytes)
        SecureRandom().nextBytes(data)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    private fun encode(text: String): String = URLEncoder.encode(text, "UTF-8")

    fun begin(port: Int = REDIRECT_PORT, clientId: String = CLIENT_ID): RobinAuthSession {
        val verifier = randomBase64Url(32)
        val state = randomBase64Url(32)
        val challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val redirectUri = "http://$REDIRECT_HOST:$port"
        val query = buildString {
            append("client_id=").append(encode(clientId))
            append("&redirect_uri=").append(encode(redirectUri))
            append("&response_type=code")
            append("&scope=").append(encode(SCOPES.joinToString(" ")))
            append("&access_type=offline")
            append("&state=").append(encode(state))
            append("&code_challenge=").append(encode(challenge))
            append("&code_challenge_method=S256")
        }
        return RobinAuthSession("$AUTH_URL?$query", redirectUri, verifier, state, port)
    }

    /** Extracts `code` from the redirect URL (or a bare query string) and validates `state`. */
    internal fun extractCode(session: RobinAuthSession, rawCallback: String): String {
        val raw = rawCallback.trim()
        require(raw.isNotEmpty()) { "回调地址为空" }
        require(raw.length <= 4096) { "回调地址过长" }
        val query = when {
            raw.startsWith("http://") || raw.startsWith("https://") ->
                raw.substringAfter('?', "").substringBefore('#')
            raw.contains('?') -> raw.substringAfter('?').substringBefore('#')
            else -> raw.removePrefix("?")
        }
        val params = query.split('&').filter { it.isNotEmpty() }.associate { pair ->
            val idx = pair.indexOf('=')
            val key = if (idx < 0) pair else pair.substring(0, idx)
            val value = if (idx < 0) "" else pair.substring(idx + 1)
            decode(key) to decode(value)
        }
        val error = params["error"]
        if (!error.isNullOrBlank()) throw GatewayFailure(400, if (error == "access_denied") "已取消 Google 授权" else "Google 授权失败：$error")
        if (params["state"] != session.state) throw GatewayFailure(400, "授权回调的 state 不匹配，请重新发起授权")
        val code = params["code"].orEmpty().trim()
        if (code.isEmpty()) throw GatewayFailure(400, "回调地址缺少 code 参数")
        return code
    }

    private fun decode(text: String): String = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)

    suspend fun complete(
        session: RobinAuthSession,
        rawCallback: String,
        tokenUrl: String = TOKEN_URL,
        clientId: String = CLIENT_ID,
        clientSecret: String = CLIENT_SECRET,
    ): RobinTokens {
        val code = extractCode(session, rawCallback)
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", clientId)
            .add("redirect_uri", session.redirectUri)
            .add("code", code)
            .add("code_verifier", session.verifier)
            .add("client_secret", clientSecret)
            .build()
        return exchange(tokenUrl, form)
    }

    suspend fun refresh(
        refreshToken: String,
        tokenUrl: String = TOKEN_URL,
        clientId: String = CLIENT_ID,
        clientSecret: String = CLIENT_SECRET,
    ): RobinTokens {
        if (refreshToken.isBlank()) throw GatewayFailure(401, "缺少 refresh_token")
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", clientId)
            .add("refresh_token", refreshToken)
            .add("client_secret", clientSecret)
            .build()
        return exchange(tokenUrl, form)
    }

    private suspend fun exchange(tokenUrl: String, form: FormBody): RobinTokens = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(tokenUrl).post(form).build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { parseJson(text) }.getOrNull() as? JsonObject
            val access = json?.get("access_token")?.text.orEmpty()
            val error = json?.get("error")?.text.orEmpty()
            if (response.code !in 200..299 || access.isEmpty()) {
                val detail = when (error) {
                    "invalid_grant" -> "授权已过期或被撤销，请重新授权"
                    "invalid_client" -> "OAuth 客户端凭据被拒绝"
                    "access_denied" -> "Google 拒绝了授权"
                    else -> error.ifBlank { "HTTP ${response.code}" }
                }
                throw GatewayFailure(if (response.code in 400..499) 400 else 502, "Google 令牌交换失败：$detail")
            }
            val expires = json["expires_in"]?.integer?.toLong()?.takeIf { it > 0 } ?: 3600L
            RobinTokens(access, json["refresh_token"]?.text.orEmpty(), expires, json["scope"]?.text.orEmpty())
        }
    }

    suspend fun identity(accessToken: String, userInfoUrl: String = USERINFO_URL): RobinIdentity = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(userInfoUrl).header("Authorization", "Bearer $accessToken").get().build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw GatewayFailure(if (response.code == 401 || response.code == 403) 401 else 502, "读取 Google 账号信息失败（HTTP ${response.code}）")
            val json = runCatching { parseJson(text) }.getOrNull() as? JsonObject ?: throw GatewayFailure(502, "Google 账号信息无法解析")
            RobinIdentity(json["email"]?.text.orEmpty(), json["sub"]?.text.orEmpty(), json["name"]?.text.orEmpty())
        }
    }
}

/** Runtime client for the Robin channel (`rb-` models). */
class RobinClient(
    private val state: GatewayState,
    private val logs: RuntimeLogStore,
    private val origin: String = ROBIN_ORIGIN,
    private val tokenUrl: String = RobinOAuth.TOKEN_URL,
    private val userInfoUrl: String = RobinOAuth.USERINFO_URL,
    /** null = 使用设置里的「Robin 等待响应头」超时；测试可显式传入覆盖值。 */
    private val headerTimeoutSeconds: Long? = null,
    /** null = 使用设置里的「流空闲」超时；测试可显式传入覆盖值。 */
    private val streamIdleTimeoutSeconds: Long? = null,
) {
    private class AccountRuntime {
        @Volatile var cooldownUntil: Long = 0L
        @Volatile var uses: Long = 0L
        @Volatile var errors: Long = 0L
        @Volatile var lastError: String = ""
    }

    private class AuthFailure(message: String) : Exception(message)
    private class PreconditionFailure(message: String) : Exception(message)
    private class RetryableFailure(val status: Int, val reason: String, val usageLimit: Boolean = false) : Exception(reason)

    private val runtime = ConcurrentHashMap<String, AccountRuntime>()
    private val drainReads = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "robin-drain").apply { isDaemon = true }
    }
    private val cursor = AtomicInteger(0)
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(ROBIN_READ_BACKSTOP_SECONDS, TimeUnit.SECONDS)
        .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
        .build()

    private fun runtimeOf(id: String): AccountRuntime = runtime.getOrPut(id) { AccountRuntime() }

    private suspend fun updateAccount(id: String, change: (RobinAccount) -> RobinAccount) {
        state.update { current ->
            current.copy(robinAccounts = current.robinAccounts.map { if (it.id == id) change(it) else it })
        }
    }

    /** Models exposed by the channel: fixed catalog filtered by the best tier among signed-in accounts. */
    fun models(): List<CatalogModel> {
        val accounts = state.snapshot.robinAccounts.filter { it.available }
        if (accounts.isEmpty()) return emptyList()
        val bestRank = accounts.maxOf { RobinModels.tierRank(it.tier) }
        return RobinModels.SPECS.filter { RobinModels.tierRank(it.minTier) <= bestRank }.map(RobinModels::catalogModel)
    }

    fun resolve(raw: String): ModelSpec? {
        val spec = RobinModels.resolve(raw) ?: return null
        val accounts = state.snapshot.robinAccounts
        if (accounts.isEmpty()) throw GatewayFailure(503, "尚未授权 Robin 账号，请在「设置 → Robin 渠道」添加。")
        if (accounts.none { it.available }) throw GatewayFailure(503, "Robin 账号均未授权或授权已失效，请重新授权。")
        val minTier = RobinModels.lookup(raw)?.minTier ?: "free"
        if (accounts.none { it.available && RobinModels.tierAllows(it.tier, minTier) }) {
            throw GatewayFailure(403, "当前 Robin 账号订阅档位不支持 ${spec.model.id}（需要 ${minTier} 或更高）。")
        }
        return spec
    }

    fun statuses(now: Long = System.currentTimeMillis()): List<RobinAccountStatus> =
        state.snapshot.robinAccounts.mapIndexed { index, account ->
            val rt = runtime[account.id]
            RobinAccountStatus(
                id = account.id,
                label = account.displayLabel.ifBlank { "Robin 账号${index + 1}" },
                email = account.email,
                enabled = account.enabled,
                signedIn = account.signedIn,
                loginRequired = account.loginRequired,
                tier = account.tier,
                cooling = (rt?.cooldownUntil ?: 0L) > now,
                cooldownUntil = rt?.cooldownUntil ?: 0L,
                uses = rt?.uses ?: 0L,
                errors = rt?.errors ?: 0L,
                lastError = rt?.lastError.orEmpty(),
            )
        }

    /** Applies the tokens from a finished OAuth flow to a new or existing account, then probes its tier. */
    suspend fun saveAccount(tokens: RobinTokens, identity: RobinIdentity, fallbackLabel: String = ""): RobinAccount {
        val now = System.currentTimeMillis()
        val existing = state.snapshot.robinAccounts.firstOrNull {
            identity.email.isNotBlank() && it.email.equals(identity.email, ignoreCase = true)
        }
        val id = existing?.id ?: UUID.randomUUID().toString()
        val updated = (existing ?: RobinAccount(id = id, addedAt = now)).copy(
            label = (existing?.label?.takeIf { it.isNotBlank() } ?: fallbackLabel.ifBlank { identity.name.ifBlank { identity.email.substringBefore('@') } }),
            email = identity.email.ifBlank { existing?.email.orEmpty() },
            enabled = true,
            signedIn = true,
            loginRequired = false,
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken.ifBlank { existing?.refreshToken.orEmpty() },
            expiresAt = now + tokens.expiresInSeconds.coerceAtLeast(60) * 1000L,
        )
        state.update { current ->
            val list = if (existing == null) current.robinAccounts + updated
            else current.robinAccounts.map { if (it.id == existing.id) updated else it }
            current.copy(robinAccounts = list)
        }
        refresh(id)
        return state.snapshot.robinAccounts.firstOrNull { it.id == id } ?: updated
    }

    /** Validates the access token (refreshing it if needed) and probes the subscription tier. */
    suspend fun refresh(accountId: String): RobinRefreshResult {
        val account = state.snapshot.robinAccounts.firstOrNull { it.id == accountId }
            ?: return RobinRefreshResult(false, "找不到这个 Robin 账号")
        return try {
            val token = ensureToken(account, force = false)
            val identity = RobinOAuth.identity(token, userInfoUrl)
            val tier = probeTier(token)
            updateAccount(accountId) {
                it.copy(
                    signedIn = true,
                    loginRequired = false,
                    email = identity.email.ifBlank { it.email },
                    tier = tier.ifBlank { it.tier },
                )
            }
            runtimeOf(accountId).lastError = ""
            logs.log("Robin", "[${account.displayLabel}] 授权有效，订阅档位：${tier.ifBlank { "unknown" }}", LogLevel.INFO)
            RobinRefreshResult(true, "授权有效 · 档位 ${tier.ifBlank { "未知" }}")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val message = error.message ?: error.javaClass.simpleName
            val expired = error is AuthFailure || error is GatewayFailure && error.status == 401
            if (expired) {
                updateAccount(accountId) { it.copy(signedIn = false, loginRequired = true) }
            }
            runtimeOf(accountId).lastError = message.takeUtf16Safe(200)
            logs.log("Robin", "[${account.displayLabel}] 刷新授权失败：${message.takeUtf16Safe(160)}", LogLevel.WARN)
            RobinRefreshResult(false, message)
        }
    }

    private suspend fun probeTier(accessToken: String): String {
        val frame = unary(accessToken, RPC_GET_USER_STATUS, RobinWire.subscriptionRequest(), 10) ?: return "unknown"
        val fields = runCatching { RobinWire.parse(frame) }.getOrNull() ?: return "unknown"
        val code = RobinWire.varintField(fields, 21)?.toInt()
        val tier = when (code) {
            1 -> "free"
            2 -> "pro"
            3 -> "ultra"
            4 -> "plus"
            5 -> "ultra_pro"
            else -> "unknown"
        }
        if (tier == "unknown" && code != null) logs.log("Robin", "未识别的订阅档位代码：$code", LogLevel.WARN)
        return tier
    }

    private suspend fun ensureToken(account: RobinAccount, force: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!force && account.accessToken.isNotBlank() && (account.expiresAt == 0L || account.expiresAt - now > 60_000L)) {
            return account.accessToken
        }
        if (account.refreshToken.isBlank()) throw AuthFailure("缺少 refresh_token，请重新授权")
        val tokens = try {
            RobinOAuth.refresh(account.refreshToken, tokenUrl)
        } catch (error: GatewayFailure) {
            throw AuthFailure(error.message ?: "刷新令牌失败")
        } catch (error: IOException) {
            throw IOException("刷新 Google 令牌失败：${error.message ?: error.javaClass.simpleName}")
        }
        updateAccount(account.id) {
            it.copy(
                accessToken = tokens.accessToken,
                refreshToken = tokens.refreshToken.ifBlank { it.refreshToken },
                expiresAt = System.currentTimeMillis() + tokens.expiresInSeconds.coerceAtLeast(60) * 1000L,
                signedIn = true,
            )
        }
        return tokens.accessToken
    }

    private suspend fun unary(accessToken: String, rpcPath: String, payload: ByteArray, timeoutSeconds: Long): ByteArray? {
        val request = Request.Builder().url("${origin.trimEnd('/')}$rpcPath")
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "application/grpc")
            .header("TE", "trailers")
            .header("Grpc-Timeout", "${timeoutSeconds * 1000}m")
            .header("User-Agent", RobinWire.USER_AGENT)
            .post(RobinWire.grpcFrame(payload).toRequestBody(GRPC_MEDIA_TYPE))
            .build()
        val call = http.newCall(request)
        val response = withTimeoutOrNull((timeoutSeconds + 5) * 1000L) { call.awaitRobin() }
            ?: throw IOException("等待 Robin 上游响应超时")
        response.use { raw ->
            val resp = raw
            val body = runCatching { resp.body?.bytes() }.getOrNull() ?: ByteArray(0)
            val status = resp.grpcStatus()
            val message = resp.grpcMessage()
            if (resp.code == 401 || resp.code == 403 || status == 16 || status == 7) throw AuthFailure(message.ifBlank { "HTTP ${resp.code}" })
            if (resp.code == 429 || status == 8) throw RetryableFailure(429, message.ifBlank { "请求过于频繁" }, usageLimit = true)
            if (resp.code == 412 || status == 9) throw PreconditionFailure(message.ifBlank { "需要先同意服务条款" })
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}${message.takeIf(String::isNotBlank)?.let { m -> " · $m" }.orEmpty()}")
            if (status != null && status != 0) throw IOException("gRPC status $status${message.takeIf(String::isNotBlank)?.let { m -> " · $m" }.orEmpty()}")
            val frames = runCatching { RobinGrpcDecoder().feed(body) }.getOrNull().orEmpty()
            return frames.firstOrNull()
        }
    }

    private suspend fun acceptTerms(accessToken: String): Boolean {
        return try {
            val meta = RobinWire.metadata(language = "en")
            val verReq = RobinWire.concat(RobinWire.fieldString(1, "en"), RobinWire.fieldBytes(2, meta))
            val verFrame = unary(accessToken, RPC_GET_TERMS_VERSION, verReq, 10) ?: return false
            val vf = RobinWire.parse(verFrame)
            val target = (RobinWire.varintField(vf, 2) ?: RobinWire.varintField(vf, 1)) ?: return false
            if (target <= 0) return false
            logs.log("Robin", "检测到待确认的服务条款版本：$target，正在自动同意", LogLevel.INFO)
            val now = System.currentTimeMillis()
            val ts = RobinWire.concat(
                RobinWire.fieldVarint(1, now / 1000),
                if (now % 1000 != 0L) RobinWire.fieldVarint(2, (now % 1000) * 1_000_000L) else ByteArray(0),
            )
            val body = RobinWire.concat(
                RobinWire.fieldString(4, RobinWire.USER_AGENT),
                RobinWire.fieldVarint(5, 21),
                RobinWire.fieldVarint(6, target),
                RobinWire.fieldBytes(7, meta),
                RobinWire.fieldBytes(10, ts),
            )
            unary(accessToken, RPC_ACCEPT_TERMS, body, 10)
            logs.log("Robin", "已自动同意 Google 服务条款（版本 $target）", LogLevel.INFO)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logs.log("Robin", "自动确认服务条款失败：${error.message?.takeUtf16Safe(120)}", LogLevel.WARN)
            false
        }
    }

    /** Text generation for `rb-*` models through `RobinService/ProcessQuery`. */
    internal suspend fun generate(
        spec: ModelSpec,
        body: JsonObject,
        trace: InvocationTrace,
        emit: suspend (GenerationChunk) -> Unit,
    ) {
        val modelSpec = RobinModels.lookup(spec.model.name)
            ?: throw GatewayFailure(404, "Unknown Robin model: ${spec.model.name}")
        val accounts = state.snapshot.robinAccounts
        if (accounts.isEmpty()) throw GatewayFailure(503, "尚未授权 Robin 账号，请在「设置 → Robin 渠道」添加。")
        val eligible = accounts.filter { it.available && RobinModels.tierAllows(it.tier, modelSpec.minTier) }
        if (eligible.isEmpty()) {
            val anyUsable = accounts.any { it.available }
            throw GatewayFailure(
                if (anyUsable) 403 else 503,
                if (anyUsable) "当前 Robin 账号订阅档位不支持 ${spec.model.id}（需要 ${modelSpec.minTier} 或更高）。"
                else "Robin 账号均未授权或授权已失效，请重新授权。",
            )
        }
        val (prompt, system) = buildRobinPrompt(body)
        if (prompt.isBlank()) throw GatewayFailure(400, "Robin 渠道仅支持文本内容。")
        val config = state.snapshot.config
        val headerTimeout = headerTimeoutSeconds ?: config.robinHeaderTimeoutSeconds.toLong()
        val idleTimeout = streamIdleTimeoutSeconds ?: config.streamIdleTimeoutSeconds.toLong()
        val thinking = robinThinkingLevel(modelSpec, body)
        // Upstream never reports token counts; estimate like Robin2API (bytes / 4) so records/API usage are populated.
        val inputTokens = estimateRobinTokens(if (system.isEmpty()) prompt else "$system\n\n$prompt")
        val start = Math.floorMod(cursor.getAndIncrement(), eligible.size)
        val ordered = (eligible.drop(start) + eligible.take(start))
            .sortedBy { runtimeOf(it.id).cooldownUntil }
        var lastFailure: GatewayFailure? = null
        var activeId: String? = null
        var emittedAny = false
        for ((attemptIndex, account) in ordered.withIndex()) {
            if (attemptIndex >= MAX_ATTEMPTS) break
            val rt = runtimeOf(account.id)
            val label = account.displayLabel
            trace.update {
                it.copy(
                    accountId = account.id,
                    accountLabel = "${RobinModels.DISPLAY_CHANNEL} · $label",
                    channel = RobinModels.CHANNEL,
                    tier = AccountTier.fromRawOrLegacy(account.tier),
                    switchCount = if (activeId != null && activeId != account.id) maxOf(it.switchCount, attemptIndex) else it.switchCount,
                    livePhase = "waiting",
                )
            }
            if (activeId != account.id) {
                trace.event(if (activeId == null) "选中渠道" else "切换账号", "${RobinModels.DISPLAY_CHANNEL} · $label")
                activeId = account.id
            }
            rt.uses++
            logs.log("Robin", "${spec.requestId} → $label · ${spec.model.id}，第 ${attemptIndex + 1} 条路由", LogLevel.DEBUG)
            val sink: suspend (GenerationChunk) -> Unit = { chunk -> emittedAny = true; emit(chunk) }
            try {
                attempt(account, rt, modelSpec, prompt, system, thinking, inputTokens, spec.requestId, trace, sink,
                    headerTimeout, idleTimeout)
                rt.cooldownUntil = 0L
                rt.lastError = ""
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (auth: AuthFailure) {
                if (emittedAny) throw GatewayFailure(502, "Robin 授权在生成过程中失效：${auth.message.orEmpty().takeUtf16Safe(160)}")
                rt.errors++
                rt.lastError = auth.message.orEmpty().takeUtf16Safe(200)
                updateAccount(account.id) { it.copy(signedIn = false, loginRequired = true) }
                lastFailure = GatewayFailure(503, "Robin 账号「$label」授权已失效，请在「设置 → Robin 渠道」重新授权。")
                trace.attemptFailed(label, "授权失效")
            } catch (retry: RetryableFailure) {
                if (emittedAny) throw GatewayFailure(502, "Robin 上游中断：${retry.reason}")
                val cooldown = if (retry.usageLimit || retry.status == 429) 60_000L else 15_000L
                rt.errors++
                rt.cooldownUntil = System.currentTimeMillis() + cooldown
                rt.lastError = retry.reason.takeUtf16Safe(200)
                lastFailure = GatewayFailure(
                    if (retry.status == 429) 429 else 502,
                    if (retry.usageLimit) "Robin 账号「$label」${retry.reason}" else "Robin 上游错误：${retry.reason.takeUtf16Safe(300)}",
                )
                trace.attemptFailed(label, retry.reason.takeUtf16Safe(120))
                logs.log("Robin", "$label 第 ${attemptIndex + 1} 条路由失败：${retry.reason.takeUtf16Safe(160)}", LogLevel.WARN)
            } catch (failure: GatewayFailure) {
                if (emittedAny) throw failure
                lastFailure = failure
                trace.attemptFailed(label, failure.message.orEmpty().takeUtf16Safe(120))
            } catch (error: IOException) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val detail = if (error is SocketTimeoutException) "生成中途超过 ${idleTimeout}s 没有新内容（可能仍在思考或上游卡住），连接已中断" else error.message ?: error.javaClass.simpleName
                if (emittedAny) throw GatewayFailure(502, "Robin 上游连接中断：$detail")
                rt.errors++
                rt.cooldownUntil = System.currentTimeMillis() + 15_000L
                rt.lastError = detail.takeUtf16Safe(200)
                lastFailure = GatewayFailure(502, "Robin 上游连接失败：$detail")
                trace.attemptFailed(label, error.message.orEmpty().takeUtf16Safe(120))
                logs.log("Robin", "$label 连接失败：${error.message ?: error.javaClass.simpleName}", LogLevel.WARN)
            }
        }
        throw lastFailure ?: GatewayFailure(502, "Robin 上游请求失败")
    }


    private suspend fun attempt(
        account: RobinAccount,
        rt: AccountRuntime,
        model: RobinModels.Spec,
        prompt: String,
        system: String,
        thinking: Int,
        inputTokens: Long,
        requestId: String,
        trace: InvocationTrace,
        emit: suspend (GenerationChunk) -> Unit,
        headerTimeout: Long,
        idleTimeout: Long,
    ) {
        var token = ensureToken(account, force = false)
        var refreshed = false
        var termsRetried = false
        while (true) {
            val wire = RobinWire.turnRequest(
                userText = prompt,
                systemText = system,
                modeCategory = model.modeCategory,
                thinkingLevel = if (model.modeCategory == null) null else thinking,
            )
            val request = Request.Builder().url("${origin.trimEnd('/')}$RPC_PROCESS_QUERY")
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/grpc")
                .header("TE", "trailers")
                .header("Grpc-Timeout", "600000m")
                .header("User-Agent", RobinWire.USER_AGENT)
                .post(wire.toRequestBody(GRPC_MEDIA_TYPE))
                .build()
            val call = http.newBuilder().readTimeout(idleTimeout, TimeUnit.SECONDS).build().newCall(request)
            val response = withTimeoutOrNull(headerTimeout * 1000L) { call.awaitRobin() }
                ?: throw IOException("等待 Robin 上游响应头超时（${headerTimeout}s 内未收到响应头）")
            trace.headersReceived(response.code)
            // 客户端中断时立刻取消上游调用，阻塞的 gRPC 流读取会马上返回，而不是等下一帧或空闲超时。
            val cancelWatcher = CoroutineScope(currentCoroutineContext()).launch(cleanupDispatcher, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { call.cancel() }
                }
            }
            try {
                val status = response.grpcStatus()
                val message = response.grpcMessage()
                logs.log(
                    "Robin",
                    "上游响应 HTTP ${response.code} ct=${response.header("content-type")} grpc-status=${status ?: "header无"} msg=${message.take(120)}",
                    LogLevel.DEBUG,
                )
                if (response.code == 401 || response.code == 403 || status == 16 || status == 7) {
                    if (!refreshed) {
                        refreshed = true
                        token = ensureToken(account, force = true)
                        continue
                    }
                    throw AuthFailure(message.ifBlank { "HTTP ${response.code}" })
                }
                if ((response.code == 412 || status == 9) && !termsRetried) {
                    termsRetried = true
                    if (acceptTerms(token)) continue
                    throw GatewayFailure(412, "Robin 账号尚未同意 Google 服务条款，自动确认失败${message.takeIf(String::isNotBlank)?.let { "：$it" }.orEmpty()}")
                }
                if (response.code == 429 || status == 8) {
                    throw RetryableFailure(429, message.ifBlank { "请求过于频繁或额度已用尽" }, usageLimit = true)
                }
                if (!response.isSuccessful) throw RetryableFailure(response.code, "HTTP ${response.code}${message.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()}")
                if (status != null && status != 0) throw RetryableFailure(502, "gRPC status $status${message.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()}")
                val input = response.body?.byteStream() ?: throw RetryableFailure(502, "Robin 上游返回空流")
                val decoder = RobinGrpcDecoder()
                val buffer = ByteArray(16 * 1024)
                var rawSeen = ""
                var emitted = false
                var completed = false
                var completeness = false
                var framesCorrupt = false
                var streamTimeLimit = false
                var conversationId = ""
                var quotaDepleted = false
                val started = System.currentTimeMillis()
                var totalBytes = 0
                var totalFrames = 0
                var decodedFrames = 0
                var firstFrameHex = ""
                while (true) {
                    // After the completion marker, keep draining briefly so trailing frames are not cut off,
                    // while avoiding a long hang when the upstream leaves the HTTP/2 stream open.
                    val read = if (completed || completeness) {
                        val task = drainReads.submit<Int> { runCatching { input.read(buffer) }.getOrElse { -2 } }
                        try {
                            task.get(COMPLETE_DRAIN_GRACE_MS, TimeUnit.MILLISECONDS)
                        } catch (_: TimeoutException) {
                            logs.log("Robin", "${requestId} 完成标记后 ${COMPLETE_DRAIN_GRACE_MS}ms 内无更多数据，结束读取", LogLevel.DEBUG)
                            call.cancel()
                            break
                        } catch (_: ExecutionException) {
                            -2
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    } else {
                        input.read(buffer)
                    }
                    if (read < 0) break
                    if (read == 0) continue
                    if (System.currentTimeMillis() - started > MAX_STREAM_MILLIS) {
                        streamTimeLimit = true
                        break
                    }
                    totalBytes += read
                    val frames = decoder.feed(buffer.copyOf(read))
                    for (frame in frames) {
                        totalFrames++
                        if (firstFrameHex.isEmpty() && frame.isNotEmpty()) {
                            firstFrameHex = frame.take(48).joinToString("") { "%02x".format(it) }
                        }
                        val decoded = RobinWire.decodeGenerate(frame)
                        if (decoded != null) decodedFrames++
                        if (decoded == null) continue
                        if (decoded.conversationId.isNotBlank()) conversationId = decoded.conversationId
                        if (decoded.completenessState == 2) completeness = true
                        decoded.downgradeCode?.let { code ->
                            if (code != 0 && code !in setOf(8)) quotaDepleted = true
                        }
                        val text = decoded.text
                        if (text != null) {
                            val delta = RobinWire.revisedDelta(rawSeen, text)
                            rawSeen = text
                            if (delta.isNotEmpty()) {
                                emitted = true
                                val chunk = GenerationChunk(
                                    parts = listOf(objectOf("text" to JsonPrimitive(delta) as JsonElement)),
                                    responseId = conversationId.takeIf(String::isNotBlank),
                                )
                                trace.observe(chunk)
                                emit(chunk)
                            }
                        }
                        if (decoded.completed) completed = true
                    }
                }
                if (!completed) {
                    try {
                        decoder.finish()
                    } catch (_: IllegalArgumentException) {
                        if (!completeness) framesCorrupt = true
                    }
                }
                // gRPC errors can surface only in HTTP/2 trailers after an HTTP 200 header, even after text has streamed.
                val tailStatus = if (completed) null else {
                    runCatching { response.trailers()["grpc-status"]?.trim() }.getOrNull()
                        ?: response.header("grpc-status")?.trim()
                }
                val tailMessage = (runCatching { response.trailers()["grpc-message"] }.getOrNull()
                    ?: response.header("grpc-message"))
                    ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }.orEmpty()
                logs.log(
                    "Robin",
                    "${requestId} 流结束 bytes=$totalBytes frames=$totalFrames decoded=$decodedFrames chars=${rawSeen.length} completed=$completed completeness=$completeness trailer-status=${tailStatus ?: "无"} trailer-msg=${tailMessage.take(160)}",
                    LogLevel.DEBUG,
                )
                if (!emitted) {
                    logs.log(
                        "Robin",
                        "空响应诊断 bytes=$totalBytes frames=$totalFrames decoded=$decodedFrames conv=$conversationId quota=$quotaDepleted trailer-status=$tailStatus trailer-msg=${tailMessage.take(160)} firstFrame=$firstFrameHex",
                        LogLevel.WARN,
                    )
                    // Some Google gRPC errors only arrive in HTTP/2 trailers after an HTTP 200 header.
                    val code = tailStatus.orEmpty()
                    val detail = tailMessage
                    when (code) {
                        "9" -> {
                            if (!termsRetried) {
                                termsRetried = true
                                if (acceptTerms(token)) continue
                            }
                            throw GatewayFailure(412, "Robin 账号尚未同意 Google 服务条款，自动确认失败${detail.takeIf(String::isNotBlank)?.let { "：$it" }.orEmpty()}")
                        }
                        "7", "16" -> {
                            if (!refreshed) {
                                refreshed = true
                                token = ensureToken(account, force = true)
                                continue
                            }
                            throw AuthFailure(detail.ifBlank { "gRPC $code" })
                        }
                        "8" -> throw RetryableFailure(429, detail.ifBlank { "请求过于频繁或额度已用尽" }, usageLimit = true)
                        "", "0" -> Unit
                        else -> throw RetryableFailure(502, detail.ifBlank { "gRPC $code" })
                    }
                }
                if (emitted && tailStatus != null && tailStatus != "0") {
                    val reason = "gRPC $tailStatus${tailMessage.takeIf(String::isNotBlank)?.let { "：${it.takeUtf16Safe(160)}" }.orEmpty()}"
                    logs.log("Robin", "${requestId} 上游在输出中途返回错误，已输出 ${rawSeen.length} 字符，标记失败：$reason", LogLevel.WARN)
                    when (tailStatus) {
                        "8" -> throw GatewayFailure(429, "Robin 账号额度已用尽或触发限流，回答已中断（$reason）")
                        "9" -> throw GatewayFailure(412, "Robin 账号需确认 Google 服务条款，回答已中断（$reason）")
                        "7", "16" -> throw AuthFailure("Robin 授权在输出过程中失效（$reason）")
                        else -> throw GatewayFailure(502, "Robin 上游在输出过程中中断（$reason），回答可能不完整，请重试。")
                    }
                }
                if (streamTimeLimit) {
                    if (!emitted) throw RetryableFailure(502, "Robin 上游生成超过 10 分钟上限")
                    throw GatewayFailure(502, "Robin 上游生成超过 10 分钟上限，回答已中止，可能不完整。")
                }
                if (framesCorrupt) {
                    if (!emitted) throw RetryableFailure(502, "Robin 上游响应帧不完整")
                    throw GatewayFailure(502, "Robin 上游响应帧不完整，回答可能被截断，请重试。")
                }
                if (emitted && !completed && !completeness) {
                    logs.log(
                        "Robin",
                        "${requestId} 上游流结束但未见 completed/completeness 标记（已输出 ${rawSeen.length} 字符，trailer-status=${tailStatus ?: "无"}）",
                        LogLevel.WARN,
                    )
                } else if (emitted && !completed && completeness) {
                    logs.log("Robin", "${requestId} 上游以 completeness=2 完成（已输出 ${rawSeen.length} 字符）", LogLevel.DEBUG)
                }
                if (quotaDepleted && !emitted) throw RetryableFailure(429, "该模型额度已用尽（降级标记）", usageLimit = true)
                if (!emitted) throw RetryableFailure(502, "Robin 上游返回了空响应")
                val outputTokens = estimateRobinTokens(rawSeen)
                val usage = Usage(input = inputTokens, output = outputTokens, total = Usage.count(inputTokens, outputTokens))
                val finish = GenerationChunk(finish = "STOP", usage = usage, responseId = conversationId.takeIf(String::isNotBlank))
                trace.observe(finish)
                emit(finish)
                if (conversationId.isNotBlank()) {
                    runCatching { unary(token, RPC_DELETE_CONVERSATION, RobinWire.deleteConversationRequest(conversationId), 5) }
                }
                return
            } finally {
                cancelWatcher.cancel()
                response.close()
            }
        }
    }

    /**
     * 组装 Robin 主请求文本。
     * 上游 Robin 的 protobuf 字段 29（systemText）对超长系统指令容易截断或弱化，
     * 导致角色卡/世界书/写作规则丢失（模型回复「未提供角色卡/前文剧情」）。
     * 按 Robin2API 参考实现把系统指令与对话一起拼入主请求文本（字段 1），systemText 留空。
     */
    internal fun buildRobinPrompt(body: JsonObject): Pair<String, String> {
        fun partsText(parts: List<JsonElement>): String = parts.mapNotNull { it["text"].text }.joinToString("")
        val system = partsText(body["systemInstruction"]["parts"].items).trim()
        val messages = body["contents"].items.mapNotNull { content ->
            val text = partsText(content["parts"].items).trim()
            if (text.isEmpty()) null else (content["role"].text ?: "user") to text
        }
        if (messages.isEmpty()) return system to ""
        val dialogue = if (messages.size == 1 && messages[0].first == "user") messages[0].second
        else messages.joinToString("\n") { (role, text) -> (if (role == "model") "Assistant: " else "User: ") + text }
        val prompt = if (system.isEmpty()) dialogue else "[System Instructions]\n$system\n\n$dialogue"
        return prompt to ""
    }

    private fun robinThinkingLevel(model: RobinModels.Spec, body: JsonObject): Int {
        if (!model.reasoning) return 0
        val config = body["generationConfig"]["thinkingConfig"]
        val level = config["thinkingLevel"].text?.trim()?.uppercase(Locale.ROOT)
        val budget = config["thinkingBudget"].integer
        if (level == "MINIMAL" || level == "NONE" || budget == 0) return 0
        if (level == "LOW") return 1
        return 2
    }

    companion object {
        const val ROBIN_ORIGIN = "https://robinfrontend-pa.googleapis.com"
        internal const val RPC_PROCESS_QUERY = "/assistant.mobile.robin.RobinService/ProcessQuery"
        internal const val RPC_GET_USER_STATUS = "/assistant.mobile.robin.RobinService/GetUserStatus"
        internal const val RPC_GET_TERMS_VERSION = "/assistant.mobile.robin.RobinService/GetTermsOfServiceVersion"
        internal const val RPC_ACCEPT_TERMS = "/assistant.mobile.robin.RobinService/AcceptTermsOfService"
        internal const val RPC_DELETE_CONVERSATION = "/assistant.mobile.robin.RobinService/DeleteConversation"
        private const val MAX_ATTEMPTS = 3
        private const val MAX_STREAM_MILLIS = 10 * 60_000L
        private const val COMPLETE_DRAIN_GRACE_MS = 800L
        private val GRPC_MEDIA_TYPE = "application/grpc".toMediaType()
    }
}

/** OkHttp 读超时兜底（秒）；流超时按请求用「流空闲」设置值重建客户端。 */
private const val ROBIN_READ_BACKSTOP_SECONDS = 600L

/**
 * Token estimate for the Robin channel (upstream does not report usage).
 * Mirrors Robin2API's estimateTokens: UTF-8 byte length / 4, rounded up, 0 for empty text.
 */
internal fun estimateRobinTokens(text: String): Long {
    if (text.isEmpty()) return 0L
    return ((text.toByteArray(Charsets.UTF_8).size + 3) / 4).coerceAtLeast(1).toLong()
}

private fun Response.grpcStatus(): Int? =
    (header("grpc-status") ?: runCatching { trailers()["grpc-status"] }.getOrNull())?.trim()?.toIntOrNull()

private fun Response.grpcMessage(): String {
    val raw = header("grpc-message") ?: runCatching { trailers()["grpc-message"] }.getOrNull() ?: return ""
    return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).take(200)
}

private suspend fun Call.awaitRobin(): Response = kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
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
