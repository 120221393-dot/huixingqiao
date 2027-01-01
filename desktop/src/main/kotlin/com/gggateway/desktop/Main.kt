package com.gggateway.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.InvocationRecord
import com.gggateway.desktop.proxy.ProxyMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

private val brandPurple = Color(0xFF7C5CFF)
private val bgDark = Color(0xFF15121F)
private val panelDark = Color(0xFF201B30)
private val panelBorder = Color(0xFF3A3354)

private val appColorScheme = darkColorScheme(
    primary = brandPurple,
    onPrimary = Color.White,
    secondary = Color(0xFF57D7C8),
    background = bgDark,
    onBackground = Color(0xFFEDEAF5),
    surface = panelDark,
    onSurface = Color(0xFFEDEAF5),
    surfaceVariant = Color(0xFF2A2440),
    onSurfaceVariant = Color(0xFFBDB6D6),
    error = Color(0xFFFF6B81),
)

private enum class Tab(val title: String, val symbol: String) {
    OVERVIEW("概览", "◉"),
    CHANNELS("渠道密钥", "✦"),
    MODELS("模型目录", "▤"),
    RECORDS("调用记录", "≡"),
    PROXY("网络代理 · TUN", "🛡"),
    SETTINGS("设置", "⚙"),
}

@Composable
internal fun DesktopApp(runtime: DesktopRuntime) {
    MaterialTheme(colorScheme = appColorScheme) {
        var tab by remember { mutableStateOf(Tab.OVERVIEW) }
        val phase by runtime.gateway.phase.collectAsState()
        Row(Modifier.fillMaxSize().background(bgDark)) {
            // 左侧导航
            Column(
                Modifier.width(196.dp).fillMaxHeight().background(Color(0xFF1B1629)).padding(14.dp),
            ) {
                Text("汇星桥", color = brandPurple, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("Desktop · v0.1.0", color = Color(0xFF8E86AC), fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                Text(
                    when (phase) {
                        GatewayPhase.RUNNING -> "● 本地服务运行中"
                        GatewayPhase.STARTING -> "◌ 启动中…"
                        else -> "○ 本地服务已停止"
                    },
                    color = if (phase == GatewayPhase.RUNNING) Color(0xFF57D7C8) else Color(0xFF8E86AC),
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(20.dp))
                Tab.entries.forEach { item ->
                    val selected = item == tab
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .background(
                                if (selected) brandPurple.copy(alpha = 0.22f) else Color.Transparent,
                                RoundedCornerShape(10.dp),
                            )
                            .clickable { tab = item }
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(item.symbol, fontSize = 14.sp, color = if (selected) brandPurple else Color(0xFF9C94BC))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            item.title,
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) Color.White else Color(0xFFCFC8E6),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("TUN 模式需管理员权限", color = Color(0xFF766E96), fontSize = 11.sp)
            }
            HorizontalDivider(color = panelBorder, modifier = Modifier.fillMaxHeight().width(1.dp))
            Box(Modifier.weight(1f).fillMaxHeight().padding(20.dp)) {
                when (tab) {
                    Tab.OVERVIEW -> OverviewTab(runtime)
                    Tab.CHANNELS -> ChannelsTab(runtime)
                    Tab.MODELS -> ModelsTab(runtime)
                    Tab.RECORDS -> RecordsTab(runtime)
                    Tab.PROXY -> ProxyTab(runtime)
                    Tab.SETTINGS -> SettingsTab(runtime)
                }
            }
        }
    }
}

// ============================== 通用组件 ==============================

@Composable
private fun PageTitle(title: String, subtitle: String) {
    Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF3F0FB))
    Text(subtitle, fontSize = 12.sp, color = Color(0xFF948CB5), modifier = Modifier.padding(top = 2.dp))
    Spacer(Modifier.height(14.dp))
}

@Composable
private fun Panel(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = panelDark),
        border = androidx.compose.foundation.BorderStroke(1.dp, panelBorder),
    ) {
        Column(Modifier.padding(16.dp)) {
            if (title.isNotEmpty()) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFF0ECFA))
                Spacer(Modifier.height(10.dp))
            }
            content()
        }
    }
}

