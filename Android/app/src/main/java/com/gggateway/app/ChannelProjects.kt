package com.gggateway.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.gggateway.gateway.Account
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.InvocationCounts
import com.gggateway.gateway.QuotaDay
import com.gggateway.gateway.RoutingStrategy
import com.gggateway.gateway.VertexModels
import kotlinx.coroutines.delay

/**
 * 账号页「渠道项目」：把 Playground（pg-）、Vertex Express（ver-）、Robin 渠道（rb-）三个渠道
 * 做成可折叠的独立项目卡片，每个项目展开后包含本渠道的账号 / Key 与模型配额。
 */

@Composable
private fun projectClock(): Long {
    val owner = LocalLifecycleOwner.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }
    return now
}

@Composable
internal fun CollapsibleProject(
    title: String,
    badge: String,
    subtitle: String,
    icon: ImageVector,
    tint: Color,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth()
                    .clickable(role = Role.Button, onClickLabel = if (expanded) "收起项目" else "展开项目", onClick = onToggle)
                    .padding(horizontal = 13.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(shape = CircleShape, color = tint.copy(alpha = 0.14f), modifier = Modifier.size(36.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(icon, contentDescription = null, modifier = Modifier.size(19.dp), tint = tint)
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Badge(badge, tint)
                    }
                    Text(subtitle, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
                Icon(
                    if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
            if (expanded) {
                HorizontalDivider(color = colors.outlineVariant)
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    content = content,
                )
            }
        }
    }
}

/** Playground 展开内容顶部的专用入口：登录 Google 账号 / 导入 Cookie（收起项目时不占位）。 */
@Composable
internal fun PoolProjectEntryButtons(nav: BridgeNavigation, nextLabel: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(
            onClick = { nav.open(Page.Login(null, nextLabel)) },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(9.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = colors.primaryContainer,
                contentColor = colors.primary,
            ),
        ) {
            Icon(BridgeIcons.Globe, contentDescription = null, modifier = Modifier.size(15.dp))
            Text("登录 Google 账号", Modifier.padding(start = 5.dp), style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
        FilledTonalButton(
            onClick = { nav.open(Page.Import(null, nextLabel)) },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(9.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = colors.surfaceContainerLow,
                contentColor = colors.onSurfaceVariant,
            ),
        ) {
            Icon(BridgeIcons.Import, contentDescription = null, modifier = Modifier.size(15.dp))
            Text("导入 Cookie", Modifier.padding(start = 5.dp), style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

/** 扁平紧凑的调度策略切换：一行小 chip，不单独占一张卡片。 */
@Composable
private fun RoutingStrategyChips(routing: RoutingStrategy, onSelect: (RoutingStrategy) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("调度", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        RoutingStrategy.entries.forEach { strategy ->
            val selected = strategy == routing
            val tone = if (selected) colors.primary else colors.onSurfaceVariant
            Surface(
                selected = selected,
                onClick = { if (!selected) onSelect(strategy) },
                shape = RoundedCornerShape(8.dp),
                color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
                contentColor = tone,
                border = BorderStroke(1.dp, if (selected) tone.copy(alpha = 0.5f) else colors.outlineVariant),
            ) {
                Row(
                    Modifier.heightIn(min = 28.dp).padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        if (strategy == RoutingStrategy.STICKY) BridgeIcons.Priority else Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        strategy.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
        Text(
            if (routing == RoutingStrategy.STICKY) "顺位优先" else "依次轮换",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelSmall,
            color = colors.outline,
            maxLines = 1,
            textAlign = TextAlign.End,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// 项目一：Playground（pg-）— 账号卡片 + 每日模型额度
// ---------------------------------------------------------------------------------------------

@Composable
internal fun PoolProjectContent(
    runtime: BridgeRuntime,
    nav: BridgeNavigation,
    phase: GatewayPhase,
    catalogAccounts: List<Account>,
    unsupportedAccountIds: Set<String>,
) {
    val scope = rememberCoroutineScope()
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val accounts = preferences.accounts
    val today = history(runtime, QuotaDay.start(quotaTime()).toEpochMilli())
    val byAccount = remember(today) { today.groupBy { it.accountId }.mapValues { InvocationCounts.calculate(it.value) } }
    val pageStates by runtime.signers.pageStatuses.collectAsStateWithLifecycle()
    val refreshing by runtime.refreshing.collectAsStateWithLifecycle()
    val webView by runtime.signers.webViewSupport.collectAsStateWithLifecycle()
    val running = phase == GatewayPhase.RUNNING
    val signerStatuses = if (running) pageStates else emptyMap()
    val deadlines = remember(accounts) { accounts.flatMap { account -> account.cooldowns.values.map { it.until } } }
    val colors = MaterialTheme.colorScheme

    GatewayCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(number(preferences.availableAccountCount(deadlineClock(deadlines), unsupportedAccountIds)),
                style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold)
            Text("/ ${number(accounts.size)} 个账号可参与调度", style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
        }
        if (accounts.isNotEmpty()) PoolHealth(accounts, deadlineClock(deadlines), unsupportedAccountIds, pageStatuses = signerStatuses)
    }

    PoolProjectEntryButtons(nav, "账号 ${accounts.size + 1}")
    RoutingStrategyChips(preferences.config.routing) { strategy ->
        scope.perform(runtime) { runtime.saveConfig { it.copy(routing = strategy) } }
    }

    SectionTitle("账号（${accounts.size}）")
    if (accounts.isEmpty()) {
        GatewayCard(contentPadding = 12.dp, spacing = 4.dp) {
            Text("暂无账号", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "点击上方「登录 Google 账号」在应用内网页窗口完成登录（每个账号使用独立窗口与 Cookie），或「导入 Cookie」粘贴浏览器导出的 Cookie。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    } else {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = colors.surface,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Column(Modifier.fillMaxWidth()) {
                accounts.forEachIndexed { index, account ->
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 12.dp), color = colors.outlineVariant)
                    AccountCard(
                        runtime, nav, account, index, running, preferences.regionPause != null,
                        account.id in refreshing, signerStatuses[account.id], byAccount[account.id],
                        storageUnavailable = account.id in unsupportedAccountIds,
                        loginIssue = runtime.signers.loginIssue(account.id, webView),
                        canDisplay = runtime.signers.canDisplay(account),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 项目二：Vertex Express（ver-）— Key 列表 + 每分钟模型配额
// ---------------------------------------------------------------------------------------------

@Composable
internal fun VertexProjectContent(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val keys = preferences.vertexKeys
    val now = projectClock()
    val statuses = remember(keys, now) { runtime.vertex.keyStatuses(now).associateBy { it.id } }
    val context = LocalContext.current
    val toast = LocalToast.current
    val colors = MaterialTheme.colorScheme

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        SectionTitle("已配置 Key（${keys.count { it.key.isNotBlank() }}）")
        if (keys.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { nav.open(Page.VertexAutoKey) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) { Text("自动获取 Key") }
            TextButton(
                onClick = { nav.open(Page.VertexKeys) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) { Text("管理 Key") }
        }
    }
    if (keys.isEmpty()) {
        GatewayCard {
            Text(
                "尚未添加 Vertex Express Key。可一键自动出 Key：Google 授权后自动鉴定资格、读取或新建 Express 项目并提取 Key 加入池；也可手动粘贴 AQ. 开头的 Key。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            Button(
                onClick = { nav.open(Page.VertexAutoKey) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("一键自动获取 Key") }
            TextButton(
                onClick = { nav.open(Page.VertexKeys) },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
            ) { Text("手动添加 / 粘贴 Key") }
        }
    } else {
        keys.forEachIndexed { index, key ->
            val status = statuses[key.id]
            GatewayCard(contentPadding = 12.dp, spacing = 6.dp) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(key.label.ifBlank { "密钥${index + 1}" }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Badge("Key #${index + 1}")
                            if (key.source == "auto") Badge("自动")
                            if (status != null) {
                                val routeCooling = status.routes.filter { it.cooling }
                                when {
                                    status.cooling -> Badge(
                                        "冷却 ${((status.cooldownUntil - now) / 1000L).coerceAtLeast(1L)}s",
                                        colors.tertiary,
                                    )
                                    routeCooling.isNotEmpty() -> Badge(
                                        "限流 ${((routeCooling.maxOf { it.cooldownUntil } - now) / 1000L).coerceAtLeast(1L)}s",
                                        colors.tertiary,
                                    )
                                    status.uses > 0 -> Badge("可用", colors.primary)
                                }
                            }
                        }
                        Text(key.masked, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        val meta = vertexKeyMeta(key)
                        if (meta.isNotBlank()) {
                            Text(meta, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        }
                        if (status != null && (status.uses > 0 || status.lastError.isNotBlank())) {
                            Text(
                                buildString {
                                    append("已用 ${status.uses} 次")
                                    if (status.errors > 0) append(" · 失败 ${status.errors} 次")
                                    if (status.lastError.isNotBlank()) append(" · 最近错误：${status.lastError}")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (status.lastError.isNotBlank()) colors.error else colors.onSurfaceVariant,
                            )
                        }
                    }
                    TextButton(
                        onClick = {
                            copyText(context, "Vertex API Key", key.key, sensitive = true)
                            toast("已复制 ${key.label.ifBlank { "密钥${index + 1}" }}")
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) { Text("复制") }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 项目四：Gemini API 免费 Key（ai-）— Key 列表 + 免费层每分钟 / 每日配额
// ---------------------------------------------------------------------------------------------

@Composable
internal fun GeminiApiProjectContent(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val keys = preferences.geminiApiKeys
    val now = projectClock()
    val statuses = remember(keys, now) { runtime.geminiApi.keyStatuses(now).associateBy { it.id } }
    val context = LocalContext.current
    val toast = LocalToast.current
    val colors = MaterialTheme.colorScheme

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        SectionTitle("已配置 Key（${keys.count { it.key.isNotBlank() }}）")
        if (keys.isNotEmpty()) TextButton(
            onClick = { nav.open(Page.GeminiApiKeys) },
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        ) { Text("管理 Key") }
    }
    if (keys.isEmpty()) {
        GatewayCard {
            Text(
                "尚未添加 Gemini API 免费 Key。在 Google AI Studio 免费层项目里创建 API Key（AIza 开头）后粘贴进来，请求 ai- 前缀模型时走官方接口，并按免费层限额在本地提前限流。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            TextButton(
                onClick = { nav.open(Page.GeminiApiKeys) },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
            ) { Text("手动添加 / 粘贴 Key") }
        }
    } else {
        keys.forEachIndexed { index, key ->
            val status = statuses[key.id]
            GatewayCard(contentPadding = 12.dp, spacing = 6.dp) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(key.label.ifBlank { "密钥${index + 1}" }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Badge("Key #${index + 1}")
                            if (status != null) {
                                val routeCooling = status.routes.filter { it.cooling }
                                when {
                                    status.cooling -> Badge("冷却 ${((status.cooldownUntil - now) / 1000L).coerceAtLeast(1L)}s", colors.tertiary)
                                    routeCooling.isNotEmpty() -> Badge("限流 ${((routeCooling.maxOf { it.cooldownUntil } - now) / 1000L).coerceAtLeast(1L)}s", colors.tertiary)
                                    status.uses > 0 -> Badge("可用", colors.primary)
                                }
                            }
                        }
                        Text(key.masked, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        if (status != null && (status.uses > 0 || status.lastError.isNotBlank())) {
                            Text(
                                buildString {
                                    append("已用 ${status.uses} 次")
                                    if (status.errors > 0) append(" · 失败 ${status.errors} 次")
                                    if (status.lastError.isNotBlank()) append(" · 最近错误：${status.lastError}")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (status.lastError.isNotBlank()) colors.error else colors.onSurfaceVariant,
                            )
                        }
                    }
                    TextButton(
                        onClick = {
                            copyText(context, "Gemini API Key", key.key, sensitive = true)
                            toast("已复制 ${key.label.ifBlank { "密钥${index + 1}" }}")
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) { Text("复制") }
                }
            }
        }
    }
}
