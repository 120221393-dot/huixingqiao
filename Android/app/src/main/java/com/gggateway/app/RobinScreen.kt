package com.gggateway.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gggateway.gateway.BrowserUserAgent
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.RobinAccount
import com.gggateway.gateway.RobinAuthSession
import com.gggateway.gateway.RobinModels
import com.gggateway.gateway.RobinOAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Account management for the Robin channel (`rb-` models, Google OAuth on the Gemini app backend). */
@Composable
internal fun RobinAccountsScreen(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val accounts = preferences.robinAccounts
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    var pendingDelete by remember { mutableStateOf<RobinAccount?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    val statuses = remember(accounts, now) { runtime.robin.statuses(now).associateBy { it.id } }
    val robinModels = remember(accounts, now) { runtime.robin.models() }

    LazyColumn(
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            GatewayCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(BridgeIcons.Globe, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("Robin 渠道（Gemini App 协议）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    "通过 Google OAuth 授权（在 App 内置页面登录 Google，回调到本机 127.0.0.1:${RobinOAuth.REDIRECT_PORT}），网关用账号令牌直接调用 Gemini 移动客户端后端。模型以 rb- 前缀列出，和 pg-、ver- 共用同一个 Base URL、本地 API Key、隧道与前台保活。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                DetailValue("当前渠道", "rb-* · 已授权 ${accounts.count { it.signedIn && !it.loginRequired }} / ${accounts.size} 个账号")
                DetailValue("可用模型", "${robinModels.size} 个 · ${robinModels.joinToString(" / ") { it.name }.ifBlank { "—" }}")
                DetailValue("订阅档位", if (accounts.any { it.tier != "unknown" }) accounts.joinToString(" / ") { it.displayLabel + ":" + it.tier } else "尚未探测")
                DetailValue("服务状态", when (phase) {
                    GatewayPhase.RUNNING -> "运行中 · Robin 渠道随服务一起生效"
                    GatewayPhase.STARTING -> "正在启动…"
                    GatewayPhase.STOPPED -> "未启动 · 启动后生效"
                })
                Text(
                    "说明：这是非官方逆向协议（参考 Robin2API v1.2.4），需要 Google 账号具备对应订阅档位（Helium 免费、Neon 需 Pro、Carbon 需 Ultra）。出现 412 时网关会自动确认一次服务条款；每次请求结束会尝试清理会话记录。仅支持文本对话；temperature、max_tokens、图片与工具调用暂不生效。请仅用于个人学习研究，注意 Google 服务条款与账号风险。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { nav.open(Page.RobinAuth) }) { Text(if (accounts.isEmpty()) "授权 Google 账号" else "添加 Robin 账号") }
            }
        }
        item { SectionTitle("已授权账号（${accounts.size}）") }
        if (accounts.isEmpty()) {
            item {
                GatewayCard {
                    Text(
                        "还没有授权任何 Google 账号。点击「授权 Google 账号」会在 App 内置页面打开 Google 授权页，选择账号并同意后自动返回并完成绑定；如果 Google 提示无法在应用内登录，可在授权页改用系统浏览器。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            itemsIndexed(accounts) { index, account ->
                val status = statuses[account.id]
                GatewayCard(contentPadding = 12.dp, spacing = 6.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(account.displayLabel, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Badge("账号 #${index + 1}")
                            when {
                                account.loginRequired || !account.signedIn -> Badge("需要重新授权", MaterialTheme.colorScheme.error)
                                status != null && status.cooling -> Badge("冷却 ${((status.cooldownUntil - now) / 1000L).coerceAtLeast(1L)}s", MaterialTheme.colorScheme.tertiary)
                                status != null && status.uses > 0 -> Badge("可用", MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (account.email.isNotBlank()) Text(account.email, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            "订阅档位 ${account.tier}" +
                                (status?.let { if (it.uses > 0) " · 已用 ${it.uses} 次" + (if (it.errors > 0) " · 失败 ${it.errors} 次" else "") else "" } ?: "") +
                                (if (account.addedAt > 0) " · 添加于 ${fullDateTime(account.addedAt)}" else ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (status != null && status.lastError.isNotBlank()) {
                            Text("最近错误：${status.lastError}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Switch(
                            checked = account.enabled,
                            onCheckedChange = { enabled ->
                                scope.perform(runtime) {
                                    runtime.state.update { current ->
                                        current.copy(robinAccounts = current.robinAccounts.map {
                                            if (it.id == account.id) it.copy(enabled = enabled) else it
                                        })
                                    }
                                }
                            },
                        )
                        TextButton(
                            onClick = {
                                scope.perform(runtime) {
                                    if (busyId != null) return@perform
                                    busyId = account.id
                                    try {
                                        val result = runtime.robin.refresh(account.id)
                                        toast(if (result.ok) "${account.displayLabel}：${result.message}" else "刷新失败：${result.message}")
                                    } finally {
                                        busyId = null
                                    }
                                }
                            },
                            enabled = busyId == null,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) { Text(if (busyId == account.id) "刷新中…" else "刷新档位") }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = { pendingDelete = account },
                            enabled = busyId == null,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("删除") }
                    }
                }
            }
        }
        if (robinModels.isNotEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    SectionTitle("Robin 模型（${robinModels.size} 个）")
                    GatewayCard(contentPadding = 12.dp, spacing = 8.dp) {
                        Text(
                            "请求时使用带 rb- 前缀的模型 ID。模型清单与档位要求来自 Robin2API 的 models.json，并按对应的 Gemini 实际版本命名：rb-gemini-auto（智能选模）、rb-gemini-3.5-flash-lite（mode 6）、rb-gemini-helium（原 4 Hydrogen，mode 1）、rb-gemini-4-neon（mode 3，需 Pro）、rb-gemini-4-carbon（mode 8，需 Ultra）。旧 ID（rb-gemini-neon / rb-gemini-carbon / rb-gemini-flash-lite / rb-gemini-hydrogen）仍作为兼容别名可用。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val context = LocalContext.current
                        robinModels.forEachIndexed { modelIndex, model ->
                            if (modelIndex > 0) HorizontalDivider()
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(model.id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                    Text(model.displayName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(
                                    onClick = {
                                        copyText(context, "模型 ID", model.id)
                                        toast("已复制 ${model.id}")
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) { Text("复制") }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { account ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除 Robin 账号") },
            text = { Text("删除后会移除「${account.displayLabel}」保存的 Google 令牌，无法再用于 rb- 模型。") },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.perform(runtime) {
                        runtime.state.update { current ->
                            current.copy(robinAccounts = current.robinAccounts.filterNot { it.id == account.id })
                        }
                        toast("已删除 ${account.displayLabel}")
                    }
                }) { Text("删除") }
            },
        )
    }
}

/** Full-screen built-in Google OAuth page for the Robin channel (same idea as the Playground login WebView). */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun RobinLoginScreen(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val sessionRef = remember { AtomicReference<RobinAuthSession?>(null) }
    val webRef = remember { AtomicReference<WebView?>(null) }
    val handled = remember { AtomicBoolean(false) }
    val externalRef = remember { AtomicReference<ServerSocket?>(null) }
    var authUrl by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("正在准备 Google 授权页…") }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var manualUrl by rememberSaveable { mutableStateOf("") }
    var manualOpen by rememberSaveable { mutableStateOf(false) }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    val loopbackPrefix = "http://${RobinOAuth.REDIRECT_HOST}:${RobinOAuth.REDIRECT_PORT}"
    val loopbackTlsPrefix = "https://${RobinOAuth.REDIRECT_HOST}:${RobinOAuth.REDIRECT_PORT}"
    fun isLoopback(url: String): Boolean = url.startsWith(loopbackPrefix) || url.startsWith(loopbackTlsPrefix)

    fun finish(raw: String) {
        val current = sessionRef.get() ?: return
        if (!handled.compareAndSet(false, true)) return
        busy = true
        error = null
        status = "已捕获授权回调，正在换取令牌并探测档位…"
        webRef.get()?.stopLoading()
        scope.launch {
            try {
                val tokens = RobinOAuth.complete(current, raw)
                val identity = RobinOAuth.identity(tokens.accessToken)
                val account = runtime.robin.saveAccount(tokens, identity)
                runCatching { externalRef.get()?.close() }
                toast("已授权：${account.displayLabel}（档位 ${account.tier}）")
                nav.back()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                handled.set(false)
                busy = false
                error = failure.message ?: failure.javaClass.simpleName
                status = "授权未完成，可重试或改用系统浏览器"
            }
        }
    }

    fun start(useExternal: Boolean = false) {
        runCatching { externalRef.get()?.close() }
        externalRef.set(null)
        handled.set(false)
        error = null
        busy = false
        loading = !useExternal
        manualUrl = ""
        manualOpen = useExternal
        val started = runCatching { RobinOAuth.begin(RobinOAuth.REDIRECT_PORT) }.getOrNull()
        if (started == null) {
            loading = false
            error = "无法生成 Google 授权链接"
            return
        }
        sessionRef.set(started)
        if (useExternal) {
            authUrl = null
            status = "请在系统浏览器中完成授权，完成后会自动返回"
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(started.authUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure {
                loading = false
                error = "没有可用的浏览器，请复制授权链接手动打开，或切回内置授权页重试"
                status = "无法打开系统浏览器"
            }
            scope.launch {
                val captured = captureOAuthLoopback(started.port, 300_000) { externalRef.set(it) }
                if (captured != null && sessionRef.get() === started) finish(captured)
            }
        } else {
            status = "正在打开 Google 授权页…"
            authUrl = started.authUrl
        }
    }

    LaunchedEffect(Unit) { start() }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { externalRef.get()?.close() }
            externalRef.set(null)
            webRef.get()?.let { view ->
                runCatching { view.stopLoading(); view.destroy() }
            }
            webRef.set(null)
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    status,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = { if (!busy) start() },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) { Text("重新加载", maxLines = 1) }
                TextButton(
                    onClick = { if (!busy) start(useExternal = true) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) { Text("系统浏览器", maxLines = 1) }
            }
        }
        if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { ctx ->
                WebView(ctx).apply webView@ {
                    webRef.set(this)
                    val agent = BrowserUserAgent.fromWebView(settings.userAgentString)
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        setSupportMultipleWindows(false)
                        javaScriptCanOpenWindowsAutomatically = false
                        userAgentString = agent
                        useWideViewPort = true
                        setSupportZoom(true)
                        builtInZoomControls = true
                        displayZoomControls = false
                    }
                    CookieManager.getInstance().apply {
                        setAcceptCookie(true)
                        setAcceptThirdPartyCookies(this@webView, true)
                    }
                    setBackgroundColor(Color.WHITE)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val url = request.url?.toString().orEmpty()
                            if (isLoopback(url)) {
                                finish(url)
                                return true
                            }
                            val scheme = request.url?.scheme.orEmpty().lowercase()
                            return scheme != "http" && scheme != "https" && scheme != "about"
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            val target = url.orEmpty()
                            if (isLoopback(target)) {
                                view?.stopLoading()
                                finish(target)
                                return
                            }
                            loading = true
                            if (!busy && target.contains("accounts.google.com")) status = "请选择 Google 账号并同意授权"
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            loading = false
                            if (busy || isLoopback(url.orEmpty())) return
                            if (error == null) status = "请选择 Google 账号并同意授权"
                        }

                        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, errorInfo: WebResourceError?) {
                            if (request?.isForMainFrame == true && !busy) {
                                loading = false
                                error = "网页加载失败：${errorInfo?.description ?: "未知错误"}"
                                status = "页面加载失败"
                            }
                        }
                    }
                }
            },
            update = { view ->
                val target = authUrl
                if (target != null && view.tag != target) {
                    view.tag = target
                    view.loadUrl(target)
                }
            },
        )
        // 键盘弹出且面板收起时（用户正在内置页里输入 Google 账号），隐藏底部栏，把屏幕留给网页，避免输入框被遮挡。
        if (!imeVisible || manualOpen) Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (manualOpen) {
                    Text(
                        "内置页授权成功会自动返回，无需粘贴。只有改用系统浏览器或自动返回失败时，才把地址栏里的完整回调链接粘贴到下方（以 $loopbackPrefix 开头）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = manualUrl,
                        onValueChange = { manualUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        label = { Text("回调地址（$loopbackPrefix/?state=…&code=…）") },
                        maxLines = 2,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Button(onClick = { finish(manualUrl) }, enabled = !busy && manualUrl.isNotBlank()) {
                            Text(if (busy) "授权中…" else "完成授权")
                        }
                        TextButton(onClick = { manualOpen = false }, enabled = !busy) { Text("收起") }
                        if (busy) {
                            Text(
                                "正在交换令牌并探测账号档位…",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        TextButton(onClick = { if (!busy) nav.back() }, enabled = !busy) { Text("取消") }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { manualOpen = true }, enabled = !busy) { Text("手动粘贴回调地址") }
                        Spacer(Modifier.weight(1f))
                        if (busy) {
                            Text(
                                "正在交换令牌并探测账号档位…",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = { if (!busy) nav.back() }, enabled = !busy) { Text("取消") }
                    }
                }
            }
        }
    }
}

/** Waits for Google's native loopback redirect on 127.0.0.1:[port], answers with a tiny page and returns the URL. */
private suspend fun captureOAuthLoopback(port: Int, timeoutMs: Int, publish: (ServerSocket?) -> Unit): String? =
    withContextIo {
        runCatching {
            val server = ServerSocket()
            publish(server)
            server.use {
                it.reuseAddress = true
                it.bind(InetSocketAddress(InetAddress.getByName(RobinOAuth.REDIRECT_HOST), port))
                it.soTimeout = timeoutMs
                it.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val requestLine = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine().orEmpty()
                    val target = requestLine.split(' ').getOrNull(1).orEmpty()
                    val html = "<!doctype html><meta charset=utf-8><title>授权完成</title><body style='font-family:sans-serif;padding:32px'><h3>Google 授权完成</h3><p>请返回汇星桥，授权会自动完成绑定。</p></body>"
                    val bytes = html.toByteArray(Charsets.UTF_8)
                    val out = socket.getOutputStream()
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                    out.write(bytes)
                    out.flush()
                    if (target.startsWith("/")) "http://${RobinOAuth.REDIRECT_HOST}:$port$target" else null
                }
            }
        }.getOrNull()
    }

private suspend fun <T> withContextIo(block: () -> T): T = kotlinx.coroutines.withContext(Dispatchers.IO) { block() }

/** Compact card content used on the dashboard's Robin project panel. */
@Composable
internal fun RobinProjectContent(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val accounts = preferences.robinAccounts
    val statuses = remember(accounts) { runtime.robin.statuses().associateBy { it.id } }
    val colors = MaterialTheme.colorScheme

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        SectionTitle("已授权账号（${accounts.size}）")
        TextButton(
            onClick = { nav.open(Page.RobinAccounts) },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        ) { Text(if (accounts.isEmpty()) "授权 Google 账号" else "管理账号") }
    }
    if (accounts.isEmpty()) {
        GatewayCard {
            Text(
                "尚未授权 Robin 账号。点右上角「授权 Google 账号」，在 App 内置页面登录 Google 并同意授权后，这里会显示账号与订阅档位。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    } else {
        accounts.forEachIndexed { index, account ->
            val status = statuses[account.id]
            GatewayCard(contentPadding = 12.dp, spacing = 6.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(account.displayLabel, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Badge("账号 #${index + 1}")
                        when {
                            account.loginRequired || !account.signedIn -> Badge("需要重新授权", colors.error)
                            status != null && status.cooling -> Badge("冷却", colors.tertiary)
                            status != null && status.uses > 0 -> Badge("可用", colors.primary)
                        }
                    }
                    if (account.email.isNotBlank()) Text(account.email, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Text(
                        "OAuth 授权 · 档位 ${account.tier}" +
                            (status?.let { if (it.uses > 0) " · 已用 ${it.uses} 次" else "" } ?: ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                    if (status != null && status.lastError.isNotBlank()) {
                        Text("最近错误：${status.lastError}", style = MaterialTheme.typography.labelSmall, color = colors.error)
                    }
                }
            }
        }
    }
}