@Composable
private fun Tag(text: String, color: Color = brandPurple) {
    Box(
        Modifier.background(color.copy(alpha = 0.18f), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun RowScope.SoftButton(text: String, onClick: () -> Unit, enabled: Boolean = true, danger: Boolean = false) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.padding(start = 8.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (danger) Color(0xFFFF8899) else Color(0xFFCFC8E6)),
    ) { Text(text, fontSize = 12.sp) }
}

@Composable
private fun KeyValueRow(label: String, value: String, mono: Boolean = false) {
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, color = Color(0xFF8E86AC), fontSize = 12.sp, modifier = Modifier.width(116.dp))
        Text(
            value,
            color = Color(0xFFEDEAF5),
            fontSize = 12.sp,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun copyText(text: String) {
    runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }
}

private fun formatTime(millis: Long): String =
    DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

// ============================== 概览 ==============================

@Composable
private fun OverviewTab(runtime: DesktopRuntime) {
    val scope = rememberCoroutineScope()
    val phase by runtime.gateway.phase.collectAsState()
    val prefs by runtime.state.state.collectAsState()
    val busy by runtime.gatewayBusy.collectAsState()
    val error by runtime.gatewayError.collectAsState()
    val logs by runtime.logs.latest.collectAsState()
    val proxyRunning by runtime.proxy.running.collectAsState()
    val proxyTun by runtime.proxy.tunEnabled.collectAsState()
    val proxyCurrent by runtime.proxy.current.collectAsState()
    val config = prefs.config
    val baseUrl = "http://127.0.0.1:${config.port}/v1"

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageTitle("概览", "本地 Gemini 多渠道网关 · 与 Android 版共用同一套引擎")
        Panel("本地服务") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tag(
                    when (phase) {
                        GatewayPhase.RUNNING -> "运行中"
                        GatewayPhase.STARTING -> "启动中"
                        else -> "已停止"
                    },
                    if (phase == GatewayPhase.RUNNING) Color(0xFF57D7C8) else Color(0xFFB7AFCB),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    if (phase == GatewayPhase.RUNNING) "OpenAI 兼容 / Gemini 原生接口已就绪" else "启动后可被 SillyTavern、扩展或其他客户端调用",
                    color = Color(0xFFBDB6D6), fontSize = 12.sp,
                )
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = {
                        if (phase == GatewayPhase.RUNNING || phase == GatewayPhase.STARTING) runtime.stopGateway() else runtime.startGateway()
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = if (phase == GatewayPhase.RUNNING) Color(0xFF4B4268) else brandPurple),
                ) { Text(if (phase == GatewayPhase.RUNNING || phase == GatewayPhase.STARTING) "停止服务" else "启动服务") }
            }
            error?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(8.dp))
                Text("启动失败：$it", color = Color(0xFFFF8899), fontSize = 12.sp)
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = config.fusionMode,
                    onCheckedChange = { checked -> scope.launch { runtime.updateConfig { it.copy(fusionMode = checked) } } },
                    enabled = !busy,
                )
                Spacer(Modifier.width(8.dp))
                Column {
                    Text("融合模式", color = Color(0xFFEDEAF5), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (config.fusionMode) "已开启：不同渠道（pg- / ver- / rb- / ai-）的同名模型合并为 fusion-<模型>，每次请求由后台随机选一个可用渠道；原渠道模型继续可用。"
                        else "关闭中：开启后把不同渠道的同名模型融合为 fusion-<模型>，请求到达时由后台随机挑选渠道调用（即时生效，无需重启服务）。",
                        color = Color(0xFF948CB5), fontSize = 11.sp, lineHeight = 16.sp,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            KeyValueRow("接口地址", baseUrl, mono = true)
            KeyValueRow("API Key", config.apiKey, mono = true)
            KeyValueRow("鉴权方式", "Authorization: Bearer ${config.apiKey.take(12)}…")
            Spacer(Modifier.height(6.dp))
            Row {
                SoftButton("复制地址", { copyText(baseUrl) })
                SoftButton("复制 API Key", { copyText(config.apiKey) })
                if (config.allowLan) Tag("已开启局域网访问", Color(0xFFFFC46B))
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth()) {
            Panel("已配置渠道", Modifier.weight(1f)) {
                KeyValueRow("ai- 免费 Key", "${prefs.geminiApiKeys.size} 个")
                KeyValueRow("ver- Express", "${prefs.vertexKeys.size} 个")
                KeyValueRow("rb- Robin", "${prefs.robinAccounts.size} 个")
                KeyValueRow("pg- Playground", "${prefs.accounts.count { it.cookieSource == AccountCookieSource.JAR }} 个")
            }
            Spacer(Modifier.width(12.dp))
            Panel("网络代理", Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tag(if (proxyRunning) "已连接" else "未连接", if (proxyRunning) Color(0xFF57D7C8) else Color(0xFFB7AFCB))
                    Spacer(Modifier.width(8.dp))
                    if (proxyRunning) Tag(if (proxyTun) "TUN 全局" else "仅本地端口", Color(0xFFFFC46B))
                }
                Spacer(Modifier.height(6.dp))
                KeyValueRow("当前订阅", proxyCurrent?.name?.ifBlank { "未命名订阅" } ?: "尚未添加")
                KeyValueRow("模式与出口", proxyCurrent?.modeLabel ?: "—")
                KeyValueRow("混合端口", "127.0.0.1:${runtime.proxy.mixedPort.value}（HTTP / SOCKS5）")
            }
        }
        Spacer(Modifier.height(12.dp))
        Panel("最近日志") {
            if (logs.isEmpty()) {
                Text("暂无日志", color = Color(0xFF8E86AC), fontSize = 12.sp)
            } else {
                logs.takeLast(8).reversed().forEach { entry ->
                    Row(Modifier.padding(vertical = 2.dp)) {
                        Text(
                            entry.timestamp.substringAfter('T').take(8),
                            color = Color(0xFF7E769C), fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                            modifier = Modifier.width(70.dp),
                        )
                        Text("${entry.category} · ${entry.message}", color = Color(0xFFCFC8E6), fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Panel("接入提示") {
            Text(
                "· SillyTavern / 酒馆扩展：Base URL 填 $baseUrl（或 http://127.0.0.1:${config.port}），API Key 填本地 Key；模型列表以「模型目录」页为准。\n" +
                    "· 需要走代理访问 Google 时，先到「网络代理 · TUN」添加订阅并启动；TUN 模式会接管系统全局流量，仅本地端口模式需自行把客户端指向 127.0.0.1:${runtime.proxy.mixedPort.value}。\n" +
                    "· 数据保存在本机目录：" + DesktopPaths.root.absolutePath + "（设置文件含凭据，请勿分享）。",
                color = Color(0xFFBDB6D6), fontSize = 12.sp, lineHeight = 19.sp,
            )
        }
    }
}

// ============================== 渠道与密钥 ==============================

@Composable
private fun ChannelsTab(runtime: DesktopRuntime) {
    val scope = rememberCoroutineScope()
    val prefs by runtime.state.state.collectAsState()
    val robinMessage by runtime.robinAuthMessage.collectAsState()
    val robinRunning by runtime.robinAuthRunning.collectAsState()
    val robinUrl by runtime.robinAuthUrl.collectAsState()
    var geminiInput by remember { mutableStateOf("") }
    var geminiLabel by remember { mutableStateOf("") }
    var vertexInput by remember { mutableStateOf("") }
    var vertexLabel by remember { mutableStateOf("") }
    var localMessage by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageTitle("渠道密钥", "ai- 免费 API Key · ver- Vertex Express · rb- Robin OAuth · pg- Playground 内嵌登录")
        localMessage?.let {
            Text(it, color = if (it.contains("失败") || it.contains("请输入")) Color(0xFFFF8899) else Color(0xFF57D7C8), fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
        }

        Panel("Gemini API 免费 Key（ai- 模型）") {
            Text("从 Google AI Studio 创建的 AIza… Key；按 Key 轮询，带 RPM / 每日配额与冷却。", color = Color(0xFF948CB5), fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(geminiInput, { geminiInput = it }, Modifier.weight(1f), singleLine = true, label = { Text("AIza… Key") })
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(geminiLabel, { geminiLabel = it }, Modifier.width(140.dp), singleLine = true, label = { Text("备注（可选）") })
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    scope.launch {
                        runCatching { runtime.addGeminiKey(geminiInput, geminiLabel) }
                            .onSuccess { localMessage = "已添加密钥：$it"; geminiInput = ""; geminiLabel = "" }
                            .onFailure { localMessage = "添加失败：${it.message}" }
                    }
                }) { Text("添加") }
            }
            Spacer(Modifier.height(8.dp))
            val statuses = runtime.geminiApi.keyStatuses()
            if (statuses.isEmpty()) {
                Text("尚未添加 ai- Key", color = Color(0xFF8E86AC), fontSize = 12.sp)
            } else {
                statuses.forEach { st ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(st.label, fontSize = 13.sp, color = Color(0xFFF0ECFA), modifier = Modifier.width(120.dp))
                        Text(st.masked, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFBDB6D6), modifier = Modifier.width(180.dp))
                        if (st.cooling) Tag("冷却中", Color(0xFFFFC46B)) else Tag("可用", Color(0xFF57D7C8))
                        Spacer(Modifier.width(8.dp))
                        Text("调用 ${st.uses} · 错误 ${st.errors}${if (st.lastError.isBlank()) "" else " · ${st.lastError.take(40)}"}", fontSize = 11.sp, color = Color(0xFF948CB5), modifier = Modifier.weight(1f))
                        TextButton(onClick = { scope.launch { runtime.removeGeminiKey(st.id) } }) { Text("删除", color = Color(0xFFFF8899), fontSize = 12.sp) }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        Panel("Vertex Express Key（ver- 模型）") {
            Text("Vertex AI Express 模式 API Key（AQ. 开头），免费层按模型有 RPM 限制。", color = Color(0xFF948CB5), fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(vertexInput, { vertexInput = it }, Modifier.weight(1f), singleLine = true, label = { Text("AQ.… Key") })
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(vertexLabel, { vertexLabel = it }, Modifier.width(140.dp), singleLine = true, label = { Text("备注（可选）") })
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    scope.launch {
                        runCatching { runtime.addVertexKey(vertexInput, vertexLabel) }
                            .onSuccess { localMessage = "已添加密钥：$it"; vertexInput = ""; vertexLabel = "" }
                            .onFailure { localMessage = "添加失败：${it.message}" }
                    }
                }) { Text("添加") }
            }
            Spacer(Modifier.height(8.dp))
            val statuses = runtime.vertex.keyStatuses()
            if (statuses.isEmpty()) {
                Text("尚未添加 ver- Key", color = Color(0xFF8E86AC), fontSize = 12.sp)
            } else {
                statuses.forEach { st ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(st.label, fontSize = 13.sp, color = Color(0xFFF0ECFA), modifier = Modifier.width(120.dp))
                        Text(st.masked, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFBDB6D6), modifier = Modifier.width(180.dp))
                        if (st.cooling) Tag("冷却中", Color(0xFFFFC46B)) else Tag("可用", Color(0xFF57D7C8))
                        Spacer(Modifier.width(8.dp))
                        Text("调用 ${st.uses} · 错误 ${st.errors}${if (st.lastError.isBlank()) "" else " · ${st.lastError.take(40)}"}", fontSize = 11.sp, color = Color(0xFF948CB5), modifier = Modifier.weight(1f))
                        TextButton(onClick = { scope.launch { runtime.removeVertexKey(st.id) } }) { Text("删除", color = Color(0xFFFF8899), fontSize = 12.sp) }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        Panel("Robin 账号（rb- 模型，Google 账号授权）") {
            Text("点击下方按钮后会在浏览器打开 Google 授权页面，授权完成会自动回到本应用（本机 127.0.0.1:${com.gggateway.gateway.RobinOAuth.REDIRECT_PORT} 回环回调）。", color = Color(0xFF948CB5), fontSize = 12.sp)
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { runtime.beginRobinAuth() }, enabled = !robinRunning) { Text(if (robinRunning) "等待浏览器授权…" else "浏览器授权 Google 账号") }
                if (robinRunning) {
                    SoftButton("取消", { runtime.cancelRobinAuth() })
                    SoftButton("复制授权链接", { robinUrl?.let { copyText(it) } })
                }
            }
            (robinMessage ?: "").takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = if (it.contains("失败") || it.contains("无法")) Color(0xFFFF8899) else Color(0xFF57D7C8), fontSize = 12.sp)
            }
            Spacer(Modifier.height(10.dp))
            val statuses = runtime.robin.statuses()
            if (statuses.isEmpty()) {
                Text("尚未授权 Robin 账号", color = Color(0xFF8E86AC), fontSize = 12.sp)
            } else {
                statuses.forEach { st ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(st.label, fontSize = 13.sp, color = Color(0xFFF0ECFA))
                                Spacer(Modifier.width(8.dp))
                                Tag(if (st.signedIn && !st.loginRequired) "已授权" else "需重新授权", if (st.signedIn && !st.loginRequired) Color(0xFF57D7C8) else Color(0xFFFF8899))
                                if (st.tier.isNotBlank()) {
                                    Spacer(Modifier.width(6.dp)); Tag("档位 ${st.tier}", Color(0xFFFFC46B))
                                }
                                if (st.cooling) { Spacer(Modifier.width(6.dp)); Tag("冷却中", Color(0xFFFFC46B)) }
                            }
                            Text(
                                listOf(st.email.ifBlank { "未读取到邮箱" }, "调用 ${st.uses}", "错误 ${st.errors}", st.lastError.take(60)).filter { it.isNotBlank() }.joinToString(" · "),
                                fontSize = 11.sp, color = Color(0xFF948CB5),
                            )
                        }
                        SoftButton("刷新", { scope.launch { runtime.refreshRobinAccount(st.id) } })
                        SoftButton(if (st.enabled) "停用" else "启用", { scope.launch { runtime.setRobinEnabled(st.id, !st.enabled) } })
                        SoftButton("删除", { scope.launch { runtime.removeRobinAccount(st.id) } }, danger = true)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        Panel("Playground 账号（pg- 模型，内嵌 Chromium 登录）") {
            val pgBusy by runtime.playgroundBusy.collectAsState()
            val pgMessage by runtime.playgroundMessage.collectAsState()
            Text(
                "点击下方按钮会打开内嵌 Chromium 窗口登录 Google AI Studio（首次使用会自动下载 Chromium 内核）。登录完成后点窗口里的「完成登录」，桌面端会保存 Google 登录 Cookie，并利用内嵌空壳页完成 WAA 签名。",
                color = Color(0xFF948CB5), fontSize = 12.sp, lineHeight = 18.sp,
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = {
                        runtime.playgroundMessage.value = null
                        runtime.playgroundBusy.value = true
                        PlaygroundLoginWindow(runtime).open()
                    },
                    enabled = !pgBusy,
                ) { Text(if (pgBusy) "登录窗口已打开…" else "打开内嵌浏览器登录 AI Studio") }
                Spacer(Modifier.width(10.dp))
                if (pgBusy) {
                    Text("请在弹出的窗口中完成 Google 登录，然后点「完成登录」", color = Color(0xFF948CB5), fontSize = 12.sp)
                }
            }
            (pgMessage ?: "").takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    it,
                    color = if (it.contains("失败") || it.contains("未检测") || it.contains("无法")) Color(0xFFFF8899) else Color(0xFF57D7C8),
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            val pgAccounts = prefs.accounts.filter { it.cookieSource == AccountCookieSource.JAR }
            if (pgAccounts.isEmpty()) {
                Text("尚未保存 Playground 账号", color = Color(0xFF8E86AC), fontSize = 12.sp)
            } else {
                pgAccounts.forEach { account ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(account.label, fontSize = 13.sp, color = Color(0xFFF0ECFA))
                                Spacer(Modifier.width(8.dp))
                                Tag(
                                    if (account.signedIn && !account.loginRequired) "已登录" else "需重新登录",
                                    if (account.signedIn && !account.loginRequired) Color(0xFF57D7C8) else Color(0xFFFF8899),
                                )
                                if (account.enabled) {
                                    Spacer(Modifier.width(6.dp))
                                    Tag("已启用", Color(0xFFFFC46B))
                                }
                            }
                            Text(
                                listOf(
                                    account.email.ifBlank { "未读取到邮箱" },
                                    "Cookie ${account.storedCookies.size} 条",
                                    "成功 ${account.successes} · 失败 ${account.failures}",
                                ).joinToString(" · "),
                                fontSize = 11.sp, color = Color(0xFF948CB5),
                            )
                        }
                        SoftButton("刷新", {
                            scope.launch {
                                runCatching { runtime.refreshPlaygroundAccount(account.id) }
                                    .onFailure { runtime.playgroundMessage.value = "刷新失败：${it.message}" }
                            }
                        })
                        SoftButton(if (account.enabled) "停用" else "启用", { scope.launch { runtime.setPlaygroundAccountEnabled(account.id, !account.enabled) } })
                        SoftButton("重新登录", {
                            runtime.playgroundMessage.value = null
                            runtime.playgroundBusy.value = true
                            PlaygroundLoginWindow(runtime).open()
                        })
                        SoftButton("删除", { scope.launch { runtime.removePlaygroundAccount(account.id) } }, danger = true)
                    }
                }
            }
        }
    }
}

