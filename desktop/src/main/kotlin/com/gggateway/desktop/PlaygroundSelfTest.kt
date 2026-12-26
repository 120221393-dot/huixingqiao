package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.AuthRequiredFailure
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.GatewayFailure
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * Playground（pg-）离线自检（不访问 Google、不启动 Chromium）：
 * - DesktopAccountSigner 已接管账号签名、能从 JAR Cookie 构造请求物料；
 * - 站点 Key 资源与 Chromium UA 已打包；
 * - Set-Cookie 回写账号 Cookie Jar；
 * - 空 Cookie 账号抛出 AuthRequiredFailure，非 JAR 账号抛出 400。
 */
internal fun runPlaygroundSelfTest(resultFile: File?) {
    val lines = mutableListOf<String>()
    fun emit(line: String) {
        lines += line
        println(line)
        runCatching { resultFile?.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8) }
    }
    var ok = true
    fun check(name: String, condition: Boolean, detail: String = ""): Boolean {
        emit("PG_SELFTEST $name=" + (if (condition) "ok" else "FAIL") + if (detail.isBlank()) "" else " ($detail)")
        if (!condition) ok = false
        return condition
    }

    val runtime = DesktopRuntime()
    val accountId = "pg-selftest-${System.nanoTime()}"
    try {
        val signer = runtime.signer
        val ua = runtime.chromium.chromiumUserAgent()
        emit("PG_SELFTEST ua=" + ua.take(120))
        check("ua.chromium", ua.contains("Chrome/135"))

        val dummy = Account(
            id = accountId,
            label = "pg-selftest",
            profileId = accountId,
            enabled = true,
            signedIn = true,
            cookieSource = AccountCookieSource.JAR,
            storedCookies = listOf(CookieSeed("SAPISID", "value-1", ".google.com", "/", null, true)),
        )
        check("supports", signer.supportsAccount(dummy))

        runBlocking {
            val material = signer.material(dummy, allowOffline = true)
            check(
                "material.cookies",
                material.upstreamCookies.contains("SAPISID=value-1") && material.studioCookies.contains("SAPISID=value-1"),
                "upstream=${material.upstreamCookies.take(60)}",
            )
            check("material.sitekey", material.apiKey.isNotBlank(), "len=${material.apiKey.length}")
            check("material.ua", material.userAgent == ua)

            // 写入账号后验证 Set-Cookie 回写 JAR
            runtime.state.update { it.copy(accounts = it.accounts + dummy.copy(storedCookies = emptyList())) }
            signer.acceptCookies(dummy, "https://aistudio.google.com/", listOf("SID=abc123; Path=/; Domain=.google.com; Secure; HttpOnly"))
            val stored = runtime.state.account(accountId)?.storedCookies.orEmpty()
            check("cookies.accept", stored.any { it.name == "SID" && it.content == "abc123" }, "count=${stored.size}")

            // 空 Cookie -> AuthRequiredFailure
            runtime.state.updateAccount(accountId, null) { it.copy(storedCookies = emptyList()) }
            val latest = runtime.state.account(accountId) ?: dummy
            val noCookies = runCatching { signer.sign(latest, "digest", false, "") }
            check(
                "sign.requiresLogin",
                noCookies.isFailure && noCookies.exceptionOrNull() is AuthRequiredFailure,
                noCookies.exceptionOrNull()?.message?.take(60).orEmpty(),
            )

            // 非 JAR 账号 -> 400（使用不在 state 中的 id，避免被已保存的 JAR 账号覆盖）
            val wrongSource = runCatching {
                signer.sign(latest.copy(id = "$accountId-profile", cookieSource = AccountCookieSource.PROFILE), "digest", false, "")
            }
            val failure = wrongSource.exceptionOrNull() as? GatewayFailure
            check("sign.rejectsNonJar", wrongSource.isFailure && failure?.status == 400, failure?.message?.take(60).orEmpty())
        }
    } catch (error: Throwable) {
        ok = false
        emit("PG_SELFTEST ERROR ${error.javaClass.simpleName}: ${error.message}")
        error.printStackTrace()
    } finally {
        runBlocking {
            runCatching {
                runtime.state.update { current -> current.copy(accounts = current.accounts.filterNot { it.id == accountId }) }
            }
        }
        runCatching { runtime.shutdown() }
    }
    emit(if (ok) "PG_SELFTEST OK" else "PG_SELFTEST FAIL")
    kotlin.system.exitProcess(if (ok) 0 else 1)
}
