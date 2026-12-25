package com.gggateway.app

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    var addError by remember { mutableStateOf("") }
    var showAdd by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<ProxySettings?>(null) }
    var pendingRename by remember { mutableStateOf<ProxySettings?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageError by remember { mutableStateOf(false) }
    // 节点搜索与地区/协议筛选只在当前订阅内生效，切换订阅后重置。
    var nodeQuery by rememberSaveable(settings.id) { mutableStateOf("") }
    var filterByRegion by rememberSaveable(settings.id) { mutableStateOf(true) }
    var showFilters by rememberSaveable(settings.id) { mutableStateOf(false) }
    var regionFilter by rememberSaveable(settings.id) { mutableStateOf("") }
    var protoFilter by rememberSaveable(settings.id) { mutableStateOf("") }

    val regions = remember(settings.nodes) { ProxyRegions.group(settings.nodes) }
    val protocols = remember(settings.nodes) { settings.nodes.map { it.type }.distinct().sorted() }
    val activeRegion = regionFilter.takeIf { name -> regions.any { it.first == name } }.orEmpty()
    val activeProto = protoFilter.takeIf { it in protocols }.orEmpty()
    val query = nodeQuery.trim()
    val visibleNodes = remember(settings.nodes, query, activeRegion, activeProto) {
        if (query.isEmpty() && activeRegion.isEmpty() && activeProto.isEmpty()) {
            settings.nodes
        } else {
            settings.nodes.filter { node ->
                (activeRegion.isEmpty() || ProxyRegions.of(node) == activeRegion) &&
                    (activeProto.isEmpty() || node.type == activeProto) &&
                    (query.isEmpty() ||
                        node.label.contains(query, ignoreCase = true) ||
                        node.detail.contains(query, ignoreCase = true) ||
                        node.type.contains(query, ignoreCase = true))
            }
        }
    }
    val sections = remember(visibleNodes, filterByRegion) {
        if (filterByRegion) ProxyRegions.group(visibleNodes) else listOf("" to visibleNodes)
    }
    val allTimedOut = testing.isEmpty() && settings.nodes.isNotEmpty() &&
        settings.nodes.filter { it.port > 0 }.all { (latency[it.tag] ?: 0) == -1 }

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
                    scope.launch { ProxyLatency.measureAll(sub.nodes) }
                }
            } catch (error: Exception) {
                message = "更新「${displayName(target)}」失败：${error.message ?: error.javaClass.simpleName}"
                messageError = true
            } finally {
                busyId = ""
            }
        }
    }

    fun submitAdd() {
        val target = url.trim()
        if (target.isEmpty() || importing) return
        val preferredName = subName.trim()
        importing = true
        addError = ""
        scope.launch {
            try {
                val fetched = ProxySubscription.fetch(target)
                val sub = withContext(Dispatchers.Default) { ProxyConfig.parseSubscription(fetched.body) }
                val added = ProxyStore.addSubscription(target, sub, preferredName, fetched.name)
                url = ""
                subName = ""
                showAdd = false
                message = "已添加订阅「${displayName(added)}」：${summary(sub)}"
                messageError = false
                // 新添加的订阅会立即成为当前订阅：清空旧测速结果、已连接则重载配置。
                ProxyLatency.prune(emptySet())
                restartIfRunning()
                scope.launch { ProxyLatency.measureAll(sub.nodes) }
            } catch (error: Exception) {
                addError = error.message ?: error.javaClass.simpleName
            } finally {
                importing = false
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

    val hasSub = subscriptions.isNotEmpty()
    val statusTitle = when {
        connecting -> "正在连接…"
        running -> "已连接 · ${displayName(settings)}"
        hasSub -> "未连接 · ${displayName(settings)}"
        else -> "未连接"
    }
    val statusDetail = when {
        connecting -> settings.modeLabel.ifBlank { activeNode }
        settings.nodes.isEmpty() -> ""
        else -> settings.modeLabel
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "status") {
            ProxyStatusCard(
                running = running,
                connecting = connecting,
                hasNodes = settings.nodes.isNotEmpty(),
                title = statusTitle,
                detail = statusDetail,
                error = serviceError,
                tunnelMillis = tunnelMillis,
                tunnelTesting = tunnelTesting,
                onConnect = { connect() },
                onDisconnect = { disconnect() },
                onTunnel = { scope.launch { ProxyLatency.measureTunnel() } },
                onHelp = { showHelp = true },
            )
        }

        message?.let { text ->
            item(key = "message") {
                MessageBanner(text, messageError) { message = null }
            }
        }

        item(key = "subs") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "订阅（${subscriptions.size}）",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(
                        onClick = { addError = ""; showAdd = true },
                        enabled = !importing && busyId.isEmpty(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                        Text("添加订阅", Modifier.padding(start = 3.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (subscriptions.isEmpty()) {
                    GatewayCard(contentPadding = 12.dp) {
                        Text(
                            "还没有订阅。点右上角「添加订阅」粘贴 Clash 订阅链接；可同时保存多个订阅，各自独立，同一时刻只用一个。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                } else {
                    GatewayCard(contentPadding = 4.dp, spacing = 0.dp) {
                        subscriptions.forEachIndexed { index, s ->
                            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 10.dp), color = colors.outlineVariant)
                            SubscriptionRow(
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
                    }
                }
            }
        }

        if (settings.nodes.isNotEmpty()) {
            item(key = "mode") {
                GatewayCard(contentPadding = 12.dp, spacing = 6.dp) {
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
                            "订阅不含可用分流规则，将按全局代理工作。"
                        } else {
                            val direct = settings.rules.count {
                                it.kind != "MATCH" && it.target.equals("DIRECT", ignoreCase = true)
                            }
                            val reject = settings.rules.count {
                                it.kind != "MATCH" && (it.target.equals("REJECT", ignoreCase = true) || it.target.equals("REJECT-DROP", ignoreCase = true))
                            }
                            "策略组 ${settings.groups.size} 个 · 规则 ${settings.rules.size} 条（直连 $direct · 拦截 $reject）。规则模式按订阅策略组分流，全局模式全部走所选节点。"
                        }
                    }
                    Text(summary, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }

            item(key = "nodes-header") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "节点（${settings.nodes.size}）" +
                                if (visibleNodes.size != settings.nodes.size) " · 显示 ${visibleNodes.size}" else "",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                        )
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
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Icon(Icons.Outlined.Refresh, null, Modifier.size(15.dp))
                                Text(if (testing.isNotEmpty()) "测速中…" else "全部测速", Modifier.padding(start = 2.dp), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                    if (settings.nodes.size >= 8) {
                        val activeFilter = activeRegion.ifBlank { activeProto }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            ProxyNodeSearch(
                                query = nodeQuery,
                                onQueryChange = { nodeQuery = it },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { showFilters = !showFilters },
                                contentPadding = PaddingValues(start = 8.dp),
                            ) {
                                Text(
                                    when {
                                        showFilters -> "收起 ▴"
                                        activeFilter.isNotBlank() -> "分类 · $activeFilter ▾"
                                        else -> "分类筛选 ▾"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (showFilters) {
                            val cells = buildList {
                                add("全部" to settings.nodes.size)
                                if (filterByRegion) {
                                    regions.forEach { (name, nodes) -> add(name to nodes.size) }
                                } else {
                                    protocols.forEach { type -> add(type to settings.nodes.count { it.type == type }) }
                                }
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    ModeOption("按地区", selected = filterByRegion, enabled = true) {
                                        filterByRegion = true
                                        regionFilter = ""
                                        protoFilter = ""
                                    }
                                    ModeOption("按协议", selected = !filterByRegion, enabled = true) {
                                        filterByRegion = false
                                        regionFilter = ""
                                        protoFilter = ""
                                    }
                                }
                                cells.chunked(4).forEach { row ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        row.forEach { (name, count) ->
                                            val selected = if (filterByRegion) {
                                                if (name == "全部") activeRegion.isEmpty() else activeRegion == name
                                            } else {
                                                if (name == "全部") activeProto.isEmpty() else activeProto == name
                                            }
                                            CategoryCell(
                                                name = name,
                                                count = count,
                                                selected = selected,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    if (filterByRegion) {
                                                        regionFilter = if (name == "全部") "" else name
                                                    } else {
                                                        protoFilter = if (name == "全部") "" else name
                                                    }
                                                    showFilters = false
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (allTimedOut) {
                item(key = "nodes-timeout") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = colors.errorContainer,
                    ) {
                        Text(
                            "全部节点测速超时：可能是订阅已过期、节点已失效，或当前网络无法访问这些节点。请先更新订阅获取最新节点，或切换 Wi-Fi / 移动网络后重试。",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onErrorContainer,
                        )
                    }
                }
            }

            sections.forEach { (region, nodes) ->
                if (region.isNotBlank()) {
                    item(key = "region-$region") { RegionHeader(region, nodes.size) }
                }
                items(nodes, key = { "node-${it.tag}" }) { node ->
                    val selected = node.tag == settings.highlightedTag
                    ProxyNodeRow(
                        node = node,
                        selected = selected,
                        millis = latency[node.tag],
                        testing = node.tag in testing,
                        onClick = {
                            if (settings.autoSelect || settings.selectedTag != node.tag) {
                                ProxyStore.select(node.tag)
                                restartIfRunning()
                            }
                        },
                        onMeasure = { scope.launch { ProxyLatency.measureOne(node) } },
                    )
                }
            }

            if (visibleNodes.isEmpty()) {
                item(key = "nodes-empty") {
                    GatewayCard(contentPadding = 12.dp) {
                        Text(
                            "没有匹配的节点，换个关键词或点「全部」清除筛选。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    if (showAdd) {
        AddSubscriptionDialog(
            url = url,
            onUrlChange = { url = it },
            name = subName,
            onNameChange = { subName = it },
            importing = importing,
            error = addError,
            onDismiss = {
                if (!importing) {
                    showAdd = false
                    addError = ""
                }
            },
            onSubmit = { submitAdd() },
        )
    }

    if (showHelp) {
        ProxyHelpDialog(settings) { showHelp = false }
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
private fun ProxyStatusCard(
    running: Boolean,
    connecting: Boolean,
    hasNodes: Boolean,
    title: String,
    detail: String,
    error: String?,
    tunnelMillis: Int?,
    tunnelTesting: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onTunnel: () -> Unit,
    onHelp: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    GatewayCard(contentPadding = 14.dp, spacing = 8.dp) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.size(34.dp).clip(CircleShape)
                    .background(if (running) colors.primary else colors.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    BridgeIcons.Globe,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (running) colors.onPrimary else colors.onSurfaceVariant,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text("网络代理", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = when {
                        connecting -> colors.tertiary
                        running -> colors.primary
                        else -> colors.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onHelp, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Outlined.Info, "网络代理说明", Modifier.size(19.dp), tint = colors.onSurfaceVariant)
            }
        }
        if (detail.isNotBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = colors.surfaceContainerLow,
            ) {
                Text(
                    detail,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (running) {
                FilledTonalButton(
                    onClick = onDisconnect,
                    modifier = Modifier.weight(1f),
                    shape = MaterialTheme.shapes.medium,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.errorContainer,
                        contentColor = colors.error,
                    ),
                ) { Text("断开连接") }
            } else {
                Button(
                    onClick = onConnect,
                    enabled = !connecting && hasNodes,
                    modifier = Modifier.weight(1f),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    if (connecting) {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = colors.onPrimary)
                        Text("连接中…", Modifier.padding(start = 6.dp))
                    } else {
                        Text("连接 VPN")
                    }
                }
            }
            if (running) {
                Surface(
                    onClick = onTunnel,
                    enabled = !tunnelTesting,
                    shape = MaterialTheme.shapes.medium,
                    color = colors.surfaceContainerHigh,
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (tunnelTesting) {
                            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Outlined.Refresh, null, Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                        }
                        Text(
                            when {
                                tunnelTesting -> "测速中"
                                tunnelMillis != null -> "隧道 ${tunnelMillis} ms"
                                else -> "测隧道"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = when {
                                tunnelTesting -> colors.onSurfaceVariant
                                tunnelMillis != null -> latencyColor(tunnelMillis, colors)
                                else -> colors.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
        if (!hasNodes && !running) {
            Text(
                "还没有节点：先在下方添加 Clash 订阅，再选择节点连接。",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
        error?.let { Text("连接失败：$it", style = MaterialTheme.typography.labelSmall, color = colors.error) }
    }
}

@Composable
private fun MessageBanner(text: String, error: Boolean, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val content = if (error) colors.onErrorContainer else colors.onPrimaryContainer
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (error) colors.errorContainer else colors.primaryContainer,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text,
                modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = content,
            )
            IconButton(onClick = onDismiss, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.Close, "关闭提示", Modifier.size(15.dp), tint = content)
            }
        }
    }
}

@Composable
private fun SubscriptionRow(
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
    var menu by remember(item.id) { mutableStateOf(false) }
    val updated = remember(item.updatedAt) {
        if (item.updatedAt <= 0L) "" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.updatedAt))
    }
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = !active && enabled, onClickLabel = "切换使用", onClick = onUse)
            .padding(start = 10.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            if (active) Icons.Outlined.CheckCircle else BridgeIcons.Globe,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (active) colors.primary else colors.outline,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    item.name.ifBlank { "未命名订阅" },
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (active) {
                    Surface(shape = RoundedCornerShape(5.dp), color = colors.primaryContainer) {
                        Text(
                            "使用中",
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.primary,
                        )
                    }
                }
            }
            Text(
                buildString {
                    append("${item.nodes.size} 个节点")
                    append(" · ")
                    append(if (item.effectiveMode == ProxyMode.RULE) "规则分流" else "全局代理")
                    if (updated.isNotBlank()) append(" · 更新于 $updated")
                },
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
        } else {
            Box {
                IconButton(
                    onClick = { menu = true },
                    enabled = enabled,
                    modifier = Modifier.size(32.dp),
                ) { Icon(Icons.Outlined.MoreVert, "订阅操作", Modifier.size(18.dp), tint = colors.onSurfaceVariant) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (!active) {
                        DropdownMenuItem(
                            text = { Text("切换使用") },
                            onClick = { menu = false; onUse() },
                        )
                    }
                    DropdownMenuItem(text = { Text("改名") }, onClick = { menu = false; onRename() })
                    DropdownMenuItem(text = { Text("更新订阅") }, onClick = { menu = false; onUpdate() })
                    DropdownMenuItem(
                        text = { Text("删除", color = colors.error) },
                        onClick = { menu = false; onDelete() },
                    )
                }
            }
        }
    }
}

@Composable
private fun ProxyNodeSearch(query: String, onQueryChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Outlined.Search, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        "搜索节点名称、地址或协议",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.outline,
                        maxLines = 1,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = "清空搜索",
                    modifier = Modifier.size(18.dp).clip(CircleShape).clickable { onQueryChange("") },
                    tint = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CategoryCell(
    name: String,
    count: Int,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
        border = BorderStroke(1.dp, if (selected) colors.primary.copy(alpha = 0.5f) else colors.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                name,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) colors.primary else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "$count",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = if (selected) colors.primary else colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RegionHeader(name: String, count: Int) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(start = 2.dp, end = 2.dp, top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            name,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = colors.primary,
        )
        Surface(shape = RoundedCornerShape(5.dp), color = colors.surfaceContainerHigh) {
            Text(
                "$count",
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
        HorizontalDivider(modifier = Modifier.weight(1f), color = colors.outlineVariant)
    }
}

@Composable
private fun ProxyNodeRow(
    node: ProxyNode,
    selected: Boolean,
    millis: Int?,
    testing: Boolean,
    onClick: () -> Unit,
    onMeasure: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) colors.primaryContainer else colors.surface,
        border = BorderStroke(1.dp, if (selected) colors.primary.copy(alpha = 0.45f) else colors.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                if (selected) Icons.Outlined.CheckCircle else BridgeIcons.Globe,
                contentDescription = if (selected) "当前节点" else null,
                modifier = Modifier.size(16.dp),
                tint = if (selected) colors.primary else colors.outline,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    node.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Surface(shape = RoundedCornerShape(4.dp), color = colors.surfaceContainerHigh) {
                        Text(
                            node.type,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 12.sp),
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Text(
                        node.detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            LatencyBadge(millis, testing, onMeasure)
        }
    }
}

@Composable
private fun LatencyBadge(millis: Int?, testing: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        testing || millis == null -> colors.onSurfaceVariant
        millis == -2 -> colors.tertiary
        millis < 0 -> colors.error
        else -> latencyColor(millis, colors)
    }
    Surface(
        onClick = onClick,
        enabled = !testing,
        shape = RoundedCornerShape(7.dp),
        color = when {
            millis != null && millis >= 0 -> tint.copy(alpha = 0.12f)
            millis == -2 -> colors.tertiaryContainer
            else -> colors.surfaceContainerHigh
        },
    ) {
        Box(
            Modifier.widthIn(min = 50.dp).padding(horizontal = 8.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center,
        ) {
            when {
                testing -> CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp)
                millis == null -> Text("测速", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                millis == -2 -> Text("UDP", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, color = colors.tertiary)
                millis < 0 -> Text("超时", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, color = colors.error)
                else -> Text("$millis ms", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = tint)
            }
        }
    }
}

@Composable
private fun ModeOption(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        color = when {
            selected && enabled -> colors.primary
            enabled -> colors.surfaceContainerHigh
            else -> colors.surfaceContainerHigh.copy(alpha = 0.5f)
        },
        contentColor = when {
            selected && enabled -> colors.onPrimary
            enabled -> colors.onSurfaceVariant
            else -> colors.outline.copy(alpha = 0.6f)
        },
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun AddSubscriptionDialog(
    url: String,
    onUrlChange: (String) -> Unit,
    name: String,
    onNameChange: (String) -> Unit,
    importing: Boolean,
    error: String,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加订阅") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = onUrlChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Clash 订阅链接") },
                    placeholder = { Text("https://example.com/subscribe?token=…") },
                    singleLine = true,
                    enabled = !importing,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = onNameChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("订阅名称（可选）") },
                    placeholder = { Text("留空自动读取订阅名称，读不到用域名") },
                    singleLine = true,
                    enabled = !importing,
                )
                Text(
                    "支持 Clash YAML：ss / vmess / vless / trojan / hysteria2 等；解析策略组、规则与 DNS。每个订阅独立保存，新添加后立即切换为当前订阅；链接重复会更新原订阅。",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
                if (error.isNotBlank()) {
                    Text(error, style = MaterialTheme.typography.bodySmall, color = colors.error)
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !importing) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = onSubmit, enabled = !importing && url.isNotBlank()) {
                if (importing) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text("添加中…", Modifier.padding(start = 6.dp))
                } else {
                    Text("添加")
                }
            }
        },
    )
}

@Composable
private fun ProxyHelpDialog(settings: ProxySettings, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val direct = settings.rules.count { it.kind != "MATCH" && it.target.equals("DIRECT", ignoreCase = true) }
    val reject = settings.rules.count {
        it.kind != "MATCH" && (it.target.equals("REJECT", ignoreCase = true) || it.target.equals("REJECT-DROP", ignoreCase = true))
    }
    val modeText = if (settings.hasRules) {
        "已解析 ${settings.groups.size} 个策略组、${settings.rules.size} 条规则（直连 $direct 条 · 拦截 $reject 条）。规则模式跟随订阅策略组（默认 url-test「自动选择」最快节点）；全局模式忽略规则，全部流量走所选节点。"
    } else {
        "当前订阅不含可用分流规则，将按全局代理工作。"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("网络代理说明") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HelpSection(
                    "连接与分流",
                    "开启后设备流量由本机 sing-box 转发；规则模式下直连/拦截/代理完全按订阅策略组与规则分流，全局模式则全部经所选节点。本机回环 127.0.0.1 与局域网/私有地址始终直连。Android 同时只允许一个 VPN，开启后会替换其他 VPN 连接。",
                )
                HelpSection(
                    "订阅",
                    "支持 Clash YAML：ss / vmess / vless / trojan / hysteria2 等协议；解析策略组、分流规则与 DNS（默认规则模式）。每个订阅的节点、规则、模式与节点选择各自保存，同一时刻只用一个订阅；更新订阅不会改动其它订阅。",
                )
                HelpSection("当前模式", modeText)
                HelpSection(
                    "分类与筛选",
                    "节点列表默认按地区自动分组（中国香港、新加坡、日本、美国等，按节点名称和服务器地址推断，识别不到归入「其它地区」）。点搜索框右侧「分类筛选 ▾」可展开分类面板（每行 4 个），在面板里切换「按地区 / 按协议」；协议指传输方式（trojan / vless / hysteria2 / vmess / ss 等），后面的数字是该类型节点数量；前 8 个节点起显示搜索框，可按名称、地址或协议搜索。地区与协议只是本地展示分类，不会改动节点与连接。",
                )
                HelpSection(
                    "延迟与选择",
                    "延迟为到节点端口的 TCP 握手耗时（域名解析不计入），全部测速时同时进行，点节点右侧数值可单独重测；hysteria2 为 UDP 协议，其 TCP 握手仅供参考；使用端口跳跃的 hysteria2 节点会显示「UDP」而非超时，不代表节点不可用。连接后的「隧道延迟」是经代理访问探测地址的完整耗时。规则模式下点选节点会把它设为主策略组的出口（取代自动选择），点「自动选择」可恢复由 url-test 自动择优；全局模式下点选节点即全局出口。切换节点或模式时若代理已连接会自动重连。订阅与节点只保存在本机。",
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
    )
}

@Composable
private fun HelpSection(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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

private fun latencyColor(millis: Int?, colors: androidx.compose.material3.ColorScheme): androidx.compose.ui.graphics.Color = when {
    millis == null || millis < 0 -> colors.error
    millis <= 150 -> colors.primary
    millis <= 300 -> colors.tertiary
    else -> colors.error
}
