package com.gggateway.desktop

import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.Playground
import com.gggateway.gateway.WaaShellBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import me.friwi.jcefmaven.CefAppBuilder
import me.friwi.jcefmaven.EnumProgress
import me.friwi.jcefmaven.IProgressHandler
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.cef.CefApp
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.browser.CefMessageRouter
import org.cef.callback.CefCallback
import org.cef.callback.CefCookieVisitor
import org.cef.callback.CefQueryCallback
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefMessageRouterHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefCookie
import org.cef.network.CefCookieManager
import org.cef.network.CefRequest
import org.cef.network.CefResponse
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * 内嵌 Chromium（JCEF / jcefmaven）：用于 Playground 渠道的 Google 登录页与 WAA 页面签名。
 * 首次使用会把对应平台的 CEF 原生包从 Maven Central 下载到 `<数据目录>/jcef`，之后离线可用。
 */
internal class DesktopChromium(private val rootDir: File) {
    private val lock = Any()

    @Volatile private var cefApp: CefApp? = null

    @Volatile var initError: String? = null
        private set

    @Volatile var progressText: String = ""
        private set

    fun ensureApp(): CefApp? {
        cefApp?.let { return it }
        synchronized(lock) {
            cefApp?.let { return it }
            initError = null
            try {
                val installDir = File(rootDir, "jcef")
                if (!isInstalled(installDir) && !ensureNativesInstalled(installDir)) {
                    if (initError == null) initError = "Chromium 原生包安装失败"
                    return null
                }
                val builder = CefAppBuilder()
                builder.setInstallDir(installDir)
                builder.setProgressHandler(object : IProgressHandler {
                    override fun handleProgress(progress: EnumProgress?, value: Float) {
                        progressText = "${progress?.name ?: "?"} ${(value * 100).toInt()}%"
                    }
                })
                // 原生包已由 ensureNativesInstalled 手工解压到位，跳过 jcefmaven 自带下载（其默认源 GitHub 较慢）
                builder.setSkipInstallation(true)
                builder.cefSettings.cache_path = File(rootDir, "cef-data").apply { mkdirs() }.absolutePath
                builder.cefSettings.persist_session_cookies = true
                builder.addJcefArgs("--disable-features=CalculateNativeWinOcclusion")
                val app = builder.build()
                cefApp = app
                return app
            } catch (error: Throwable) {
                initError = "${error.javaClass.simpleName}: ${error.message ?: ""}".trim()
                return null
            }
        }
    }

    fun isReady(): Boolean = cefApp != null

    fun dispose() {
        runCatching { cefApp?.dispose() }
        cefApp = null
    }

    private fun isInstalled(installDir: File): Boolean =
        File(installDir, "build_meta.json").isFile &&
            File(installDir, "libcef.dll").isFile &&
            File(installDir, "jcef.dll").isFile &&
            File(installDir, "jcef_helper.exe").isFile