// ============================== 模型目录 ==============================

@Composable
private fun ModelsTab(runtime: DesktopRuntime) {
    val scope = rememberCoroutineScope()
    val phase by runtime.gateway.phase.collectAsState()
    val prefs by runtime.state.state.collectAsState()
    val models = remember { mutableStateListOf<String>() }
    var message by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        scope.launch {
            message = "正在读取 /v1/models…"
            try {
                val list = withContext(Dispatchers.IO) {
                    val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
                    val url = "http://127.0.0.1:${prefs.config.port}/v1/models"
                    client.newCall(
                        Request.Builder().url(url).header("Authorization", "Bearer ${prefs.config.apiKey}").build(),
                    ).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) error("HTTP ${resp.code}：${body.take(160)}")
                        val json = JSONObject(body)
                        val data = json.optJSONArray("data") ?: error("响应缺少 data 字段")
                        buildList {
                            for (i in 0 until data.length()) {
                                data.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }?.let { add(it) }
                            }
                        }
                    }
                }
                models.clear()
                models.addAll(list)
                message = "共 ${list.size} 个模型"
            } catch (error: Exception) {
                message = "读取模型目录失败：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }

    LaunchedEffect(phase) { if (phase == GatewayPhase.RUNNING) refresh() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageTitle("模型目录", "显示渠道汇总后的可用模型（来自本地 /v1/models）")
        Panel("模型列表") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { refresh() }, enabled = phase == GatewayPhase.RUNNING) { Text("刷新模型列表") }
                Spacer(Modifier.width(10.dp))
                Text(message ?: if (phase == GatewayPhase.RUNNING) "点击刷新读取最新列表" else "请先在「概览」启动本地服务", color = Color(0xFF948CB5), fontSize = 12.sp)
            }
            Spacer(Modifier.height(10.dp))
            if (models.isEmpty()) {
                Text("暂无模型", color = Color(0xFF8E86AC), fontSize = 12.sp)
            } else {
                val grouped = models.groupBy { id ->
                    when {
                        id.startsWith("fusion-") -> "fusion- · 融合模式（跨渠道随机调用）"
                        id.startsWith("ai-") -> "ai- · Gemini API 免费 Key"
                        id.startsWith("ver-") -> "ver- · Vertex Express"
                        id.startsWith("rb-") -> "rb- · Robin"
                        id.startsWith("pg-") -> "pg- · Playground"
                        else -> "其他"
                    }
                }
                grouped.forEach { (group, ids) ->
                    Text(group, color = brandPurple, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                    ids.sorted().forEach { id ->
                        Text(id, color = Color(0xFFDAD4EE), fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 2.dp, horizontal = 8.dp))
                    }
                }
            }
        }
    }
}

