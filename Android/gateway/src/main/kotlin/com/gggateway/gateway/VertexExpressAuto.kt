package com.gggateway.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One Google Cloud Express Mode project plus its default API key (`AQ.` prefix). */
data class ExpressProject(
    val apiKey: String,
    val projectId: String,
    val projectNumber: String = "",
    val tier: String = "",
    val region: String = "",
    val createTime: String = "",
)

/** Outcome of the automatic acquire pipeline: either an existing project was read or a new one was signed up. */
data class ExpressAcquireResult(
    val project: ExpressProject,
    val reused: Boolean,
    val region: String,
)

/**
 * Per-region outcome recorded while [VertexExpressAutoClient.acquire] walks the supported regions.
 * [eligibility] holds the Google value (`INELIGIBLE`, `ELIGIBLE`, `IN_SCOPE`, `ELIGIBILITY_CHECK_FAILED`, …);
 * [detail] carries the service error when the eligibility call or the sign-up itself failed.
 */
data class ExpressRegionCheck(
    val region: String,
    val eligibility: String,
    val detail: String = "",
)

class VertexExpressAutoException(
    message: String,
    val status: Int? = null,
    val regions: List<ExpressRegionCheck> = emptyList(),
) : Exception(message)

/**
 * In-app port of the desktop `vertex-express-key` script (CC BY-NC-SA 4.0, Discord 892833326627426395):
 * a Google OAuth 2.0 authorization-code + PKCE flow that reads the account's existing Express Mode project
 * or checks eligibility / signs up a new one and returns its default API key.
 *
 * Only an online access token is requested (`access_type=online`); no refresh token is ever stored.
 */
object VertexExpressAuto {
    const val CLIENT_ID = "764086051850-6qr4p6gpi6hn506pt8ejuq83di341hur.apps.googleusercontent.com"
    const val CLIENT_SECRET = "d-FL95Q19q7MQmFpd7hHD0Ty"
    const val SCOPE = "https://www.googleapis.com/auth/cloud-platform"

    /**
     * Extra scope used only to read the Google account email (`oauth2/v3/userinfo`) so the Key card can
     * show which account produced an auto-extracted key. The flow still succeeds without it.
     */
    const val EMAIL_SCOPE = "https://www.googleapis.com/auth/userinfo.email"

    /** Scopes requested in the browser consent: Cloud Platform access plus read-only account email. */
    const val SCOPES = "$SCOPE $EMAIL_SCOPE"
    const val USERINFO_ENDPOINT = "https://www.googleapis.com/oauth2/v3/userinfo"
    const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    const val TERMS_URL = "https://cloud.google.com/terms/google-cloud-express"
    const val CLOUD_TERMS_URL = "https://console.cloud.google.com/terms"
    const val DOCS_URL = "https://docs.cloud.google.com/vertex-ai/generative-ai/docs/start/express-mode/overview"
    const val FAQ_URL = "https://cloud.google.com/resources/cloud-express-faqs"

    /** Supported Express Mode regions in the order the auto flow tries them. */
    val REGIONS: List<String> = listOf("us-central1", "europe-west1", "asia-southeast1")

    fun regionLabel(region: String): String = when (region) {
        "us-central1" -> "美国中部"
        "europe-west1" -> "欧洲（比利时）"
        "asia-southeast1" -> "亚洲（新加坡）"
        else -> region
    }

    enum class AuthPrompt {
        /** No `prompt` parameter: Google may answer without any UI when the browser already consented. */
        DEFAULT,
        /** Force the consent screen (first authorization). */
        CONSENT,
        /** Force the account chooser + consent (get a key for another Google account). */
        SELECT_ACCOUNT,
    }

    data class Pkce(val verifier: String, val challenge: String)

    fun pkce(): Pkce {
        val random = ByteArray(64).also { SecureRandom().nextBytes(it) }
        val verifier = base64Url(random)
        val challenge = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        return Pkce(verifier, challenge)
    }

    fun state(): String = base64Url(ByteArray(32).also { SecureRandom().nextBytes(it) })