    /**
     * 手工安装 JCEF 原生包：优先用 HXQ_JCEF_TARBALL / 本地缓存 natives.jar，其次从 Maven Central / 阿里云镜像
     * 下载 `jcef-natives-windows-amd64` jar（内含 tar.gz），解压到 `<数据目录>/jcef`。
     */
    private fun ensureNativesInstalled(installDir: File): Boolean {
        installDir.mkdirs()
        val cachedJar = File(rootDir, "natives.jar").takeIf { it.isFile }
        val localTarball = System.getenv("HXQ_JCEF_TARBALL")?.trim().orEmpty().takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        try {
            when {
                localTarball != null -> {
                    progressText = "解压本地 Chromium 原生包…"
                    localTarball.inputStream().use { extractTarGz(it, installDir) }
                }
                cachedJar != null -> {
                    progressText = "解压本地 Chromium 原生包…"
                    extractJar(cachedJar, installDir)
                }
                else -> {
                    val tmpJar = File(rootDir, "natives.jar.tmp")
                    var lastError: Exception? = null
                    for (base in listOf("https://repo1.maven.org/maven2/", "https://maven.aliyun.com/repository/public/")) {
                        try {
                            downloadNatives(base + NATIVES_PATH, tmpJar)
                            extractJar(tmpJar, installDir)
                            val dest = File(rootDir, "natives.jar")
                            if (!tmpJar.renameTo(dest)) {
                                runCatching { tmpJar.copyTo(dest, overwrite = true) }
                                tmpJar.delete()
                            }
                            lastError = null
                            break
                        } catch (error: Exception) {
                            lastError = error
                            runCatching { tmpJar.delete() }
                        }
                    }
                    if (lastError != null) throw lastError!!
                }
            }
            if (!isInstalled(installDir)) {
                initError = "Chromium 原生包解压后缺少关键文件（libcef.dll / jcef.dll / build_meta.json）"
                return false
            }
            progressText = "Chromium 内核已就绪"
            return true
        } catch (error: Throwable) {
            initError = "Chromium 原生包准备失败：${error.message ?: error.javaClass.simpleName}"
            return false
        }
    }

