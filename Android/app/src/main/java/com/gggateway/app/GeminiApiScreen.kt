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
import com.gggateway.gateway.GeminiApiKey
import com.gggateway.gateway.GeminiApiKeyLabels
import com.gggateway.gateway.GeminiApiModels
import kotlinx.coroutines.delay

@Composable
internal fun GeminiApiKeysScreen(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val keys = preferences.geminiApiKeys
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val toastContext = LocalContext.current
    var draft by rememberSaveable { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<GeminiApiKey?>(null) }
    // Refresh the runtime key status (cooldown countdown / quota counters) once a second while visible.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    val statuses = remember(preferences.geminiApiKeys, now) {
        runtime.geminiApi.keyStatuses(now).associateBy { it.id }
    }

    fun saveDraft() {
        val lines = draft.lines()
            .map { it.trim().filterNot(Char::isISOControl) }
            .filter { it.isNotEmpty() && !it.any(Char::isWhitespace) }
            .distinct()
        if (lines.isEmpty()) {
            toast("请输入至少一个 Gemini API 免费 Key")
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
                val existing = current.geminiApiKeys.toMutableList()
                val knownKeys = existing.mapTo(HashSet()) { it.key }
                for (raw in fresh) {
                    if (!knownKeys.add(raw)) continue
                    existing += GeminiApiKey(
                        key = raw,
                        label = GeminiApiKeyLabels.next(existing),
                        addedAt = System.currentTimeMillis(),
                        source = "manual",
                    )
                }
                current.copy(geminiApiKeys = existing)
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
                    Icon(BridgeIcons.Key, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("Gemini API 免费 Key", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    "这是独立于 Playground / Vertex Express / Robin 的第四个渠道。粘贴 AI Studio 项目（Project）里创建的免费 API Key（AIza 开头），请求 ai- 前缀模型时走官方 generativelanguage.googleapis.com 接口，并按官方免费层限额在本地提前限流，尽量避免触发 429 超额。注意：免费层每日次数按“项目”计，同一项目下多把 Key 共享额度。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                DetailValue("模型前缀", "ai-*")
                DetailValue("免费层限制", "主力档 5 次/分钟 · 20 次/天 · Flash-Lite 档 15 次/分钟 · 500 次/天")
                DetailValue("服务状态", when (phase) {
                    GatewayPhase.RUNNING -> "运行中 · 已生效"
                    GatewayPhase.STARTING -> "正在启动…"
                    GatewayPhase.STOPPED -> "未启动 · 启动后生效"
                })
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                SectionTitle("添加 Gemini API 免费 Key")
                GatewayCard {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("粘贴 AIza 开头的 AI Studio API Key，每行一个（回车换行），保存后自动去重并命名为密钥一、密钥二…") },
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
                        "尚未添加 Gemini API 免费 Key。添加后 /v1/models 和 /v1beta/models 会同时列出 ai- 开头的免费层模型。",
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
                                if (status != null && status.cooling) {
                                    val seconds = ((status.cooldownUntil - now) / 1000L).coerceAtLeast(1L)
                                    Badge("冷却 ${seconds}s", MaterialTheme.colorScheme.tertiary)
                                } else if (status != null && status.routes.any { it.cooling }) {
                                    Badge("限流", MaterialTheme.colorScheme.tertiary)
                                } else if (status != null && status.uses > 0) {
                                    Badge("可用", MaterialTheme.colorScheme.primary)
                                }
                            }
                            Text(key.masked, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                        "今日剩余 ${route.dayRemaining} 次 · ${route.usedInWindow}/${route.limit} 次/分"
                                    }
                                    Text(
                                        "${route.model} · $routeState",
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
                                copyText(toastContext, "Gemini API 免费 Key", key.key, sensitive = true)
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
                SectionTitle("免费层模型（${GeminiApiModels.list().size} 个）")
                GatewayCard(contentPadding = 12.dp, spacing = 8.dp) {
                    Text(
                        "请求时使用带 ai- 前缀的模型 ID，走官方 Gemini API 免费层。每个「Key + 模型」独立限流：达到每分钟或每日上限时自动切换到下一个 Key。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    GeminiApiModels.list().forEachIndexed { index, model ->
                        if (index > 0) HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(model.id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    GeminiApiModels.quotaFor(model.name).source,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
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
                    "说明：Gemini API 免费层额度按「项目」计算、不按 Key 计算——同一个 AI Studio 项目下多建几个 Key 不会叠加每日次数，跨项目轮换才能加量。本渠道的限流是本地提前拦截，最终仍以 Google 官方配额为准。",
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
                                current.copy(geminiApiKeys = current.geminiApiKeys.filterNot { it.id == target.id })
                            }
                        }
                        toast("已删除 ${target.label.ifBlank { "该 Key" }}")
                    },
                ) { Text("删除") }
            },
        )
    }
}