// ============================== 调用记录 ==============================

@Composable
private fun RecordsTab(runtime: DesktopRuntime) {
    val scope = rememberCoroutineScope()
    val records = remember { mutableStateListOf<InvocationRecord>() }
    var message by remember { mutableStateOf<String?>(null) }

    fun load() {
        scope.launch {
            try {
                val since = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
                val list = runtime.invocations.query(since = since, accountId = null)
                records.clear()
                records.addAll(list.sortedByDescending { it.startedAt })
                message = "最近 7 天共 ${list.size} 条记录"
            } catch (error: Exception) {
                message = "读取记录失败：${error.message ?: error.javaClass.simpleName}"
            }
        }
    }
    LaunchedEffect(Unit) { load() }

    Column(Modifier.fillMaxSize()) {
        PageTitle("调用记录", "保存最近 7 天的本地调用记录（模型、渠道、耗时与 tokens）")
        Panel("记录列表", Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { load() }) { Text("刷新") }
                Spacer(Modifier.width(10.dp))
                Text(message ?: "", color = Color(0xFF948CB5), fontSize = 12.sp)
            }
            Spacer(Modifier.height(8.dp))
            if (records.isEmpty()) {
                Text("暂无调用记录", color = Color(0xFF8E86AC), fontSize = 12.sp)
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    records.take(300).forEach { rec ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(formatTime(rec.startedAt), fontSize = 11.sp, color = Color(0xFF8E86AC), fontFamily = FontFamily.Monospace, modifier = Modifier.width(108.dp))
                            Text(rec.model.ifBlank { rec.path.take(24) }, fontSize = 12.sp, color = Color(0xFFEDEAF5), modifier = Modifier.width(210.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Tag(
                                rec.status.name,
                                when (rec.status.name) {
                                    "SUCCESS", "OK" -> Color(0xFF57D7C8)
                                    "ERROR", "FAILED" -> Color(0xFFFF8899)
                                    else -> Color(0xFFFFC46B)
                                },
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                listOfNotNull(
                                    rec.durationMs?.let { "${it} ms" },
                                    rec.totalTokens?.takeIf { it > 0 }?.let { "$it tok" },
                                    rec.accountLabel.takeIf { it.isNotBlank() },
                                    rec.error?.take(40),
                                ).joinToString(" · "),
                                fontSize = 11.sp, color = Color(0xFFBDB6D6), modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

// ============================== 网络代理 ==============================

@Composable
private fun ProxyTab(runtime: DesktopRuntime) {
    val scope = rememberCoroutineScope()
    val proxy = runtime.proxy
    val subs by proxy.subscriptions.collectAsState()
    val activeId by proxy.activeId.collectAsState()
    val current by proxy.current.collectAsState()
    val running by proxy.running.collectAsState()
    val busy by proxy.busy.collectAsState()
    val message by proxy.message.collectAsState()
    val tunEnabled by proxy.tunEnabled.collectAsState()
    val isAdmin by proxy.isAdmin.collectAsState()
    var urlInput by remember { mutableStateOf("") }
    var nameInput by remember { mutableStateOf("") }
    var logTail by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageTitle("网络代理 · TUN", "Clash 订阅 → sing-box：TUN 全局代理需要管理员权限；也可仅用本地 mixed 端口")
        Panel("代理状态") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tag(if (running) "已连接" else "未连接", if (running) Color(0xFF57D7C8) else Color(0xFFB7AFCB))
                Spacer(Modifier.width(8.dp))
                if (running) Tag(if (tunEnabled) "TUN 全局模式" else "本地端口模式", Color(0xFFFFC46B))
                Spacer(Modifier.width(8.dp))
                Text("当前权限：" + if (isAdmin) "管理员" else "普通用户（TUN 需要管理员）", fontSize = 12.sp, color = if (isAdmin) Color(0xFF57D7C8) else Color(0xFFFFC46B))
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = { scope.launch { if (running) proxy.stopProxy() else proxy.startProxy() } },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = if (running) Color(0xFF4B4268) else brandPurple),
                ) { Text(if (running) "停止代理" else "启动代理") }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = tunEnabled, onCheckedChange = { checked -> scope.launch { proxy.setTunEnabled(checked) } }, enabled = !busy)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text("TUN 模式（全局透明代理）", color = Color(0xFFEDEAF5), fontSize = 13.sp)
                    Text("开启后由 sing-box 创建虚拟网卡接管全系统流量；需要以管理员身份运行本应用。关闭后仅监听本地 127.0.0.1:${proxy.mixedPort.value}（HTTP/SOCKS5）。", color = Color(0xFF948CB5), fontSize = 11.sp)
                }
            }
            (message ?: "").takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = if (it.contains("失败") || it.contains("需要")) Color(0xFFFF8899) else Color(0xFF57D7C8), fontSize = 12.sp)
            }
            if (!isAdmin) {
                Spacer(Modifier.height(6.dp))
                Text("提示：右键应用图标 / 快捷方式 →「以管理员身份运行」，或关闭 TUN 仅使用本地端口。", color = Color(0xFF948CB5), fontSize = 11.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row {
                SoftButton("查看 sing-box 日志", {
                    logTail = runCatching {
                        val f = DesktopPaths.singBoxLogFile
                        if (!f.isFile) "暂无日志" else f.readText(Charsets.UTF_8).takeLast(1200).ifBlank { "暂无日志" }
                    }.getOrDefault("暂无日志")
                })
                SoftButton("清除提示", { proxy.message.value = null })
            }
            logTail?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFBDB6D6), modifier = Modifier.fillMaxWidth().background(Color(0xFF141020), RoundedCornerShape(8.dp)).padding(10.dp))
            }
        }
        Spacer(Modifier.height(12.dp))

        Panel("添加 / 更新订阅") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(urlInput, { urlInput = it }, Modifier.weight(1f), singleLine = true, label = { Text("Clash 订阅链接（http/https）") })
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(nameInput, { nameInput = it }, Modifier.width(150.dp), singleLine = true, label = { Text("订阅名（可选）") })
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    scope.launch {
                        runCatching { proxy.addSubscription(urlInput, nameInput) }
                            .onSuccess { urlInput = ""; nameInput = "" }
                            .onFailure { proxy.message.value = "添加订阅失败：${it.message ?: it.javaClass.simpleName}" }
                    }
                }, enabled = !busy && urlInput.isNotBlank()) { Text(if (busy) "请稍候…" else "添加 / 更新") }
            }
            Spacer(Modifier.height(6.dp))
            Text("订阅内容仅保存在本机，不会上传；支持 Shadowsocks / VMess / VLESS / Trojan / Hysteria2 / SOCKS / HTTP 节点与常用规则。", color = Color(0xFF8E86AC), fontSize = 11.sp)
        }
        Spacer(Modifier.height(12.dp))

        Panel("我的订阅（${subs.size}）") {
            if (subs.isEmpty()) {
                Text("还没有订阅，先在上方粘贴订阅链接。", color = Color(0xFF8E86AC), fontSize = 12.sp)
            } else {
                subs.forEach { sub ->
                    val active = sub.id == activeId
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp)
                            .background(if (active) brandPurple.copy(alpha = 0.12f) else Color.Transparent, RoundedCornerShape(10.dp))
                            .padding(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(sub.name.ifBlank { "未命名订阅" }, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFF3F0FB))
                            Spacer(Modifier.width(8.dp))
                            if (active) Tag("使用中", Color(0xFF57D7C8))
                            Spacer(Modifier.weight(1f))
                            if (!active) SoftButton("设为当前", { scope.launch { proxy.activate(sub.id) } }, enabled = !busy)
                            SoftButton("刷新", { scope.launch { runCatching { proxy.refreshSubscription(sub.id) }.onFailure { proxy.message.value = "刷新失败：${it.message}" } } }, enabled = !busy)
                            SoftButton("删除", { scope.launch { proxy.removeSubscription(sub.id) } }, enabled = !busy, danger = true)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${sub.nodes.size} 个节点 · ${sub.rules.size} 条规则 · ${sub.modeLabel} · 更新于 ${if (sub.updatedAt > 0) formatTime(sub.updatedAt) else "—"}",
                            fontSize = 11.sp, color = Color(0xFFBDB6D6),
                        )
                        if (sub.url.isNotBlank()) Text(sub.url, fontSize = 11.sp, color = Color(0xFF7E769C), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        current?.let { sub ->
            Panel("当前订阅：${sub.name} · 模式与节点") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { scope.launch { proxy.setMode(ProxyMode.RULE) } },
                        enabled = !busy && sub.hasRules,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (sub.effectiveMode == ProxyMode.RULE) brandPurple else Color(0xFFCFC8E6)),
                    ) { Text(if (sub.hasRules) "规则分流" else "规则分流（订阅无规则）") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = { scope.launch { proxy.setMode(ProxyMode.GLOBAL) } },
                        enabled = !busy,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (sub.effectiveMode == ProxyMode.GLOBAL) brandPurple else Color(0xFFCFC8E6)),
                    ) { Text("全局代理") }
                    Spacer(Modifier.width(14.dp))
                    if (sub.effectiveMode == ProxyMode.RULE) {
                        Switch(checked = sub.autoSelect, onCheckedChange = { checked -> scope.launch { proxy.setAutoSelect(checked) } }, enabled = !busy)
                        Spacer(Modifier.width(6.dp))
                        Text("自动选择（策略组择优）", fontSize = 12.sp, color = Color(0xFFBDB6D6))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("节点（${sub.nodes.size}）· 点击切换；规则模式自动选择时由策略组择优", fontSize = 12.sp, color = Color(0xFF948CB5))
                Spacer(Modifier.height(6.dp))
                Column(Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    sub.nodes.forEach { node ->
                        val chosen = sub.highlightedTag == node.tag
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp)
                                .background(if (chosen) brandPurple.copy(alpha = 0.20f) else Color.Transparent, RoundedCornerShape(8.dp))
                                .clickable(enabled = !busy) { scope.launch { proxy.selectNode(node.tag) } }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(node.tag, fontSize = 12.sp, color = Color(0xFFEDEAF5), modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${node.type} · ${node.server}:${node.port}", fontSize = 11.sp, color = Color(0xFF8E86AC))
                        }
                    }
                }
            }
        }
    }
}