    private fun downloadNatives(url: String, dest: File) {
        val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(300, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).header("User-Agent", "huixingqiao-desktop").build()).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val total = response.body?.contentLength() ?: -1L
            var read = 0L
            response.body?.byteStream()?.use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var lastPrinted = -1
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        read += count
                        val percent = if (total > 0) ((read * 100) / total).toInt() else -1
                        if (percent != lastPrinted) {
                            lastPrinted = percent
                            progressText = if (percent >= 0) "下载 Chromium 内核 $percent%（${read / 1048576} MB）" else "下载 Chromium 内核 ${read / 1048576} MB"
                        }
                    }
                }
            }
        }
    }

    private fun extractJar(jarFile: File, installDir: File) {
        ZipFile(jarFile).use { zip ->
            val entry = zip.entries().asSequence().firstOrNull { !it.isDirectory && it.name.endsWith(".tar.gz") }
                ?: error("natives jar 中未找到 tar.gz")
            zip.getInputStream(entry).use { extractTarGz(it, installDir) }
        }
    }

    private fun extractTarGz(input: java.io.InputStream, targetDir: File) {
        val rootPath = targetDir.canonicalPath + File.separator
        GzipCompressorInputStream(BufferedInputStream(input)).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    val name = entry.name.replace('\\', '/').trimStart('/')
                    if (name.isEmpty() || name.contains("..")) continue
                    val out = File(targetDir, name)
                    if (!out.canonicalPath.startsWith(rootPath)) continue
                    if (entry.isDirectory) {
                        out.mkdirs()
                        continue
                    }
                    out.parentFile?.mkdirs()
                    out.outputStream().use { tar.copyTo(it) }
                }
            }
        }
    }

    private companion object {
        const val JCEF_TAG = "jcef-ca49ada+cef-135.0.20+ge7de5c3+chromium-135.0.7049.85"
        const val NATIVES_PATH = "me/friwi/jcef-natives-windows-amd64/jcef-ca49ada%2Bcef-135.0.20%2Bge7de5c3%2Bchromium-135.0.7049.85/jcef-natives-windows-amd64-jcef-ca49ada%2Bcef-135.0.20%2Bge7de5c3%2Bchromium-135.0.7049.85.jar"
    }

    /** 一个带 JS 求值桥（window.cefQuery → CompletableDeferred）的浏览器页面。 */
    internal class Page(
        val client: CefClient,
        val browser: CefBrowser,
        val router: CefMessageRouter,
        internal val pending: ConcurrentHashMap<String, CompletableDeferred<JSONObject>>,
        internal val loadEnd: CompletableDeferred<Unit>,
        internal val loadError: CompletableDeferred<String>,
        val isHiddenShell: Boolean,
    ) {
        val uiComponent: java.awt.Component get() = browser.uiComponent

        fun close() {
            runCatching { browser.close(true) }
            runCatching { router.dispose() }
            runCatching { client.dispose() }
        }
    }

    /**
     * 新建页面。若 [shellHtml] 非空，则对 `https://aistudio.google.com/...` 的导航返回本地 HTML
     * （保持 AI Studio 源，用于 WAA 空壳），其余子资源一律本地拦截，不发起网络请求。
     */
    suspend fun openPage(initialUrl: String, shellHtml: String? = null): Page {
        val app = ensureApp() ?: error("内嵌 Chromium 初始化失败：${initError ?: "未知错误"}")
        return withContext(Dispatchers.Swing) {
            val client: CefClient = app.createClient()
            val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
            val handler = object : CefMessageRouterHandlerAdapter() {
                override fun onQuery(
                    browser: CefBrowser?,
                    frame: CefFrame?,
                    queryId: Long,
                    request: String?,
                    persistent: Boolean,
                    callback: CefQueryCallback?,
                ): Boolean {
                    runCatching { callback?.success("") }
                    val json = runCatching { JSONObject(request.orEmpty()) }.getOrNull() ?: return true
                    val id = json.optString("id")
                    val waiter = pending.remove(id) ?: return true
                    if (json.has("error")) {
                        waiter.completeExceptionally(IllegalStateException(json.optString("error").take(600)))
                    } else {
                        val value = json.opt("result")
                        val result = when (value) {
                            is JSONObject -> value
                            else -> JSONObject().put("value", value ?: JSONObject.NULL)
                        }
                        waiter.complete(result)
                    }
                    return true
                }
            }
            val router = CefMessageRouter.create(CefMessageRouter.CefMessageRouterConfig(), handler)
            client.addMessageRouter(router)

            val loadEnd = CompletableDeferred<Unit>()
            val loadError = CompletableDeferred<String>()
            client.addLoadHandler(object : CefLoadHandlerAdapter() {
                override fun onLoadEnd(browser: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                    if (frame?.isMain == true) loadEnd.complete(Unit)
                }

                override fun onLoadError(browser: CefBrowser?, frame: CefFrame?, errorCode: org.cef.handler.CefLoadHandler.ErrorCode?, errorText: String?, failedUrl: String?) {
                    if (frame?.isMain == true) {
                        loadError.complete("$errorText ($errorCode) @ $failedUrl")
                    }
                }
            })

            if (shellHtml != null) {
                val mainServed = AtomicBoolean(false)
                client.addRequestHandler(object : CefRequestHandlerAdapter() {
                    override fun getResourceRequestHandler(
                        browser: CefBrowser?,
                        frame: CefFrame?,
                        request: CefRequest?,
                        isNavigation: Boolean,
                        isDownload: Boolean,
                        requestInitiator: String?,
                        disableDefaultHandling: BoolRef?,
                    ): CefResourceRequestHandler? {
                        if (request == null) return null
                        return object : CefResourceRequestHandlerAdapter() {
                            override fun getResourceHandler(
                                browser: CefBrowser?,
                                frame: CefFrame?,
                                request: CefRequest?,
                            ): CefResourceHandler? {
                                if (request == null) return null
                                val url = request.url.orEmpty()
                                if (!url.startsWith("https://aistudio.google.com/")) return null
                                val rt = request.resourceType
                                val mainFrame = frame?.isMain == true ||
                                    rt == CefRequest.ResourceType.RT_NAVIGATION_PRELOAD_MAIN_FRAME || rt == CefRequest.ResourceType.RT_MAIN_FRAME
                                if (mainFrame) {
                                    return if (mainServed.compareAndSet(false, true)) {
                                        HtmlResourceHandler(shellHtml, 200, emptyMap())
                                    } else {
                                        HtmlResourceHandler("", 204, emptyMap())
                                    }
                                }
                                val method = request.method.orEmpty()
                                val accept = request.getHeaderByName("Accept").orEmpty()
                                val isSandboxFrame = url.contains("bscframe", ignoreCase = true) || accept.contains("text/html", ignoreCase = true)
                                return if (method.equals("GET", ignoreCase = true) && isSandboxFrame) {
                                    HtmlResourceHandler(WaaShellBridge.SANDBOX_FRAME_HTML, 200, WaaShellBridge.SANDBOX_FRAME_HEADERS)
                                } else {
                                    HtmlResourceHandler("", 204, emptyMap())
                                }
                            }
                        }
                    }
                })
            }

            val browser = client.createBrowser(initialUrl, false, false)
            try {
                browser.createImmediately()
            } catch (_: Throwable) {
            }
            Page(client, browser, router, pending, loadEnd, loadError, shellHtml != null)
        }
    }

    suspend fun awaitLoad(page: Page, timeoutMs: Long = 35_000) {
        val error: String? = withTimeout(timeoutMs) {
            select<String?> {
                page.loadEnd.onAwait { null }
                page.loadError.onAwait { it }
            }
        }
        if (error != null) error("页面加载失败：$error")
    }

    /** 在页面内执行 JS 表达式/异步 IIFE，并把返回值（或错误文本）带回 Java。 */
    suspend fun evaluate(page: Page, expression: String, timeoutMs: Long = 20_000): JSONObject = withTimeout(timeoutMs) {
        val id = UUID.randomUUID().toString()
        val waiter = CompletableDeferred<JSONObject>()
        page.pending[id] = waiter
        val invocation = """
            (async () => {
              const requestId = ${JSONObject.quote(id)};
              try {
                const result = await ($expression);
                window.cefQuery({request: JSON.stringify({id: requestId, result: result === undefined ? null : result}), onSuccess: function(){}, onFailure: function(){}});
              } catch (error) {
                let message = '';
                try { message = (error && (error.stack || error.message)) ? String(error.stack || error.message) : String(error); } catch (_) { message = 'unknown error'; }
                window.cefQuery({request: JSON.stringify({id: requestId, error: message}), onSuccess: function(){}, onFailure: function(){}});
              }
            })();
        """.trimIndent()
        page.browser.executeJavaScript(invocation, "https://aistudio.google.com/", 0)
        try {
            waiter.await()
        } finally {
            page.pending.remove(id)
        }
    }

    /** 等待内嵌浏览器在页面加载后执行一段表达式（简单轮询直到 cefQuery 可用的准备状态）。 */
    suspend fun evaluateString(page: Page, expression: String, timeoutMs: Long = 20_000): String =
        evaluate(page, expression, timeoutMs).opt("value")?.toString().orEmpty()

    // ---------------- Cookie 管理 ----------------

    /** 导出 CEF 全局 Cookie 存储中的所有 Cookie（用于把内嵌浏览器登录态保存为账号）。 */
    suspend fun exportCookies(): List<CookieSeed> = withContext(Dispatchers.IO) {
        val collected = ArrayList<CefCookie>()
        val latch = CountDownLatch(1)
        val manager = CefCookieManager.getGlobalManager()
        val started = manager.visitAllCookies(object : CefCookieVisitor {
            override fun visit(cookie: CefCookie?, count: Int, total: Int, delete: BoolRef?): Boolean {
                if (cookie != null) collected += cookie
                if (count + 1 >= total) latch.countDown()
                return true
            }
        })
        if (!started) latch.countDown()
        latch.await(4, TimeUnit.SECONDS)
        collected.mapNotNull { it.toSeed() }.distinctBy { listOf(it.name, it.domain, it.path) }
    }

    /** 向 CEF 写入 Cookie（可用于把已保存账号的登录态注入内嵌浏览器）。 */
    suspend fun importCookies(cookies: List<CookieSeed>): Int = withContext(Dispatchers.IO) {
        val manager = CefCookieManager.getGlobalManager()
        var count = 0
        for (seed in cookies) {
            runCatching {
                val host = seed.domain.removePrefix(".")
                val now = Date()
                val expires = seed.expires?.let { Date(it * 1000L) }
                val cookie = CefCookie(
                    seed.name,
                    seed.content,
                    seed.domain,
                    seed.path,
                    seed.secure,
                    seed.httpOnly,
                    now,
                    now,
                    expires != null,
                    expires ?: now,
                )
                if (manager.setCookie("https://$host${seed.path}", cookie)) count++
            }
        }
        runCatching { manager.flushStore(null) }
        count
    }

    fun cookieHeader(url: String): String {
        val manager = CefCookieManager.getGlobalManager()
        val builder = StringBuilder()
        val latch = CountDownLatch(1)
        val visited = AtomicBoolean(false)
        manager.visitUrlCookies(url, true, object : CefCookieVisitor {
            override fun visit(cookie: CefCookie?, count: Int, total: Int, delete: BoolRef?): Boolean {
                if (cookie == null) {
                    latch.countDown()
                    return true
                }
                if (builder.isNotEmpty()) builder.append("; ")
                builder.append(cookie.name).append('=').append(cookie.value)
                if (count + 1 >= total) latch.countDown()
                return true
            }
        })
        latch.await(3, TimeUnit.SECONDS)
        return builder.toString()
    }

    private fun CefCookie.toSeed(): CookieSeed? {
        if (name.isNullOrBlank() || domain.isNullOrBlank()) return null
        val host = domain.orEmpty().lowercase()
        if (!host.endsWith("google.com") && !host.endsWith("googleusercontent.com") && !host.endsWith("gstatic.com")) return null
        val expiresAt = if (hasExpires && expires != null) expires.time / 1000L else null
        return CookieSeed(
            name = name,
            content = value.orEmpty(),
            domain = host,
            path = path?.ifBlank { "/" } ?: "/",
            expires = expiresAt,
            secure = secure,
            httpOnly = httponly,
        )
    }

    fun chromiumUserAgent(): String {
        // CEF 默认 UA 带有 Chrome 版本；与账号签名一起发送，保持和真实浏览器一致。
        val chrome = "135.0.0.0"
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chrome Safari/537.36"
    }

    fun playgroundLoginUrl(): String = Playground.chatUrl(0)
}

