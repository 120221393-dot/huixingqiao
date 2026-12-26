package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountSigner
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.SessionMaterial
import com.gggateway.gateway.SignedRequest

/**
 * 桌面端账号签名器。
 *
 * `pg-`（Playground）渠道依赖浏览器环境执行 Google AI Studio 的 WAA 签名脚本并读取登录态 Cookie。
 * 桌面版暂未内置该浏览器桥接（需要内嵌 Chromium），因此不支持 `pg-` 账号；
 * `ai-` / `ver-` / `rb-` 三个渠道不经过这里，已在桌面版可用。
 */
internal class DesktopAccountSigner : AccountSigner {
    private val message = "桌面版暂未支持 Playground 渠道（需要内嵌 Chromium 完成 Google 登录与 WAA 签名），可使用 ai- / ver- / rb- 渠道。"

    override fun supportsAccount(account: Account): Boolean = false

    override suspend fun material(account: Account): SessionMaterial = throw GatewayFailure(501, message)

    override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String): SignedRequest =
        throw GatewayFailure(501, message)

    override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = Unit

    override suspend fun acceptCookies(account: Account, url: String, headers: List<String>, allowOffline: Boolean) = Unit
}