// ============================== 设置 ==============================

@Composable
private fun SettingsTab(runtime: DesktopRuntime) {
    val scope = rememberCoroutineScope()
    val prefs by runtime.state.state.collectAsState()
    val config = prefs.config
    var portText by remember(config.port) { mutableStateOf(config.port.toString()) }
    var timeoutText by remember(config.headerTimeoutSeconds) { mutableStateOf(config.headerTimeoutSeconds.toString()) }
    var allowLan by remember(config.allowLan) { mutableStateOf(config.allowLan) }
    var message by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageTitle("设置", "本地服务端口、鉴权与数据目录")
        message?.let {
            Text(it, color = if (it.contains("失败")) Color(0xFFFF8899) else Color(0xFF57D7C8), fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
        }
        Panel("本地服务") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(portText, { portText = it.filter { c -> c.isDigit() } }, Modifier.width(160.dp), singleLine = true, label = { Text("端口（1025-65535）") })
                Spacer(Modifier.width(10.dp))
                OutlinedTextField(timeoutText, { timeoutText = it.filter { c -> c.isDigit() } }, Modifier.width(190.dp), singleLine = true, label = { Text("等待响应头超时（秒）") })
                Spacer(Modifier.width(14.dp))
                Switch(checked = allowLan, onCheckedChange = { allowLan = it })
                Spacer(Modifier.width(6.dp))
                Text("允许局域网访问", fontSize = 12.sp, color = Color(0xFFBDB6D6))
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(config.apiKey, {}, Modifier.weight(1f), singleLine = true, label = { Text("本地 API Key") }, readOnly = true)
                Spacer(Modifier.width(8.dp))
                SoftButton("复制", { copyText(config.apiKey) })
                SoftButton("重新生成", {
                    scope.launch {
                        runtime.updateConfig { it.copy(apiKey = com.gggateway.gateway.LocalApiKey.generate()) }
                        message = "已重新生成 API Key（如服务正在运行请重启生效）"
                    }
                })
            }
            Spacer(Modifier.height(10.dp))
            Button(onClick = {
                scope.launch {
                    val port = portText.toIntOrNull()
                    val timeout = timeoutText.toIntOrNull()
                    runCatching {
                        require(port != null && port in 1025..65535) { "端口需在 1025-65535 之间" }
                        require(timeout != null && timeout in 15..600) { "超时需在 15-600 秒之间" }
                        runtime.updateConfig { it.copy(port = port, headerTimeoutSeconds = timeout, allowLan = allowLan) }
                    }.onSuccess { message = "设置已保存" + if (runtime.gateway.phase.value == GatewayPhase.RUNNING) "（端口/鉴权变更需在概览页重启服务后生效）" else "" }
                        .onFailure { message = "保存失败：${it.message}" }
                }
            }) { Text("保存设置") }
        }
        Spacer(Modifier.height(12.dp))
        Panel("数据与日志") {
            KeyValueRow("数据目录", DesktopPaths.root.absolutePath, mono = true)
            KeyValueRow("设置文件", DesktopPaths.settingsFile.absolutePath, mono = true)
            KeyValueRow("代理目录", DesktopPaths.proxyDir.absolutePath, mono = true)
            KeyValueRow("sing-box 内核", if (DesktopPaths.singBoxExe.isFile) DesktopPaths.singBoxExe.absolutePath else "未下载（首次启动代理时自动获取）", mono = true)
            Spacer(Modifier.height(8.dp))
            Row {
                SoftButton("打开数据目录", { runCatching { java.awt.Desktop.getDesktop().open(DesktopPaths.root) } })
                SoftButton("打开代理目录", { runCatching { java.awt.Desktop.getDesktop().open(DesktopPaths.proxyDir) } })
            }
        }
        Spacer(Modifier.height(12.dp))
        Panel("关于桌面版") {
            Text(
                "汇星桥 Desktop v0.1.0（与 Android v0.3.55 共用 gateway 引擎）\n" +
                    "· 可用渠道：ai- 免费 Key、ver- Vertex Express、rb- Robin（浏览器 OAuth）、pg- Playground（内嵌 Chromium 登录 + WAA 签名）。\n" +
                    "· 融合模式（概览页开关）：把多渠道同名模型合并为 fusion-<模型>，每次请求由后台随机选渠道调用。\n" +
                    "· 代理：Clash 订阅 → sing-box；TUN 模式需管理员权限，未提权时可只用本地 mixed 端口。\n" +
                    "· 本软件为本地工具，所有凭据仅保存在本机；请遵守相关服务条款与当地法律法规。",
                color = Color(0xFFBDB6D6), fontSize = 12.sp, lineHeight = 19.sp,
            )
        }
    }
}