    fun authUrl(
        redirectUri: String,
        state: String,
        codeChallenge: String,
        prompt: AuthPrompt = AuthPrompt.DEFAULT,
    ): String {
        val builder = AUTH_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", CLIENT_ID)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("scope", SCOPES)
            .addQueryParameter("code_challenge", codeChallenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("access_type", "online")
            .addQueryParameter("state", state)
        when (prompt) {
            AuthPrompt.DEFAULT -> Unit
            AuthPrompt.CONSENT -> builder.addQueryParameter("prompt", "consent")
            AuthPrompt.SELECT_ACCOUNT -> builder.addQueryParameter("prompt", "select_account consent")
        }
        return builder.build().toString()
    }

    private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * HTTP client for the Express Mode OAuth / provisioning APIs. Endpoints are injectable so unit tests can
 * point them at a local fake server; defaults are the real Google endpoints used by the desktop script.
 */
class VertexExpressAutoClient(
    private val http: OkHttpClient = defaultHttpClient(),
    private val tokenEndpoint: String = VertexExpressAuto.TOKEN_ENDPOINT,
    private val globalBase: String = "https://aiplatform.googleapis.com/v1beta1",
    private val regionalBase: (String) -> String = { region -> "https://$region-aiplatform.googleapis.com/v1beta1" },
    private val userInfoEndpoint: String = VertexExpressAuto.USERINFO_ENDPOINT,
    private val retries: Int = 1,
) {
    /** Exchanges an OAuth authorization code (with its PKCE verifier) for an online access token. */
    suspend fun exchangeCode(code: String, verifier: String, redirectUri: String): String {
        val form = FormBody.Builder()
            .add("client_id", VertexExpressAuto.CLIENT_ID)
            .add("client_secret", VertexExpressAuto.CLIENT_SECRET)
            .add("code", code)
            .add("code_verifier", verifier)
            .add("grant_type", "authorization_code")
            .add("redirect_uri", redirectUri)
            .build()
        val payload = requestJson(tokenEndpoint, "POST", form = form)
        val accessToken = payload["access_token"]?.text
        if (accessToken.isNullOrBlank()) throw VertexExpressAutoException("Google 没有返回访问令牌。")
        val scopes = payload["scope"]?.text.orEmpty().split(' ').filter { it.isNotEmpty() }
        if (scopes.isNotEmpty() && VertexExpressAuto.SCOPE !in scopes) {
            throw VertexExpressAutoException("Google 返回的授权范围不正确，已停止。")
        }
        return accessToken
    }

    /**
     * Best-effort lookup of the Google account email bound to [accessToken] via the userinfo endpoint.
     * Returns "" when the email scope was not granted or the request fails; callers keep going and fall
     * back to the "自动 · 项目 ID" marker.
     */
    suspend fun fetchEmail(accessToken: String): String {
        return try {
            val payload = requestJson(userInfoEndpoint, "GET", bearer = accessToken)
            payload["email"]?.text?.trim().orEmpty()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Reads the account's existing Express Mode project in [region] (including its default API key).
     * Returns null when no project exists (404); other failures throw.
     */
    suspend fun retrieveProject(accessToken: String, region: String): ExpressProject? {
        val payload = try {
            apiRequest(
                accessToken, region, "GET", "/vertexExpress:retrieveExpressProject",
                query = listOf("getDefaultApiKey" to "true"),
            )
        } catch (error: VertexExpressAutoException) {
            if (error.status == 404) return null
            throw error
        }
        val project = payload["expressProject"] as? JsonObject ?: return null
        if (project.isEmpty()) return null
        return parseProject(project, requireKey = true)
    }

    /** Server-side Express Mode eligibility check for [region]. */
    suspend fun checkEligibility(accessToken: String, region: String): String {
        val payload = apiRequest(accessToken, region, "GET", "/vertexExpress/Eligibility:check")
        return payload["eligibility"]?.text?.takeIf { it.isNotBlank() } ?: "ELIGIBILITY_STATUS_UNSPECIFIED"
    }

    /** Signs up a new Express Mode project in [region] (terms accepted by the caller) and returns it with its key. */
    suspend fun signUp(accessToken: String, region: String): ExpressProject {
        val body = buildJsonObject {
            put("region", region)
            put("tosAccepted", true)
            put("getDefaultApiKey", true)
        }
        val payload = apiRequest(accessToken, region, "POST", "/vertexExpress:signUp", body = body)
        if (payload.isEmpty()) throw VertexExpressAutoException("注册接口没有返回项目信息。")
        return parseProject(payload, requireKey = true)
            ?: throw VertexExpressAutoException("注册接口没有返回项目信息。")
    }

    /**
     * Fully automatic pipeline mirroring the desktop script but without interactive prompts:
     * 1) look for an existing Express project in every supported region (reuse it and its default key);
     * 2) otherwise walk the regions in order, check eligibility and sign up the first eligible region.
     * [onStage] receives human-readable progress updates.
     */
    suspend fun acquire(
        accessToken: String,
        regions: List<String> = VertexExpressAuto.REGIONS,
        onStage: (String) -> Unit = {},
    ): ExpressAcquireResult {
        for (region in regions) {
            onStage("正在读取 ${region}（${VertexExpressAuto.regionLabel(region)}）的已有 Express 项目…")
            val existing = try {
                retrieveProject(accessToken, region)
            } catch (error: VertexExpressAutoException) {
                if (error.status == 403 || error.status == 404) null else throw error
            }
            if (existing != null) {
                return ExpressAcquireResult(existing, reused = true, region = existing.region.ifBlank { region })
            }
        }
        val failures = mutableListOf<String>()
        val checks = mutableListOf<ExpressRegionCheck>()
        for (region in regions) {
            onStage("正在检查 ${region}（${VertexExpressAuto.regionLabel(region)}）的 Express Mode 资格…")
            val eligibility = try {
                checkEligibility(accessToken, region)
            } catch (error: VertexExpressAutoException) {
                checks += ExpressRegionCheck(region, "ELIGIBILITY_CHECK_FAILED", error.message.orEmpty())
                failures += "$region：${error.message}"
                continue
            }
            if (eligibility != "ELIGIBLE" && eligibility != "IN_SCOPE") {
                checks += ExpressRegionCheck(region, eligibility)
                failures += "$region：$eligibility"
                continue
            }
            onStage("资格通过（$region），正在创建 Express Mode 项目并提取 Key…")
            val project = try {
                signUp(accessToken, region)
            } catch (error: VertexExpressAutoException) {
                checks += ExpressRegionCheck(region, eligibility, error.message.orEmpty())
                failures += "$region：${error.message}"
                continue
            }
            return ExpressAcquireResult(project, reused = false, region = project.region.ifBlank { region })
        }
        throw VertexExpressAutoException(
            "未能在任何区域获取 Express 项目：${failures.joinToString("；")}",
            regions = checks,
        )
    }

    private fun parseProject(obj: JsonObject, requireKey: Boolean): ExpressProject? {
        if (obj.isEmpty()) return null
        val apiKey = obj["defaultApiKey"]?.text.orEmpty()
        val projectId = obj["projectId"]?.text.orEmpty()
        if (requireKey && (apiKey.isBlank() || projectId.isBlank())) {
            throw VertexExpressAutoException("服务没有返回 API Key 或项目 ID，请稍后重试。")
        }
        return ExpressProject(
            apiKey = apiKey,
            projectId = projectId,
            projectNumber = obj["projectNumber"]?.text.orEmpty(),
            tier = obj["tier"]?.text.orEmpty(),
            region = obj["region"]?.text.orEmpty(),
            createTime = obj["createTime"]?.text.orEmpty(),
        )
    }

    /** Mirrors the script: try the global host first, falling back to the regional host on 403/404 only. */
    private suspend fun apiRequest(
        accessToken: String,
        region: String,
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: JsonObject? = null,
    ): JsonObject {
        val bases = listOf(globalBase, regionalBase(region))
        var lastError: VertexExpressAutoException? = null
        for (base in bases) {
            val url = (base.trimEnd('/') + path).toHttpUrl().newBuilder().apply {
                query.forEach { (name, value) -> addQueryParameter(name, value) }
            }.build()
            try {
                return requestJson(url.toString(), method, bearer = accessToken, body = body)
            } catch (error: VertexExpressAutoException) {
                lastError = error
                if (error.status != 403 && error.status != 404) throw error
            }
        }
        throw lastError ?: VertexExpressAutoException("请求失败。")
    }

    private suspend fun requestJson(
        url: String,
        method: String = "GET",
        bearer: String? = null,
        form: FormBody? = null,
        body: JsonObject? = null,
    ): JsonObject {
        var attempt = 0
        while (true) {
            val builder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "vertex-express-key/1.0 (GGGateway)")
            if (bearer != null) builder.header("Authorization", "Bearer $bearer")
            val requestBody: RequestBody? = when {
                form != null -> form
                body != null -> gatewayJson.encodeToString(JsonObject.serializer(), body)
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
                method == "POST" -> ByteArray(0).toRequestBody(null)
                else -> null
            }
            builder.method(method, requestBody)
            try {
                val response = http.newCall(builder.build()).await()
                try {
                    val raw = response.body?.string().orEmpty()
                    if (response.code in 200..299) {
                        val payload = runCatching { parseJson(raw) }.getOrNull()
                        if (payload is JsonObject) return payload
                        throw VertexExpressAutoException("服务返回了无法解析的数据。", response.code)
                    }
                    if (response.code >= 500 && attempt < retries) {
                        attempt++
                        continue
                    }
                    val payload = runCatching { parseJson(raw) }.getOrNull()
                    throw VertexExpressAutoException(errorText(payload, raw), response.code)
                } finally {
                    response.close()
                }
            } catch (error: IOException) {
                if (attempt < retries) {
                    attempt++
                    continue
                }
                throw VertexExpressAutoException("网络请求失败：${error.message ?: error.javaClass.simpleName}，请检查网络后重试。")
            } catch (error: CancellationException) {
                throw error
            }
        }
    }

    private fun errorText(payload: JsonElement?, raw: String): String {
        if (payload is JsonObject) {
            val error = payload["error"]
            if (error is JsonObject) {
                val message = error["message"]?.text ?: error["status"]?.text
                if (!message.isNullOrBlank()) return message
            } else if (error is JsonPrimitive && error !is JsonNull && error.content.isNotBlank()) {
                return error.content
            }
            val description = payload["error_description"]?.text
            if (!description.isNullOrBlank()) return description
        }
        return raw.trim().take(800).ifEmpty { "服务未返回错误详情。" }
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

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
