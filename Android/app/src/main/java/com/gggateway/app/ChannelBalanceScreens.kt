package com.gggateway.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.gggateway.gateway.ChannelBalances
import com.gggateway.gateway.QuotaDay
import com.gggateway.gateway.VertexCost
import com.gggateway.gateway.VertexModelBalance
import com.gggateway.gateway.VertexRouteBalance
import kotlinx.coroutines.delay
import java.time.Instant

/**
 * 「模型额度」页的两个渠道分类。两个渠道的数据、卡片和明细完全分开显示，
 * 不把 pg- / ver- / rb- 模型混在同一个列表里。
 */
internal enum class QuotaChannel(val label: String, val prefix: String) {
    POOL("Playground", "pg-"),
    VERTEX("Vertex", "ver-"),
}

/** 每秒刷新一次的时间源（冷却倒计时、每分钟滑动窗口）。只在页面处于 STARTED 时计时。 */
@Composable
private fun liveClock(): Long {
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
private fun BalanceCycleCaption(quota: Instant) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(BridgeIcons.Clock, contentDescription = null, modifier = Modifier.size(14.dp), tint = colors.onSurfaceVariant)
        Text(
            QuotaDay.cycleRangeText(previous = false, at = quota),
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun DetailListContainer(content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth()) { content() }
    }
}

// ---------------------------------------------------------------------------------------------
// Vertex Express（ver-）：本地每分钟配额余额 + 本周期调用/估算费用
// ---------------------------------------------------------------------------------------------

@Composable
internal fun VertexBalanceContent(runtime: BridgeRuntime, nav: BridgeNavigation, embedded: Boolean = false) {
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val keys = preferences.vertexKeys
    val quota = quotaMinuteClock()
    val cycleStart = QuotaDay.start(quota).toEpochMilli()
    val records = history(runtime, cycleStart)
    val now = liveClock()
    val statuses = remember(keys, now) { runtime.vertex.keyStatuses(now) }
    val balances = remember(keys, statuses, records) { ChannelBalances.vertexModels(keys, statuses, records) }
    val hasKeys = remember(keys) { keys.any { it.key.isNotBlank() } }
    var selectedModel by rememberSaveable { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme

    Column(
        modifier = if (embedded) Modifier.fillMaxWidth()
        else Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!embedded) run {
            GatewayCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(BridgeIcons.Vertex, null, Modifier.size(18.dp), tint = colors.tertiary)
                    Text("Vertex Express 渠道余额", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    "Vertex Express 没有查询账户余额的官方接口。这里显示网关本地维护的每分钟配额剩余（跨全部 Key 与区域按模型合计）、当前额度周期的调用次数与参考估算费用；与 Playground（pg-）渠道分开统计。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                QuotaDayCaption(quota, showsCountdown = true)
            }
        }
        if (!hasKeys) {
            run {
                GatewayCard {
                    Text(
                        "尚未添加 Vertex Express Key。添加 AQ. 开头的 Key 后，这里会显示各 ver- 模型的每分钟配额余额。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    TextButton(onClick = { nav.open(Page.VertexKeys) }, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)) {
                        Text("去添加 Key")
                    }
                }
            }
        } else {
            run { BalanceCycleCaption(quota) }
            run {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTitle("ver- 模型余额（${balances.size}）")
                    Text("本分钟剩余", style = MaterialTheme.typography.labelSmall, color = colors.outline)
                }
            }
            run {
                DetailListContainer {
                    balances.forEachIndexed { index, balance ->
                        if (index > 0) HorizontalDivider(Modifier.padding(start = 13.dp), color = colors.outlineVariant)
                        VertexBalanceRow(balance, now) { selectedModel = balance.model }
                    }
                }
            }
            run {
                Text(
                    "上限 = 各 Key × 入口（4.x 为 eu.rep、us.rep，其它为 global）的本地轮询值之和；官方仅公布 Gemini 2.5 系为 10 次/分钟，其余为本地值，遇到 429 会自动减半降速并只冷却对应路由，冷却中的路由剩余记为 0。",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.outline,
                )
            }
        }
    }

    selectedModel?.let { model ->
        val balance = balances.firstOrNull { it.model == model } ?: return@let
        VertexBalanceDetailSheet(
            balance = balance,
            now = now,
            onDismiss = { selectedModel = null },
            onJumpToRecords = {
                selectedModel = null
                nav.openFilteredRecords(range = HistoryRange.CURRENT_CYCLE, model = balance.id)
            },
        )
    }
}

