package com.gggateway.desktop

import com.gggateway.desktop.proxy.ProxyConfig
import com.gggateway.desktop.proxy.ProxyGeoIp
import com.gggateway.gateway.GatewayPhase
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

private const val SAMPLE_CLASH = """
proxies:
  - name: "香港测试节点"
    type: ss
    server: 127.0.0.1
    port: 18388
    cipher: aes-128-gcm
    password: "test-password"
  - name: "日本测试节点"
    type: vmess
    server: 127.0.0.1
    port: 18443
    uuid: 11111111-2222-3333-4444-555555555555
    alterId: 0
    cipher: auto
    tls: false
proxy-groups:
  - name: "PROXY"
    type: select
    proxies: ["香港测试节点", "日本测试节点"]
rules:
  - DOMAIN-SUFFIX,google.com,PROXY
  - DOMAIN-SUFFIX,local,DIRECT
  - GEOIP,CN,DIRECT
  - MATCH,PROXY
"""

/** 无界面自检：网关启动 + /v1/models；代理订阅解析、配置生成与 sing-box check（如提供内核）。 */
internal fun runSelfTest() {
    val tmp = File(System.getProperty("java.io.tmpdir"), "hxq-desktop-selftest-${System.currentTimeMillis()}")
    tmp.mkdirs()
    System.setProperty("hxq.home", tmp.absolutePath)
    var ok = true
    val runtime = DesktopRuntime()
    try {
        runtime.startGateway()
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline && runtime.gateway.phase.value != GatewayPhase.RUNNING) {
            Thread.sleep(100)
        }
        val phase = runtime.gateway.phase.value
        println("SELFTEST gateway.phase=$phase error=${runtime.gatewayError.value}")
        if (phase != GatewayPhase.RUNNING) {
            ok = false
        } else {
            val cfg = runtime.state.snapshot.config
            val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
            val response = client.newCall(
                Request.Builder().url("http://127.0.0.1:${cfg.port}/v1/models")
                    .header("Authorization", "Bearer ${cfg.apiKey}").build(),
            ).execute()
            val body = response.body?.string().orEmpty()
            val data = runCatching { JSONObject(body).optJSONArray("data")?.length() ?: 0 }.getOrDefault(0)
            println("SELFTEST gateway.models http=${response.code} modelCount=$data body=${body.take(160)}")
            if (response.code != 200) ok = false
            // 未带 Key 应被拒绝
            val denied = client.newCall(Request.Builder().url("http://127.0.0.1:${cfg.port}/v1/models").build()).execute()
            println("SELFTEST gateway.noKey http=${denied.code}")
            denied.close()
            response.close()
        }

        // ---- 代理：订阅解析 + 配置生成 ----
        val parsed = ProxyConfig.parseSubscription(SAMPLE_CLASH)
        println("SELFTEST proxy nodes=${parsed.nodes.size} groups=${parsed.groups.size} rules=${parsed.rules.size}")
        if (parsed.nodes.size != 2) ok = false
        val geo = ProxyGeoIp.ensure(DesktopPaths.proxyDir)
        println("SELFTEST proxy geoip=${geo?.let { File(it).length() } ?: -1}")
        val sub = ProxySubscription(
            name = "selftest", url = "", nodes = parsed.nodes, groups = parsed.groups, rules = parsed.rules, dns = parsed.dns,
            selectedTag = parsed.nodes.first().tag,
        )
        val ruleConfig = DesktopSingBoxConfig.decorate(
            ProxyConfig.buildSingBoxConfig(sub.content, sub.effectiveMode, sub.selected?.tag, sub.autoSelect, geo),
            tun = true, mixedPort = 2080,
        )
        val globalConfig = DesktopSingBoxConfig.decorate(
            ProxyConfig.buildSingBoxConfig(sub.content, com.gggateway.desktop.proxy.ProxyMode.GLOBAL, sub.selected?.tag, false, geo),
            tun = true, mixedPort = 2080,
        )
        DesktopPaths.singBoxConfigFile.writeText(ruleConfig, Charsets.UTF_8)
        val tmpGlobal = File(tmp, "sing-box-global.json").apply { writeText(globalConfig, Charsets.UTF_8) }
        val root = JSONObject(ruleConfig)
        val inbounds = root.getJSONArray("inbounds")
        println("SELFTEST proxy configs ruleBytes=${ruleConfig.length} globalBytes=${globalConfig.length} inbounds=${inbounds.length()} firstType=${inbounds.getJSONObject(0).optString("type")}")

        val singBox = System.getenv("HXQ_SINGBOX_PATH")?.trim().orEmpty().takeIf { it.isNotEmpty() }?.let(::File)
            ?: DesktopPaths.singBoxExe.takeIf { it.isFile }
        if (singBox != null && singBox.isFile) {
            for ((label, file) in listOf("rule" to DesktopPaths.singBoxConfigFile, "global" to tmpGlobal)) {
                val proc = ProcessBuilder(singBox.absolutePath, "check", "-c", file.absolutePath)
                    .redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().use { it.readText() }
                val code = proc.waitFor()
                println("SELFTEST sing-box.check[$label] exit=$code ${out.trim().take(400)}")
                if (code != 0) ok = false
            }
        } else {
            println("SELFTEST sing-box.check skipped (未设置 HXQ_SINGBOX_PATH 且未下载内核)")
        }

        // ---- 代理管理器端到端：订阅拉取/命名；非管理员 TUN 拦截；混合端口模式实际起停 sing-box ----
        kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/sub") { exchange ->
            val bytes = SAMPLE_CLASH.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add(
                "profile-title",
                "base64:" + java.util.Base64.getEncoder().encodeToString("测试订阅".toByteArray(Charsets.UTF_8)),
            )
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val sub = runtime.proxy.addSubscription("http://127.0.0.1:${server.address.port}/sub")
            println("SELFTEST proxy.addSub name=${sub.name} nodes=${sub.nodes.size} msg=${runtime.proxy.message.value}")
            if (sub.name != "测试订阅" || sub.nodes.size != 2) ok = false
            if (!runtime.proxy.isAdmin.value) {
                val started = runtime.proxy.startProxy()
                println("SELFTEST proxy.tunAsNonAdmin started=$started msg=${runtime.proxy.message.value}")
                if (started) ok = false
            }
            runtime.proxy.setTunEnabled(false)
            val started = runtime.proxy.startProxy()
            val portOpen = runCatching {
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress("127.0.0.1", runtime.proxy.mixedPort.value), 1500)
                    true
                }
            }.getOrDefault(false)
            println("SELFTEST proxy.mixed started=$started portOpen=$portOpen msg=${runtime.proxy.message.value}")
            println(
                "SELFTEST proxy.core exe=${DesktopPaths.singBoxExe.isFile}(${DesktopPaths.singBoxExe.length()}) " +
                    "wintun=${File(DesktopPaths.singBoxDir, "wintun.dll").isFile}(${File(DesktopPaths.singBoxDir, "wintun.dll").length()}) " +
                    "cronet=${File(DesktopPaths.singBoxDir, "libcronet.dll").isFile}",
            )
            if (!started || !portOpen) {
                ok = false
                println("SELFTEST proxy.log=" + runCatching { DesktopPaths.singBoxLogFile.readText().takeLast(500) }.getOrDefault(""))
            }
            runtime.proxy.stopProxy()
            Thread.sleep(400)
            println("SELFTEST proxy.stopped running=${runtime.proxy.running.value}")
            if (runtime.proxy.running.value) ok = false
        } finally {
            server.stop(0)
        }
        }
    } catch (error: Exception) {
        ok = false
        println("SELFTEST FAILED ${error.javaClass.simpleName}: ${error.message}")
        error.printStackTrace()
    } finally {
        runtime.shutdown()
    }
    println(if (ok) "SELFTEST OK" else "SELFTEST FAILED")
    if (!ok) kotlin.system.exitProcess(1)
}