/** 把固定 HTML 当作主文档返回给 CEF（用于本地 WAA 空壳，保持 https://aistudio.google.com 源）。 */
private class HtmlResourceHandler(
    private val html: String,
    private val status: Int,
    private val headers: Map<String, String>,
) : CefResourceHandler {
    private val bytes = html.toByteArray(Charsets.UTF_8)
    private var offset = 0

    override fun processRequest(request: CefRequest?, callback: CefCallback?): Boolean {
        callback?.Continue()
        return true
    }

    override fun getResponseHeaders(response: CefResponse?, responseLength: IntRef?, redirectUrl: StringRef?) {
        if (response == null) return
        response.status = status
        response.statusText = if (status == 200) "OK" else "No Content"
        if (status == 200 && bytes.isNotEmpty()) {
            response.mimeType = "text/html"
            response.setHeaderByName("Content-Type", "text/html; charset=utf-8", true)
            for ((key, value) in headers) response.setHeaderByName(key, value, true)
        } else {
            response.mimeType = "text/plain"
        }
        responseLength?.set(bytes.size)
    }

    override fun readResponse(dataOut: ByteArray?, bytesToRead: Int, bytesRead: IntRef?, callback: CefCallback?): Boolean {
        if (dataOut == null || bytesRead == null) return false
        val remaining = bytes.size - offset
        if (remaining <= 0) {
            bytesRead.set(0)
            return false
        }
        val count = minOf(remaining, bytesToRead, dataOut.size)
        System.arraycopy(bytes, offset, dataOut, 0, count)
        offset += count
        bytesRead.set(count)
        return count > 0
    }

    override fun cancel() = Unit
}
