package com.gggateway.app

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ProxyScreen() {
    val context = LocalContext.current
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val settings by ProxyStore.state.collectAsStateWithLifecycle()
    val subscriptions by ProxyStore.subscriptions.collectAsStateWithLifecycle()
    val running by ProxyVpnState.running.collectAsStateWithLifecycle()
    val connecting by ProxyVpnState.connecting.collectAsStateWithLifecycle()
    val serviceError by ProxyVpnState.error.collectAsStateWithLifecycle()
    val activeNode by ProxyVpnState.nodeName.collectAsStateWithLifecycle()
    val latency by ProxyLatency.results.collectAsStateWithLifecycle()
    val testing by ProxyLatency.testing.collectAsStateWithLifecycle()
    val tunnelMillis by ProxyLatency.tunnelMillis.collectAsStateWithLifecycle()
    val tunnelTesting by ProxyLatency.tunnelTesting.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme

    var url by rememberSaveable { mutableStateOf("") }
    var subName by rememberSaveable { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<ProxySettings?>(null) }
    var pendingRename by remember { mutableStateOf<ProxySettings?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageError by remember { mutableStateOf(false) }

    fun startService() {
        runCatching { ContextCompat.startForegroundService(context, ProxyVpnService.start(context)) }
            .onFailure { toast("无法启动网络代理：${it.message ?: it.javaClass.simpleName}") }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startService()
        } else {
            toast("未授予 VPN 权限，无法建立代理连接")
        }
    }

    fun connect() {
        val prepare: Intent? = VpnService.prepare(context)
        if (prepare != null) permissionLauncher.launch(prepare) else startService()
    }

    fun disconnect() {
        runCatching { context.startService(ProxyVpnService.stop(context)) }
            .onFailure { toast("断开失败：${it.message ?: it.javaClass.simpleName}") }
    }

    fun restartIfRunning() {
        if (running || connecting) startService()
    }

    fun measureAll() {
        scope.launch { ProxyLatency.measureAll(settings.nodes) }
    }

    // 订阅操作统一的结果说明。
    fun summary(sub: ProxySubscriptionContent): String = buildString {
        append("${sub.nodes.size} 个节点")
        if (sub.infoNodesSkipped > 0) append("（跳过 ${sub.infoNodesSkipped} 条流量/官网等信息节点）")
        if (sub.rules.isNotEmpty()) {
            append(" · ${sub.groups.size} 个策略组 · ${sub.rules.size} 条规则，已启用规则分流")
            if (sub.unsupportedRules > 0) append("（${sub.unsupportedRules} 条暂不支持的规则已忽略）")
        } else {
            append(" · 订阅不含分流规则，将使用全局模式")
        }
    }

    fun displayName(value: ProxySettings): String = value.name.ifBlank { "未命名订阅" }

    // 切换到另一个订阅：清掉旧订阅的测速结果，已连接时自动重连。
    fun useSubscription(target: ProxySettings) {
        if (target.id == settings.id) return
        ProxyStore.activate(target.id)
        ProxyLatency.prune(emptySet())
        message = "已切换到订阅「${displayName(target)}」"
        messageError = false
        restartIfRunning()
        scope.launch { ProxyLatency.measureAll(target.nodes) }
    }

    fun updateSubscription(target: ProxySettings) {
        val cleanUrl = target.subscriptionUrl.trim()
        message = null
        messageError = false
        if (cleanUrl.isEmpty()) {
            message = "「${displayName(target)}」没有保存订阅链接，请删除后重新添加"
            messageError = true
            return
        }
        busyId = target.id
        val targetId = target.id
        scope.launch {
            try {
                val fetched = ProxySubscription.fetch(cleanUrl)
                val sub = withContext(Dispatchers.Default) { ProxyConfig.parseSubscription(fetched.body) }
                ProxyStore.updateSubscription(targetId, sub, fetched.name)
                val nameNow = ProxyStore.subscriptions.value.firstOrNull { it.id == targetId }?.let { displayName(it) }.orEmpty()
                message = "已更新「${nameNow.ifBlank { "未命名订阅" }}」：${summary(sub)}"
                messageError = false
                if (ProxyStore.state.value.id == targetId) {
                    // 正在使用的订阅更新了节点：清空旧测速结果并自动重测；已连接则重载配置。
                    ProxyLatency.prune(emptySet())
                    restartIfRunning()
                    ProxyLatency.measureAll(sub.nodes)
                }
            } catch (error: Exception) {
                message = "更新「${displayName(target)}」失败：${error.message ?: error.javaClass.simpleName}"
                messageError = true
            } finally {
                busyId = ""
            }
        }
    }

    // 连上后测一次隧道延迟，断开后清空。
    LaunchedEffect(running) {
        if (running) ProxyLatency.measureTunnel() else ProxyLatency.clearTunnel()
    }

    // 首次进入且还没有延迟数据时自动测速一次（全部节点同时进行）。
    LaunchedEffect(settings.nodes) {
        if (settings.nodes.isNotEmpty() && ProxyLatency.results.value.isEmpty() && ProxyLatency.testing.value.isEmpty()) {
            ProxyLatency.measureAll(settings.nodes)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            GatewayCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(shape = CircleShape, color = colors.secondary.copy(alpha = 0.14f), modifier = Modifier.size(36.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(BridgeIcons.Globe, contentDescription = null, modifier = Modifier.size(19.dp), tint = colors.secondary)
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("网络代理", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        when {
                            connecting -> Text(
                                "正在连接…",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            running -> {
                                // 订阅名和模式/节点分两行显示，避免挤在一行被省略号截断看不到节点。
                                Text(
                                    "已连接 · " + displayName(settings),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.primary,
                                )
                                Text(
                                    settings.modeLabel.ifBlank { activeNode },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            settings.effectiveMode == ProxyMode.RULE -> Text(
                                "未连接 · 规则模式按订阅分流",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            else -> Text(
                                "未连接 · 全局模式走所选节点",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                    if (connecting) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (running) {
                        FilledTonalButton(
                            onClick = { disconnect() },
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.medium,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.errorContainer,
                                contentColor = colors.error,
                            ),
                        ) { Text("断开连接") }
                    } else {
                        Button(
                            onClick = { connect() },
                            enabled = !connecting && settings.nodes.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.medium,
                        ) { Text(if (connecting) "连接中…" else "连接 VPN") }
                    }
                }
                if (running) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("隧道延迟", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (tunnelTesting) {
                                CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                            }
                            Text(
                                when {
                                    tunnelMillis != null -> "${tunnelMillis} ms"
                                    tunnelTesting -> "测量中…"
                                    else -> "不可用"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = latencyColor(tunnelMillis, colors),
                            )
                            TextButton(
                                onClick = { scope.launch { ProxyLatency.measureTunnel() } },
                                enabled = !tunnelTesting,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text("重测", style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                }
                if (settings.nodes.isEmpty() && !running) {
                    Text(
                        "请先在下方导入 Clash 订阅，选择节点后再连接。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                serviceError?.let { error ->
                    Text("连接失败：$error", style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
                Text(
                    "开启后设备流量由本机 sing-box 转发；规则模式下直连/拦截/代理完全按订阅策略组与规则分流，全局模式则全部经所选节点。本机回环 127.0.0.1 与局域网/私有地址始终直连。Android 同时只允许一个 VPN，开启后会替换其他 VPN 连接。",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }

        item {
            GatewayCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("订阅（${subscriptions.size}）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (subscriptions.isNotEmpty()) {
                        Text("各自独立保存 · 同一时刻只用一个", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                }
                if (subscriptions.isEmpty()) {
                    Text(
                        "还没有订阅。添加后可同时保存多个订阅（机场），需要时在列表里切换使用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                subscriptions.forEach { s ->
                    SubscriptionItem(
                        item = s,
                        active = s.id == settings.id,
                        busy = busyId == s.id,
                        enabled = !importing && busyId.isEmpty(),
                        onUse = { useSubscription(s) },
                        onUpdate = { updateSubscription(s) },
                        onRename = { pendingRename = s },
                        onDelete = { pendingDelete = s },
                    )
                }
                OutlinedTextField(
                    value = subName,
                    onValueChange = { subName = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("订阅名称（可选）") },
                    placeholder = { Text("留空则用订阅自带名称，读不到时用域名") },
                    singleLine = true,
                    enabled = !importing && busyId.isEmpty(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("新的 Clash 订阅链接") },
                    placeholder = { Text("https://example.com/subscribe?token=…") },
                    singleLine = true,
                    enabled = !importing && busyId.isEmpty(),
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val target = url.trim()
                            if (target.isEmpty()) return@Button
                            val preferredName = subName.trim()
                            importing = true
                            message = null
                            messageError = false
                            scope.launch {
                                try {
                                    val fetched = ProxySubscription.fetch(target)
                                    val sub = withContext(Dispatchers.Default) { ProxyConfig.parseSubscription(fetched.body) }
                                    val added = ProxyStore.addSubscription(target, sub, preferredName, fetched.name)
                                    url = ""
                                    subName = ""
                                    message = "已添加订阅「${displayName(added)}」：${summary(sub)}"
                                    messageError = false
                                    // 新添加的订阅会立即成为当前订阅：清空旧测速结果、已连接则重载配置。
                                    ProxyLatency.prune(emptySet())
                                    restartIfRunning()
                                    ProxyLatency.measureAll(sub.nodes)
                                } catch (error: Exception) {
                                    message = error.message ?: error.javaClass.simpleName
                                    messageError = true
                                } finally {
                                    importing = false
                                }
                            }
                        },
                        enabled = !importing && busyId.isEmpty() && url.isNotBlank(),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        if (importing) {
                            CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = colors.onPrimary)
                            Text("添加中…", Modifier.padding(start = 6.dp))
                        } else {
                            Text("添加订阅")
                        }
                    }
                    Text(
                        "支持 Clash YAML：ss / vmess / vless / trojan / hysteria2 等协议；解析策略组、分流规则与 DNS（默认规则模式）。每个订阅的节点、规则、模式与节点选择各自保存，添加后立即切换为当前订阅；链接重复会更新原订阅（填了名称会同时改名）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
                message?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = if (messageError) colors.error else colors.primary)
                }
            }
        }

        if (settings.nodes.isNotEmpty()) {
            item {
                GatewayCard(spacing = 8.dp) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("代理模式", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ModeOption("规则分流", selected = settings.effectiveMode == ProxyMode.RULE, enabled = settings.hasRules) {
                                if (settings.mode != ProxyMode.RULE) {
                                    ProxyStore.setMode(ProxyMode.RULE)
                                    restartIfRunning()
                                }
                            }
                            ModeOption("全局代理", selected = settings.effectiveMode == ProxyMode.GLOBAL, enabled = true) {
                                if (settings.mode != ProxyMode.GLOBAL) {
                                    ProxyStore.setMode(ProxyMode.GLOBAL)
                                    restartIfRunning()
                                }
                            }
                        }
                    }
                    val summary = remember(settings.rules, settings.groups, settings.hasRules) {
                        if (!settings.hasRules) {
                            "这个订阅里没有可用的分流规则，将按全局代理工作。"
                        } else {
                            val direct = settings.rules.count {
                                it.kind != "MATCH" && it.target.equals("DIRECT", ignoreCase = true)
                            }
                            val reject = settings.rules.count {
                                it.kind != "MATCH" && (it.target.equals("REJECT", ignoreCase = true) || it.target.equals("REJECT-DROP", ignoreCase = true))
                            }
                            "已解析 ${settings.groups.size} 个策略组、${settings.rules.size} 条规则（直连 $direct 条 · 拦截 $reject 条）。规则模式跟随订阅策略组（默认 url-test「自动选择」最快节点）；全局模式忽略规则，全部流量走所选节点。"
                        }
                    }
                    Text(summary, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
            item {
                val allTimedOut = testing.isEmpty() && settings.nodes.isNotEmpty() &&
                    settings.nodes.all { (latency[it.tag] ?: 0) < 0 }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    SectionTitle("节点（${settings.nodes.size}）")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (settings.effectiveMode == ProxyMode.RULE) {
                            TextButton(
                                onClick = {
                                    if (!settings.autoSelect) {
                                        ProxyStore.selectAuto()
                                        restartIfRunning()
                                    }
                                },
                                enabled = !settings.autoSelect,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text(if (settings.autoSelect) "自动选择 ✓" else "自动选择", style = MaterialTheme.typography.labelMedium) }
                        }
                        if (testing.isNotEmpty()) {
                            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                        }
                        TextButton(
                            onClick = { measureAll() },
                            enabled = testing.isEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        ) { Text(if (testing.isNotEmpty()) "测速中…" else "测速", style = MaterialTheme.typography.labelMedium) }
                    }
                }
                if (allTimedOut) {
                    Text(
                        "全部节点测速超时：可能是订阅已过期、节点已失效，或当前网络无法访问这些节点。请先点上方「更新订阅」获取最新节点，或切换 Wi-Fi / 移动网络后点「测速」重试。",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.error,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
                }
            }
            items(settings.nodes, key = { it.tag }) { node ->
                val selected = node.tag == settings.highlightedTag
                Surface(
                    onClick = {
                        if (!settings.autoSelect && settings.selectedTag == node.tag) return@Surface
                        ProxyStore.select(node.tag)
                        restartIfRunning()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = if (selected) colors.primaryContainer.copy(alpha = 0.55f) else colors.surface,
                    border = BorderStroke(1.dp, if (selected) colors.primary.copy(alpha = 0.5f) else colors.outlineVariant),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Icon(
                            if (selected) Icons.Outlined.CheckCircle else BridgeIcons.Globe,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = if (selected) colors.primary else colors.outline,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                node.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${node.type} · ${node.detail}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        LatencyBadge(
                            millis = latency[node.tag],
                            testing = node.tag in testing,
                            onClick = { scope.launch { ProxyLatency.measureOne(node) } },
                        )
                    }
                }
            }
            item {
                Text(
                    "延迟为到节点端口的 TCP 握手耗时（域名解析不计入），点「测速」时全部节点同时开始，点右侧数值可单独重测；hysteria2 为 UDP 协议，其 TCP 握手仅供参考。连接后的「隧道延迟」是经代理访问探测地址的完整耗时。规则模式下点选节点会把它设为主策略组的出口（取代自动选择），点「自动选择」可恢复由 url-test 自动择优；全局模式下点选节点即全局出口。订阅与节点只保存在本机，切换节点或模式时若代理已连接会自动重连。",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.outline,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }
    }

    pendingDelete?.let { target ->
        val rest = subscriptions.count { it.id != target.id }
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除订阅「${displayName(target)}」？") },
            text = {
                Text(
                    when {
                        target.id != settings.id -> "只删除本机保存的这个订阅（${target.nodes.size} 个节点），不影响其它订阅。"
                        rest > 0 -> "这是当前正在使用的订阅。删除后会改用剩下的第一个订阅；代理已连接时会自动重连。"
                        else -> "这是当前唯一在用的订阅，删除后会断开代理连接。"
                    },
                )
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        val wasActive = target.id == settings.id
                        pendingDelete = null
                        ProxyStore.removeSubscription(target.id)
                        val now = ProxyStore.state.value
                        message = "已删除订阅「${displayName(target)}」"
                        messageError = false
                        if (wasActive) {
                            ProxyLatency.prune(emptySet())
                            if (now.nodes.isNotEmpty()) {
                                restartIfRunning()
                                scope.launch { ProxyLatency.measureAll(now.nodes) }
                            } else if (running || connecting) {
                                disconnect()
                            }
                        }
                    },
                ) { Text("删除", color = colors.error) }
            },
        )
    }

    pendingRename?.let { target ->
        RenameSubscriptionDialog(
            target = target,
            onDismiss = { pendingRename = null },
            onSave = { value ->
                ProxyStore.renameSubscription(target.id, value)
                val saved = ProxyStore.subscriptions.value.firstOrNull { it.id == target.id } ?: target
                pendingRename = null
                message = "订阅已改名为「${displayName(saved)}」"
                messageError = false
            },
        )
    }
}

@Composable
private fun RenameSubscriptionDialog(target: ProxySettings, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(target.id) { mutableStateOf(target.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("订阅改名") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { if (it.length <= 40) text = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("订阅名称") },
                    placeholder = { Text("留空则恢复为订阅域名") },
                    singleLine = true,
                )
                Text(
                    "名称只保存在本机，用于界面显示和区分订阅，不影响节点、规则或连接。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text("保存") } },
    )
}

@Composable
private fun SubscriptionItem(
    item: ProxySettings,
    active: Boolean,
    busy: Boolean,
    enabled: Boolean,
    onUse: () -> Unit,
    onUpdate: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val updated = remember(item.updatedAt) {
        if (item.updatedAt <= 0L) "" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.updatedAt))
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (active) colors.primaryContainer.copy(alpha = 0.45f) else colors.surface,
        border = BorderStroke(1.dp, if (active) colors.primary.copy(alpha = 0.5f) else colors.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    if (active) Icons.Outlined.CheckCircle else BridgeIcons.Globe,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = if (active) colors.primary else colors.outline,
                )
                Text(
                    item.name.ifBlank { "未命名订阅" },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (active) {
                    Text(
                        "使用中",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary,
                    )
                }
            }
            Text(
                "${item.nodes.size} 个节点" +
                    (if (updated.isNotBlank()) " · 更新于 $updated" else "") +
                    " · " + (if (item.effectiveMode == ProxyMode.RULE) "规则分流" else "全局代理"),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.subscriptionUrl.isNotBlank()) {
                Text(
                    item.subscriptionUrl,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!active) {
                    TextButton(
                        onClick = onUse,
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) { Text("切换使用", style = MaterialTheme.typography.labelMedium) }
                }
                TextButton(
                    onClick = onRename,
                    enabled = enabled && !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) { Text("改名", style = MaterialTheme.typography.labelMedium) }
                TextButton(
                    onClick = onUpdate,
                    enabled = enabled && !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                        Text("更新中…", Modifier.padding(start = 5.dp), style = MaterialTheme.typography.labelMedium)
                    } else {
                        Text("更新", style = MaterialTheme.typography.labelMedium)
                    }
                }
                TextButton(
                    onClick = onDelete,
                    enabled = enabled && !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(
                        "删除",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.error.copy(alpha = if (enabled && !busy) 1f else 0.38f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeOption(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val padding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)
    if (selected) {
        Button(
            onClick = onClick,
            enabled = enabled,
            shape = MaterialTheme.shapes.medium,
            contentPadding = padding,
        ) { Text(label, style = MaterialTheme.typography.labelMedium) }
    } else {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            shape = MaterialTheme.shapes.medium,
            contentPadding = padding,
        ) { Text(label, style = MaterialTheme.typography.labelMedium) }
    }
}

@Composable
private fun LatencyBadge(millis: Int?, testing: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        when {
            testing -> CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            millis == null -> Text("测速", style = MaterialTheme.typography.labelSmall, color = colors.outline)
            millis < 0 -> Text("超时", style = MaterialTheme.typography.labelSmall, color = colors.error)
            else -> Text(
                "$millis ms",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = latencyColor(millis, colors),
            )
        }
    }
}

private fun latencyColor(millis: Int?, colors: androidx.compose.material3.ColorScheme): Color = when {
    millis == null || millis < 0 -> colors.error
    millis <= 150 -> colors.primary
    millis <= 300 -> colors.tertiary
    else -> colors.error
}