@Composable
private fun VertexBalanceRow(balance: VertexModelBalance, now: Long, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val remainingTone: Color = when {
        balance.remaining > 0 -> colors.onSurface
        balance.routes.isEmpty() -> colors.outline
        else -> colors.error
    }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(balance.id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold)
            Text(balance.source, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            Text(
                buildString {
                    append("上限 ${number(balance.capacity)} 次/分")
                    if (balance.blockedRoutes > 0) {
                        val seconds = ((balance.routes.maxOf { it.activeCooldownUntil } - now) / 1000L).coerceAtLeast(1L)
                        append(" · ${balance.blockedRoutes}/${balance.routes.size} 路冷却 ${seconds}s")
                    }
                    append(" · 本周期 ${number(balance.todayCalls)} 次")
                    if (balance.todayUsd > 0) append(" · 估算 ${VertexCost.formatUsd(balance.todayUsd)}")
                },
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "${number(balance.remaining)} 次",
                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = remainingTone,
            )
            Text("剩余", style = MaterialTheme.typography.labelSmall, color = colors.outline)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VertexBalanceDetailSheet(
    balance: VertexModelBalance,
    now: Long,
    onDismiss: () -> Unit,
    onJumpToRecords: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val toast = LocalToast.current
    val colors = MaterialTheme.colorScheme

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = colors.background) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Vertex 渠道余额详情", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = onDismiss) { Text("完成", fontWeight = FontWeight.SemiBold) }
            }
            GatewayCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(balance.id, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.SemiBold)
                        Text(balance.source, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    IconButton(onClick = {
                        copyText(context, "模型 ID", balance.id)
                        toast("已复制 ${balance.id}")
                    }) { Icon(BridgeIcons.Copy, "复制模型 ID", tint = colors.primary) }
                }
                HorizontalDivider()
                DetailValue("本分钟剩余", "${number(balance.remaining)} 次（上限 ${number(balance.capacity)} 次/分）")
                DetailValue(
                    "本周期调用",
                    "${number(balance.todayCalls)} 次" + if (balance.todayErrors > 0) " · 失败 ${number(balance.todayErrors)} 次" else "",
                )
                if (balance.todayUsd > 0) {
                    DetailValue(
                        "参考估算费用",
                        "${VertexCost.formatUsd(balance.todayUsd)}（约 ${VertexCost.formatCny(balance.todayUsd)}，按官网标价，不是账单）",
                    )
                }
                DetailValue("配额来源", balance.source)
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth().padding(end = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTitle("各 Key 路由明细 · ${balance.routes.size}")
                    Text("本分钟", style = MaterialTheme.typography.labelSmall, color = colors.outline)
                }
                DetailListContainer {
                    if (balance.routes.isEmpty()) {
                        Text("尚未配置 Key", Modifier.padding(13.dp), style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant)
                    }
                    balance.routes.forEachIndexed { index, route ->
                        if (index > 0) HorizontalDivider(Modifier.padding(start = 13.dp), color = colors.outlineVariant)
                        VertexRouteRow(route, now)
                    }
                }
            }
            FilledTonalButton(
                onClick = onJumpToRecords,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                colors = androidx.compose.material3.ButtonDefaults.filledTonalButtonColors(
                    containerColor = colors.primaryContainer,
                    contentColor = colors.primary,
                ),
            ) {
                Icon(Icons.AutoMirrored.Outlined.List, contentDescription = null, modifier = Modifier.size(18.dp))
                Text("查看本周期调用记录", Modifier.padding(start = 6.dp), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun VertexRouteRow(route: VertexRouteBalance, now: Long) {
    val colors = MaterialTheme.colorScheme
    val tone = if (route.blocked) colors.tertiary else colors.onSurface
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "${route.keyLabel} · ${route.region}",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (route.blocked) {
                    val seconds = ((route.activeCooldownUntil - now) / 1000L).coerceAtLeast(1L)
                    "冷却 ${seconds}s · 剩余 0"
                } else {
                    "剩余 ${route.remaining} · 已用 ${route.usedInWindow}/${route.limit}"
                },
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = tone,
            )
        }
        if (route.lastError.isNotBlank()) {
            Text("最近错误：${route.lastError}", style = MaterialTheme.typography.labelSmall, color = colors.error)
        }
    }
}
