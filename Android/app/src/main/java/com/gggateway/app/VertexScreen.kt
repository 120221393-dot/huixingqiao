package com.gggateway.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.VertexKey
import com.gggateway.gateway.VertexKeyLabels
import com.gggateway.gateway.VertexModels
import kotlinx.coroutines.delay

/** One-line origin for keys produced by the in-app OAuth flow; blank for manually pasted keys. */
internal fun vertexKeyMeta(key: VertexKey): String = buildList {
    if (key.source == "auto") add("自动提取")
    if (key.accountEmail.isNotBlank()) add("账号 ${key.accountEmail}")
    if (key.projectId.isNotBlank()) add("项目 ${key.projectId}")
    if (key.projectNumber.isNotBlank()) add("编号 ${key.projectNumber}")
    if (key.region.isNotBlank()) add("区域 ${key.region}")
    if (key.tier.isNotBlank()) add("套餐 ${key.tier}")
}.joinToString(" · ")

@Composable
internal fun VertexKeysScreen(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val keys = preferences.vertexKeys
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val toastContext = LocalContext.current
    var draft by rememberSaveable { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<VertexKey?>(null) }
    // Refresh the runtime key status (cooldown countdown / usage counters) once a second while visible.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    val statuses = remember(preferences.vertexKeys, now) {
        runtime.vertex.keyStatuses(now).associateBy { it.id }
    }

    fun saveDraft() {
        val lines = draft.lines()
            .map { it.trim().filterNot(Char::isISOControl) }
            .filter { it.isNotEmpty() && !it.any(Char::isWhitespace) }
            .distinct()
        if (lines.isEmpty()) {
            toast("请输入至少一个 Vertex Express API Key")
            return
        }
        val known = keys.mapTo(HashSet()) { it.key }
        val fresh = lines.filter { it !in known }
        if (fresh.isEmpty()) {
            toast("输入的 Key 已经保存在列表里了")
            return
        }
        scope.perform(runtime) {
            runtime.state.update { current ->
                val existing = current.vertexKeys.toMutableList()
                val knownKeys = existing.mapTo(HashSet()) { it.key }
                for (raw in fresh) {
                    if (!knownKeys.add(raw)) continue
                    existing += VertexKey(key = raw, label = VertexKeyLabels.next(existing), addedAt = System.currentTimeMillis())
                }
                current.copy(vertexKeys = existing)
            }
        }
        draft = ""
        toast("已保存 ${fresh.size} 个 Key，立即生效")
    }

    LazyColumn(
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            GatewayCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(BridgeIcons.Vertex, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.tertiary)
                    Text("多渠道同时运行", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    "启动本地服务后，Playground 渠道（pg- 模型）、Vertex Express 渠道（ver- 模型）、Robin 渠道（rb- 模型）与 Gemini API 免费 Key 渠道（ai- 模型）会同时工作，共用同一个 Base URL、本地 API Key、隧道与前台保活；客户端请求哪个模型就走对应渠道，调用记录统一记录在「记录」页。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                DetailValue("Playground 渠道", "pg-* · 在「账号」页管理")
                DetailValue("Vertex 渠道", "ver-* · 已配置 ${keys.count { it.key.isNotBlank() }} 个 Key")
                DetailValue("Robin 渠道", "rb-* · 在「设置 → Robin 渠道」内置页面授权 Google 账号")
                DetailValue("Gemini API 渠道", "ai-* · 粘贴 AI Studio 免费 Key · 在「账号」页「渠道项目」管理")
                DetailValue("调用记录", "统一显示 · Vertex 记录标注「Vertex Express · 密钥N」与估算费用")
                DetailValue("服务状态", when (phase) {
                    GatewayPhase.RUNNING -> "运行中 · 各渠道均已就绪"
                    GatewayPhase.STARTING -> "正在启动…"
                    GatewayPhase.STOPPED -> "未启动 · 启动后生效"
                })
            }
        }
        item {
            GatewayCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(BridgeIcons.Bolt, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("自动获取 Key", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    "一键完成：Google 授权 → 自动鉴定 Express Mode 资格 → 读取或新建项目 → 提取 API Key 并自动加入下方 Key 池（自动去重），无需运行脚本或手工粘贴。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { nav.open(Page.VertexAutoKey) }, modifier = Modifier.fillMaxWidth()) { Text("一键自动获取 Key") }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                SectionTitle("添加 Vertex Express API Key")
                GatewayCard {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("粘贴 AQ. 开头的 Vertex Express API Key，每行一个（回车换行），保存后自动去重并命名为密钥一、密钥二…") },
                        minLines = 3,
                        maxLines = 6,
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (draft.isBlank()) "保存后立即生效，无需重启服务" else "将保存 ${draft.lines().count { it.isNotBlank() }} 行",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = { draft = "" }, enabled = draft.isNotEmpty()) { Text("清空") }
                        Button(onClick = { saveDraft() }, enabled = draft.isNotBlank()) { Text("保存") }
                    }
                }
            }
        }
        item {
            SectionTitle("已保存的 Key（${keys.size}）")
        }
        if (keys.isEmpty()) {
            item {
                GatewayCard {
                    Text(
                        "尚未添加 Vertex Express Key。添加后 /v1/models 和 /v1beta/models 会同时列出 ver- 开头的模型。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            itemsIndexed(keys, key = { _, key -> key.id }) { index, key ->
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
                                    if (status.cooling) {
                                        val seconds = ((status.cooldownUntil - now) / 1000L).coerceAtLeast(1L)
                                        Badge("冷却 ${seconds}s", MaterialTheme.colorScheme.tertiary)
                                    } else if (routeCooling.isNotEmpty()) {
                                        val seconds = ((routeCooling.maxOf { it.cooldownUntil } - now) / 1000L).coerceAtLeast(1L)
                                        Badge("限流 ${seconds}s", MaterialTheme.colorScheme.tertiary)
                                    } else if (status.uses > 0) {
                                        Badge("可用", MaterialTheme.colorScheme.primary)
                                    }
                                }
                            }
                            Text(key.masked, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            val meta = vertexKeyMeta(key)
                            if (meta.isNotBlank()) {
                                Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            val detail = buildString {
                                if (key.addedAt > 0) append("添加于 ${fullDateTime(key.addedAt)}")
                                if (status != null && status.uses > 0) {
                                    if (isNotEmpty()) append(" · ")
                                    append("已用 ${status.uses} 次")
                                    if (status.errors > 0) append(" · 失败 ${status.errors} 次")
                                }
                            }
                            if (detail.isNotEmpty()) {
                                Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (status != null) {
                                status.routes.filter { it.usedInWindow > 0 || it.cooling || it.lastError.isNotBlank() }.forEach { route ->
                                    val routeState = if (route.cooling) {
                                        "冷却 ${((route.cooldownUntil - now) / 1000L).coerceAtLeast(1L)}s"
                                    } else {
                                        "${route.usedInWindow}/${route.limit} 次/分"
                                    }
                                    Text(
                                        "${route.model} · ${route.region} · $routeState",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (route.cooling) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (status != null && status.lastError.isNotBlank()) {
                                Text("最近错误：${status.lastError}", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error)
                            }
                        }
                        TextButton(
                            onClick = {
                                copyText(toastContext, "Vertex API Key", key.key, sensitive = true)
                                toast("已复制 ${key.label.ifBlank { "密钥${index + 1}" }}")
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) { Text("复制") }
                        TextButton(
                            onClick = { pendingDelete = key },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("删除") }
                    }
                }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                SectionTitle("Vertex 渠道模型（${VertexModels.list().size} 个）")
                GatewayCard(contentPadding = 12.dp, spacing = 8.dp) {
                    Text(
                        "请求时使用带 ver- 前缀的模型 ID。4.x 模型（gemini-4-*）优先走 eu.rep，失败时自动切到 us.rep 再轮换 Key；其它模型走 global。每分钟配额按模型分别计算：官网公布固定数字的按官方值，标为 Dynamic 或未列出的模型用本地轮询值，上游返回 429 时自动减半降速并只冷却对应「Key + 模型 + 区域」，成功后逐步恢复。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    VertexModels.list().forEachIndexed { index, model ->
                        if (index > 0) HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(model.id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    VertexModels.quotaFor(model.name).source,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    if (VertexModels.isFourSeries(model.name)) "区域入口 eu.rep → us.rep（自动切区）" else "入口 global",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (model.name == "gemini-4-argon") {
                                    Text(
                                        VertexModels.ARGON_DEPRECATION_NOTE,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                            }
                            IconButton(onClick = {
                                copyText(toastContext, "模型 ID", model.id)
                                toast("已复制 ${model.id}")
                            }) { Icon(BridgeIcons.Copy, "复制 ${model.id}") }
                        }
                    }
                }
            }
        }
        item {
            GatewayCard {
                Text(
                    "说明：Vertex Express Key 属于免费额度（TIER_FREE），记录里的费用是根据官网标价换算的参考估算，不是账单。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = nav::back) { Text("返回设置") }
            }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除 ${target.label.ifBlank { "该 Key" }}？") },
            text = { Text("删除后使用这个 Key 的请求会自动改用其它 Key；已有的调用记录会保留。") },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        pendingDelete = null
                        scope.perform(runtime) {
                            runtime.state.update { current ->
                                current.copy(vertexKeys = current.vertexKeys.filterNot { it.id == target.id })
                            }
                        }
                        toast("已删除 ${target.label.ifBlank { "该 Key" }}")
                    },
                ) { Text("删除") }
            },
        )
    }
}