// ============================== 入口 ==============================

fun main(args: Array<String>) {
    // --home=<目录> 可覆盖数据目录（自检 / 实测 / 便携使用都无需改环境变量）
    args.firstOrNull { it.startsWith("--home=") }?.substringAfter("--home=")?.trim()?.takeIf { it.isNotEmpty() }?.let {
        System.setProperty("hxq.home", it)
    }
    if (args.contains("--selftest")) {
        runSelfTest()
        return
    }
    args.indexOf("--tun-e2e").takeIf { it >= 0 }?.let { index ->
        val resultFile = args.getOrNull(index + 1)?.takeIf { it.isNotBlank() }?.let(::File)
        runTunE2E(resultFile)
        return
    }
    args.indexOf("--cef-selftest").takeIf { it >= 0 }?.let { index ->
        val resultFile = args.getOrNull(index + 1)?.takeIf { it.isNotBlank() }?.let(::File)
        runCefSelfTest(resultFile)
        return
    }
    args.indexOf("--robin-selftest").takeIf { it >= 0 }?.let { index ->
        val resultFile = args.getOrNull(index + 1)?.takeIf { it.isNotBlank() }?.let(::File)
        runRobinSelfTest(resultFile)
        return
    }
    args.indexOf("--desktop-selftest").takeIf { it >= 0 }?.let { index ->
        val resultFile = args.getOrNull(index + 1)?.takeIf { it.isNotBlank() }?.let(::File)
        runDesktopSelfTest(resultFile)
        return
    }
    args.indexOf("--pg-selftest").takeIf { it >= 0 }?.let { index ->
        val resultFile = args.getOrNull(index + 1)?.takeIf { it.isNotBlank() }?.let(::File)
        runPlaygroundSelfTest(resultFile)
        return
    }
    if (args.contains("--single-instance-probe")) {
        val probe = SingleInstance.acquire { }
        if (probe == null) {
            println("SECOND=notified")
            kotlin.system.exitProcess(0)
        }
        probe.close()
        println("SECOND=acquired")
        kotlin.system.exitProcess(1)
    }

    // 单实例：已有实例时通知其显示窗口并退出
    val showSignal = MutableStateFlow(0L)
    val instance = SingleInstance.acquire {
        showSignal.value = showSignal.value + 1
    }
    if (instance == null) {
        println("汇星桥 Desktop 已在运行，已唤起现有窗口")
        return
    }
    val runtime = DesktopRuntime()
    try {
        application {
            val windowState = rememberWindowState(width = 1180.dp, height = 800.dp, position = WindowPosition(Alignment.Center))
            var windowVisible by remember { mutableStateOf(true) }
            var trayInstalled by remember { mutableStateOf(false) }
            val uiScope = rememberCoroutineScope()
            val exitApp = {
                trayInstalled = false
                windowVisible = false
                runCatching { runtime.shutdown() }
                exitApplication()
            }
            DisposableEffect(Unit) {
                val tray = DesktopTray(
                    runtime = runtime,
                    onShow = { uiScope.launch { windowVisible = true; windowState.isMinimized = false } },
                    onExit = { uiScope.launch { exitApp() } },
                )
                trayInstalled = tray.install()
                println("汇星桥 Desktop 已启动（托盘=" + (if (trayInstalled) "已安装" else "不可用") + "，数据目录=" + DesktopPaths.root.absolutePath + "）")
                val job = uiScope.launch {
                    showSignal.collect { value ->
                        if (value > 0L) {
                            windowVisible = true
                            windowState.isMinimized = false
                        }
                    }
                }
                onDispose {
                    job.cancel()
                    tray.dispose()
                }
            }
            Window(
                onCloseRequest = {
                    if (trayInstalled) {
                        windowVisible = false
                    } else {
                        exitApp()
                    }
                },
                visible = windowVisible,
                title = "汇星桥 Desktop · 本地 Gemini 网关 + TUN 代理",
                state = windowState,
            ) {
                LaunchedEffect(windowVisible) {
                    if (windowVisible) {
                        runCatching {
                            window.toFront()
                            window.requestFocus()
                        }
                    }
                }
                DesktopApp(runtime)
            }
        }
    } finally {
        instance.close()
    }
}
