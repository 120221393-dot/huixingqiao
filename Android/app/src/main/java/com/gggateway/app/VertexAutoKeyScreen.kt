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
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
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
import com.gggateway.gateway.VertexExpressAuto
import com.gggateway.gateway.maskVertexKey
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Composable
internal fun VertexAutoKeyScreen(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val context = LocalContext.current
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val controller = remember { VertexAutoController(runtime, context.applicationContext) }
    DisposableEffect(Unit) { onDispose { controller.dispose() } }
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val colors = MaterialTheme.colorScheme
    var agreed by rememberSaveable { mutableStateOf(preferences.vertexAutoTermsAcceptedAt > 0L) }
    val stage = controller.stage

    fun openWeb(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { toast("未找到可用的浏览器") }
    }

    fun begin(selectAccount: Boolean, useBuiltIn: Boolean = false) {
        if (!agreed || controller.busy) return
        scope.perform(runtime) {
            if (runtime.state.snapshot.vertexAutoTermsAcceptedAt == 0L) {
                runtime.state.update { it.copy(vertexAutoTermsAcceptedAt = System.currentTimeMillis()) }
            }
        }
        controller.start(selectAccount = selectAccount, useBuiltIn = useBuiltIn)
    }

    if (stage == AutoStage.WAITING_BROWSER && controller.builtInMode) {
        VertexBuiltInAuthPane(controller = controller, onCancel = { controller.cancel() }, toast = toast)
        return
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        GatewayCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(BridgeIcons.Vertex, null, Modifier.size(20.dp), tint = colors.tertiary)
                Text("一键自动出 Key", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            Text(
                "自动完成：Google 授权 → 读取该账号已有的 Express 项目（没有则自动检查资格并新建）→ 提取 API Key → 自动加入 Vertex Key 池并去重。无需运行脚本、无需手工复制粘贴。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            HorizontalDivider()
            DetailValue("区域策略", "自动依次尝试 us-central1 → europe-west1 → asia-southeast1，复用同一授权")
            DetailValue("已有项目", "直接读取项目与默认 Key，不重复创建")
            DetailValue("授权范围", "cloud-platform + email 在线令牌（email 只用于在 Key 卡片标注来源账号；读不到邮箱也能正常出 Key），用完即丢，不保存刷新令牌")
            DetailValue("Key 池", "当前 ${preferences.vertexKeys.count { it.key.isNotBlank() }} 个 Key")
        }

        GatewayCard(spacing = 8.dp) {
            Row(
                Modifier.fillMaxWidth().clickable(enabled = !controller.busy) { agreed = !agreed },
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Checkbox(checked = agreed, onCheckedChange = { if (!controller.busy) agreed = it }, enabled = !controller.busy)
                Text(
                    "我已阅读并同意 Express Mode 条款与 Google Cloud 服务条款，且仅用于业务、工作、手艺或职业用途、不处理个人数据",
                    Modifier.weight(1f).padding(top = 12.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { openWeb(VertexExpressAuto.TERMS_URL) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                    Text("Express Mode 条款")
                }
                TextButton(onClick = { openWeb(VertexExpressAuto.CLOUD_TERMS_URL) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                    Text("Google Cloud 条款")
                }
                TextButton(onClick = { openWeb(VertexExpressAuto.DOCS_URL) }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                    Text("官方说明")
                }
            }
            if (preferences.vertexAutoTermsAcceptedAt > 0L) {
                Text(
                    "已于 ${fullDateTime(preferences.vertexAutoTermsAcceptedAt)} 确认，之后自动沿用。",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.outline,
                )
            } else {
                Text("首次使用需勾选一次；之后一键即可，不再重复确认。", style = MaterialTheme.typography.labelSmall, color = colors.outline)
            }
        }

        when (stage) {
            AutoStage.IDLE -> {
                GatewayCard(spacing = 8.dp) {
                    Button(
                        onClick = { begin(false) },
                        enabled = agreed,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("一键自动获取并加入 Key 池") }
                    OutlinedButton(
                        onClick = { begin(false, useBuiltIn = true) },
                        enabled = agreed,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("使用内置授权页获取（备选）") }
                    if (preferences.vertexAutoAuthorizedAt > 0L) {
                        TextButton(
                            onClick = { begin(true) },
                            enabled = agreed,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("换一个 Google 账号再获取") }
                    }
                    Text(
                        "默认跳到系统浏览器确认授权（Google 可能拒绝应用内 WebView 登录）；也可以选「内置授权页」在 App 内完成，被 Google 拦截时可在页面顶部一键改用系统浏览器。若页面提示「Google 尚未验证此应用」，点「高级 → 继续访问」即可。授权成功后会自动返回本 App 并继续，剩余步骤无需操作。",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.outline,
                    )
                }
            }

            AutoStage.WAITING_BROWSER, AutoStage.EXCHANGING, AutoStage.CHECKING, AutoStage.SAVING -> {
                GatewayCard(spacing = 10.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stageTitle(stage), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(controller.progress, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                    if (stage == AutoStage.WAITING_BROWSER) {
                        val seconds = controller.secondsLeft.coerceAtLeast(0)
                        Text(
                            String.format(Locale.ROOT, "等待浏览器授权… 剩余 %02d:%02d", seconds / 60, seconds % 60),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.tertiary,
                        )
                        Text(
                            "在浏览器里点「继续 / 允许」后会自动跳回本页；若没有自动跳回，手动切回本 App 即可，流程仍在等待回调。",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.outline,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = { controller.openBrowserAgain() }) { Text("重新打开授权页") }
                            TextButton(onClick = { controller.cancel() }) { Text("取消") }
                        }
                    } else {
                        TextButton(onClick = { controller.cancel() }) { Text("取消") }
                    }
                }
            }

            AutoStage.FAILED -> {
                GatewayCard(spacing = 8.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(BridgeIcons.AlertCircle, null, Modifier.size(18.dp), tint = colors.error)
                        Text("自动获取失败", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = colors.error)
                    }
                    Text(controller.error.ifBlank { "未知错误" }, style = MaterialTheme.typography.bodySmall)
                    if (controller.regionChecks.isNotEmpty()) {
                        HorizontalDivider()
                        Text("各区域资格鉴定结果", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        controller.regionChecks.forEach { check ->
                            DetailValue(
                                "${check.region} · ${VertexExpressAuto.regionLabel(check.region)}",
                                regionStatusLabel(check.eligibility) +
                                    if (check.detail.isNotBlank()) " · ${check.detail}" else "",
                            )
                        }
                    }
                    if (controller.canRetryWithToken) {
                        Button(onClick = { controller.retryWithToken() }, modifier = Modifier.fillMaxWidth()) {
                            Text("重试提取（无需重新授权）")
                        }
                    }
                    OutlinedButton(onClick = { begin(true) }, enabled = agreed, modifier = Modifier.fillMaxWidth()) {
                        Text("重新授权（可切换 Google 账号）")
                    }
                    TextButton(onClick = { begin(true, useBuiltIn = true) }, enabled = agreed, modifier = Modifier.fillMaxWidth()) {
                        Text("改用内置授权页重新授权")
                    }
                    TextButton(
                        onClick = {
                            copyText(context, "诊断信息", controller.diagnosticReport())
                            toast("已复制诊断信息")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("复制诊断信息") }
                    Text(
                        "常见原因：该 Google 账号在三个区域都不满足 Express Mode 资格（换一个个人 @gmail.com 账号，点「重新授权」并在浏览器里选择它）；或当前网络无法访问 Google。",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.outline,
                    )
                }
            }

            AutoStage.DONE -> {
                val result = controller.outcome
                if (result != null) {
                    GatewayCard(spacing = 8.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(BridgeIcons.Vertex, null, Modifier.size(18.dp), tint = colors.primary)
                            Text(
                                if (result.added) "已自动加入 Key 池" else "该 Key 已在 Key 池中",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        DetailValue("Google 账号", result.email.ifBlank { "未读取到邮箱（Key 卡片以「自动 · 项目 ID」标注）" })
                        DetailValue("获取方式", if (result.reused) "读取该账号已有的 Express 项目" else "新建 Express 项目并自动提取 Key")
                        DetailValue("项目 ID", result.project.projectId.ifBlank { "—" }, monospaced = true)
                        DetailValue("项目编号", result.project.projectNumber.ifBlank { "—" }, monospaced = true)
                        DetailValue("区域", "${result.region} · ${VertexExpressAuto.regionLabel(result.region)}")
                        DetailValue("套餐", result.project.tier.ifBlank { "—" })
                        DetailValue("Key", maskVertexKey(result.project.apiKey), monospaced = true)
                        DetailValue("Key 池标签", "${result.keyLabel} · ${if (result.added) "已加入" else "已存在，已补齐项目信息"}")
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    copyText(context, "Vertex API Key", result.project.apiKey, sensitive = true)
                                    toast("已复制 ${result.keyLabel}")
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("复制 Key") }
                            OutlinedButton(
                                onClick = { begin(true) },
                                enabled = agreed,
                                modifier = Modifier.weight(1f),
                            ) { Text("换账号再获取一个 Key") }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("已立即生效，无需重启网关服务。", style = MaterialTheme.typography.labelSmall, color = colors.outline)
                            TextButton(onClick = { nav.open(Page.VertexKeys) }) { Text("查看 Key 池") }
                        }
                    }
                }
            }
        }

        GatewayCard {
            Text(
                "自动流程移植自开源脚本 vertex-express-key（作者 Discord：892833326627426395，CC BY-NC-SA 4.0；作品完全免费，任何收费代取 Key 均为诈骗）。",
                style = MaterialTheme.typography.labelSmall,
                color = colors.outline,
            )
            Text(
                "App 只申请一次性的 cloud-platform 在线访问令牌，不读取、不保存 Google 账号密码或刷新令牌；提取到的 AQ. Key 与本机现有 Key 一样保存在加密设置中。",
                style = MaterialTheme.typography.labelSmall,
                color = colors.outline,
            )
            Text(
                "区域入口：${VertexExpressAuto.REGIONS.joinToString(" / ") { "$it（${VertexExpressAuto.regionLabel(it)}）" }}",
                style = MaterialTheme.typography.labelSmall,
                color = colors.outline,
                fontFamily = FontFamily.Default,
            )
        }
    }
}

private fun regionStatusLabel(eligibility: String): String = when (eligibility) {
    "INELIGIBLE" -> "未通过资格（INELIGIBLE）"
    "ELIGIBLE" -> "资格通过（ELIGIBLE）"
    "IN_SCOPE" -> "资格通过（IN_SCOPE）"
    "ELIGIBILITY_CHECK_FAILED" -> "资格检查失败（ELIGIBILITY_CHECK_FAILED）"
    else -> eligibility
}

private fun stageTitle(stage: AutoStage): String = when (stage) {
    AutoStage.WAITING_BROWSER -> "等待浏览器授权"
    AutoStage.EXCHANGING -> "正在换取访问令牌"
    AutoStage.CHECKING -> "正在自动鉴定资格并获取项目"
    AutoStage.SAVING -> "正在加入 Key 池"
    else -> ""
}

/**
 * 可选的内置 Google 授权页（WebView）。Google 可能对应用内 WebView 返回
 * `disallowed_useragent`，因此页面顶部始终保留「系统浏览器」入口；浏览器完成授权后
 * 由同一个 127.0.0.1 回环服务接住回调，流程不会中断。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun VertexBuiltInAuthPane(
    controller: VertexAutoController,
    onCancel: () -> Unit,
    toast: (String) -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val webRef = remember { AtomicReference<WebView?>(null) }
    val handled = remember { AtomicBoolean(false) }
    var loading by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("正在打开 Google 授权页…") }
    var error by remember { mutableStateOf<String?>(null) }
    var manualUrl by rememberSaveable { mutableStateOf("") }
    var manualOpen by rememberSaveable { mutableStateOf(false) }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val seconds = controller.secondsLeft.coerceAtLeast(0)

    fun isLoopback(raw: String): Boolean {
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        return uri.host == "127.0.0.1" && uri.path == "/"
    }

    fun submit(raw: String) {
        val target = raw.trim()
        if (target.isEmpty() || handled.get()) return
        if (!isLoopback(target)) {
            error = "请粘贴以 http://127.0.0.1 开头的完整回调地址"
            return
        }
        if (controller.completeBuiltIn(target)) {
            handled.set(true)
            loading = false
            error = null
            status = "已捕获授权回调，正在换取令牌并继续…"
            runCatching { webRef.get()?.stopLoading() }
        } else {
            error = "回调地址未被接受（可能已过期或流程已结束），请重新加载授权页后重试"
        }
    }

    fun reload() {
        val target = controller.authUrl
        handled.set(false)
        error = null
        loading = true
        status = "正在打开 Google 授权页…"
        val view = webRef.get()
        if (view != null && target.isNotBlank()) {
            view.tag = target
            view.loadUrl(target)
        }
    }

    fun openExternal() {
        val target = controller.authUrl
        if (target.isBlank()) return
        manualOpen = true
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { toast("未找到可用的浏览器") }
    }

    BackHandler { onCancel() }
    DisposableEffect(Unit) {
        onDispose {
            handled.set(false)
            webRef.get()?.let { view -> runCatching { view.stopLoading(); view.destroy() } }
            webRef.set(null)
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Surface(color = colors.surfaceContainer) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    status,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (error != null) colors.error else colors.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = { if (!handled.get()) reload() },
                    enabled = !handled.get(),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) { Text("重新加载", maxLines = 1) }
                TextButton(
                    onClick = { openExternal() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) { Text("系统浏览器", maxLines = 1) }
            }
        }
        if (loading || controller.stage == AutoStage.WAITING_BROWSER) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        error?.let {
            Text(
                it,
                color = colors.error,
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
                        databaseEnabled = true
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
                                submit(url)
                                return true
                            }
                            val scheme = request.url?.scheme.orEmpty().lowercase()
                            if (scheme != "http" && scheme != "https" && scheme != "about") {
                                // intent://、自定义 scheme 等一律拦下，避免跳出授权页面
                                return true
                            }
                            return false
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            val target = url.orEmpty()
                            if (isLoopback(target)) {
                                view?.stopLoading()
                                submit(target)
                                return
                            }
                            loading = true
                            if (!handled.get() && target.contains("accounts.google.com")) {
                                status = "请选择 Google 账号并同意授权"
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            loading = false
                            if (handled.get() || isLoopback(url.orEmpty())) return
                            if (error == null) status = "请选择 Google 账号并同意授权"
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorInfo: WebResourceError?,
                        ) {
                            if (request?.isForMainFrame == true && !handled.get()) {
                                loading = false
                                error = "网页加载失败：${errorInfo?.description ?: "未知错误"}"
                                status = "页面加载失败，可点「系统浏览器」继续"
                            }
                        }
                    }
                }
            },
            update = { view ->
                val target = controller.authUrl
                if (target.isNotBlank() && view.tag != target) {
                    view.tag = target
                    view.loadUrl(target)
                }
            },
        )
        // 键盘弹出且面板收起时（用户正在内置页里输入 Google 账号），隐藏底部栏，把屏幕留给网页。
        if (!imeVisible || manualOpen) Surface(color = colors.surfaceContainer) {
            val countdown = String.format(Locale.ROOT, "剩余 %02d:%02d", seconds / 60, seconds % 60)
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (manualOpen) {
                    Text(
                        "内置页授权成功会自动返回并继续出 Key，无需粘贴。只有改用系统浏览器或自动返回失败时，才把地址栏里的完整回调链接粘贴到下方提交。$countdown",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = manualUrl,
                        onValueChange = { manualUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !handled.get(),
                        label = { Text("回调地址（http://127.0.0.1…/?state=…&code=…）") },
                        maxLines = 2,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Button(onClick = { submit(manualUrl) }, enabled = !handled.get() && manualUrl.isNotBlank()) {
                            Text(if (handled.get()) "授权中…" else "提交回调并继续")
                        }
                        TextButton(onClick = { manualOpen = false }) { Text("收起") }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { onCancel() }) { Text("取消") }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { manualOpen = true }) { Text("手动粘贴回调地址") }
                        Spacer(Modifier.weight(1f))
                        Text(
                            countdown,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.outline,
                            maxLines = 1,
                        )
                        TextButton(onClick = { onCancel() }) { Text("取消") }
                    }
                }
            }
        }
    }
}
