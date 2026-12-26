package com.gggateway.desktop

import com.gggateway.gateway.RobinOAuth
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicReference

/**
 * Robin 渠道（rb-）离线自检：
 * - 校验 OAuth 客户端凭据已打包（client id / secret 非空且格式正确）；
 * - 在本地起 mock 令牌 / userinfo 服务，走完整 PKCE 流程：
 *   begin → 生成授权链接 → 解析回调 code → complete 换令牌 → refresh 刷新 → identity 读取账号信息；
 * - 校验错误回调（state 不匹配 / access_denied）会被拒绝；
 * - 探测真实 Google 端点是否可达（仅报告，不作为失败条件）。
 * 不访问真实 Google，不会产生真实授权。
 */
internal fun runRobinSelfTest(resultFile: File?) {
    val lines = mutableListOf<String>()
    fun emit(line: String) {
        lines += line
        println(line)
        runCatching { resultFile?.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8) }
    }
    var ok = true
    fun check(name: String, condition: Boolean, detail: String = ""): Boolean {
        emit("ROBIN_SELFTEST $name=" + (if (condition) "ok" else "FAIL") + if (detail.isBlank()) "" else " ($detail)")
        if (!condition) ok = false
        return condition
    }

    var server: HttpServer? = null
    try {
        val clientId = RobinOAuth.CLIENT_ID
        val clientSecret = RobinOAuth.CLIENT_SECRET
        check("client_id.present", clientId.isNotBlank() && clientId.endsWith(".apps.googleusercontent.com"), "len=${clientId.length}")
        check("client_secret.present", clientSecret.isNotBlank(), "len=${clientSecret.length}")

        val tokenRequests = AtomicReference<JSONObject>(JSONObject())
        val mock = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server = mock
        mock.createContext("/token") { exchange ->
            val form = parseForm(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
            val grant = form["grant_type"].orEmpty()
            tokenRequests.set(
                JSONObject()
                    .put("grant_type", grant)
                    .put("client_id", form["client_id"].orEmpty())
                    .put("redirect_uri", form["redirect_uri"].orEmpty())
                    .put("code", form["code"].orEmpty())
                    .put("code_verifier", form["code_verifier"].orEmpty())
                    .put("refresh_token", form["refresh_token"].orEmpty())
                    .put("client_secret_present", form["client_secret"].orEmpty().isNotBlank()),
            )
            val body = when {
                grant == "authorization_code" && form["code"] == "mock-code" && form["code_verifier"].orEmpty().isNotBlank() -> JSONObject()
                    .put("access_token", "mock-access-1")
                    .put("expires_in", 3600)
                    .put("refresh_token", "mock-refresh-1")
                    .put("scope", "openid email profile")
                    .put("token_type", "Bearer")
                    .toString()
                grant == "refresh_token" && form["refresh_token"] == "mock-refresh-1" -> JSONObject()
                    .put("access_token", "mock-access-2")
                    .put("expires_in", 1800)
                    .put("scope", "openid email profile")
                    .put("token_type", "Bearer")
                    .toString()
                else -> null
            }
            if (body != null) respond(exchange, 200, body)
            else respond(exchange, 400, JSONObject().put("error", "invalid_grant").toString())
        }
        mock.createContext("/userinfo") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            if (auth == "Bearer mock-access-1" || auth == "Bearer mock-access-2") {
                respond(exchange, 200, JSONObject().put("email", "robin-test@example.com").put("sub", "1234567890").put("name", "Robin Test").toString())
            } else {
                respond(exchange, 401, JSONObject().put("error", "invalid_token").toString())
            }
        }
        mock.start()
        val base = "http://127.0.0.1:${mock.address.port}"
        val tokenUrl = "$base/token"
        val userInfoUrl = "$base/userinfo"

        runBlocking {
            val session = RobinOAuth.begin()
            val authUrl = session.authUrl
            check(
                "begin.url",
                authUrl.startsWith(RobinOAuth.AUTH_URL + "?") &&
                    authUrl.contains("client_id=") &&
                    authUrl.contains("redirect_uri=") &&
                    authUrl.contains("code_challenge=") &&
                    authUrl.contains("code_challenge_method=S256") &&
                    authUrl.contains("state="),
                "len=${authUrl.length}",
            )
            check("begin.redirect", session.redirectUri == "http://127.0.0.1:${RobinOAuth.REDIRECT_PORT}", session.redirectUri)

            // 1) 正常回调换令牌
            val callback = "http://127.0.0.1:${RobinOAuth.REDIRECT_PORT}/?state=${session.state}&code=mock-code&scope=email"
            val tokens = RobinOAuth.complete(session, callback, tokenUrl = tokenUrl)
            val exchange1 = tokenRequests.get()
            check("complete.tokens", tokens.accessToken == "mock-access-1" && tokens.refreshToken == "mock-refresh-1" && tokens.expiresInSeconds == 3600L)
            check(
                "complete.form",
                exchange1.optString("grant_type") == "authorization_code" &&
                    exchange1.optString("code") == "mock-code" &&
                    exchange1.optString("code_verifier") == session.verifier &&
                    exchange1.optString("redirect_uri") == session.redirectUri &&
                    exchange1.optString("client_id") == clientId &&
                    exchange1.optBoolean("client_secret_present"),
            )

            // 2) refresh
            val refreshed = RobinOAuth.refresh(tokens.refreshToken, tokenUrl = tokenUrl)
            check("refresh.token", refreshed.accessToken == "mock-access-2" && refreshed.expiresInSeconds == 1800L)
            check("refresh.form", tokenRequests.get().optString("refresh_token") == "mock-refresh-1")

            // 3) identity（旧令牌可用，刷新后的新令牌也可用）
            val identity1 = RobinOAuth.identity(tokens.accessToken, userInfoUrl)
            val identity2 = RobinOAuth.identity(refreshed.accessToken, userInfoUrl)
            check("identity.email", identity1.email == "robin-test@example.com" && identity2.email == "robin-test@example.com", identity1.email)

            // 4) 错误回调
            val badState = runCatching {
                RobinOAuth.complete(session, "http://127.0.0.1:${RobinOAuth.REDIRECT_PORT}/?state=wrong&code=mock-code", tokenUrl = tokenUrl)
            }
            check("reject.state", badState.isFailure && badState.exceptionOrNull()?.message?.contains("state") == true)
            val denied = runCatching {
                RobinOAuth.complete(session, "http://127.0.0.1:${RobinOAuth.REDIRECT_PORT}/?error=access_denied&state=${session.state}", tokenUrl = tokenUrl)
            }
            check("reject.denied", denied.isFailure && denied.exceptionOrNull()?.message?.contains("取消") == true)
            val badToken = runCatching { RobinOAuth.identity("wrong-token", userInfoUrl) }
            check("reject.userinfo", badToken.isFailure)
        }

        val accountsReachable = tcpReachable("accounts.google.com", 443, 3000)
        val tokenReachable = tcpReachable("www.googleapis.com", 443, 3000)
        emit("ROBIN_SELFTEST network.accounts.google.com=$accountsReachable network.www.googleapis.com=$tokenReachable")
        emit("ROBIN_SELFTEST auth_url=" + runCatching { RobinOAuth.begin().authUrl }.getOrDefault(""))
        if (!accountsReachable || !tokenReachable) {
            emit("ROBIN_SELFTEST live.oauth=SKIPPED (当前网络无法直连 Google，真实浏览器授权需先开启可用代理或换网络)")
        }
    } catch (error: Throwable) {
        ok = false
        emit("ROBIN_SELFTEST ERROR ${error.javaClass.simpleName}: ${error.message}")
        error.printStackTrace()
    } finally {
        runCatching { server?.stop(0) }
    }
    emit(if (ok) "ROBIN_SELFTEST OK" else "ROBIN_SELFTEST FAIL")
    kotlin.system.exitProcess(if (ok) 0 else 1)
}

private fun parseForm(body: String): Map<String, String> =
    body.split('&').filter { it.isNotEmpty() }.associate { pair ->
        val idx = pair.indexOf('=')
        val key = if (idx < 0) pair else pair.substring(0, idx)
        val value = if (idx < 0) "" else pair.substring(idx + 1)
        runCatching { URLDecoder.decode(key, "UTF-8") }.getOrDefault(key) to
            runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
    }

private fun respond(exchange: HttpExchange, status: Int, json: String) {
    val bytes = json.toByteArray(Charsets.UTF_8)
    exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
}

private fun tcpReachable(host: String, port: Int, timeoutMs: Int): Boolean = runCatching {
    Socket().use { socket ->
        socket.connect(InetSocketAddress(InetAddress.getByName(host), port), timeoutMs)
        true
    }
}.getOrDefault(false)
