package com.gggateway.app

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.gggateway.gateway.InvocationRecord
import com.gggateway.gateway.InvocationStatus
import com.gggateway.gateway.VertexModels
import kotlinx.coroutines.delay

/** Human readable live stage for an ACTIVE invocation. */
internal fun liveStageLabel(record: InvocationRecord): String = when {
    record.status != InvocationStatus.ACTIVE -> ""
    record.livePhase == "answering" || record.answerChars > 0L -> "正在输出正文"
    record.livePhase == "tool" -> "调用工具中"
    record.livePhase == "thinking" || record.thoughtChars > 0L -> "模型思考中"
    record.livePhase == "headers" -> "等待首段内容"
    else -> "等待上游响应"
}

/** True while the model streams thought tokens and the visible answer has not started yet. */
internal fun isThinkingLive(record: InvocationRecord): Boolean =
    record.status == InvocationStatus.ACTIVE &&
        (record.livePhase == "thinking" || (record.thoughtChars > 0L && record.answerChars == 0L))

@Composable
private fun rememberElapsedSeconds(startedAt: Long): Long {
    val owner = LocalLifecycleOwner.current
    val seconds by produceState((System.currentTimeMillis() - startedAt).coerceAtLeast(0L) / 1000, owner, startedAt) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                value = elapsed / 1000
                delay(1_000 - elapsed % 1_000)
            }
        }
    }
    return seconds
}

/**
 * Live card for an in-flight request: phase indicator, elapsed time, and the newest
 * thinking / answer text as it streams in. Used on the overview and on the detail page.
 */
@Composable
internal fun LiveActivityCard(
    record: InvocationRecord,
    onClick: (() -> Unit)? = null,
    compact: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val stage = liveStageLabel(record)
    val tone = when (stage) {
        "模型思考中" -> thinkingColor()
        "调用工具中" -> toolInputColor()
        "等待首段内容" -> colors.tertiary
        else -> colors.primary
    }
    val pulse by rememberInfiniteTransition(label = "实时动态").animateFloat(
        initialValue = 1f,
        targetValue = 0.3f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
        label = "动态指示点",
    )
    val elapsed = rememberElapsedSeconds(record.startedAt)
    val clickable = if (onClick != null) {
        modifier.clip(MaterialTheme.shapes.large).clickable(role = Role.Button, onClick = onClick)
    } else modifier
    GatewayCard(clickable, contentPadding = 12.dp, spacing = 7.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Box(Modifier.size(7.dp).graphicsLayer { alpha = pulse }.background(tone, CircleShape))
            Text(stage, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = tone, maxLines = 1)
            Spacer(Modifier.weight(1f))
            Text(
                "${elapsed}s",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
            if (onClick != null) {
                Text("详情 ›", style = MaterialTheme.typography.labelSmall, color = colors.primary, maxLines = 1)
            }
        }
        Text(
            record.model.ifBlank { record.path },
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val meta = buildList {
            if (record.channel == VertexModels.CHANNEL) {
                val label = record.accountLabel.trim()
                if (label.startsWith(VertexModels.DISPLAY_CHANNEL)) {
                    add(label)
                } else {
                    add(VertexModels.DISPLAY_CHANNEL)
                    if (label.isNotEmpty()) add(label)
                }
            } else if (record.accountLabel.isNotBlank()) {
                add(record.accountLabel)
            }
            if (record.delivery.isNotBlank()) add(record.delivery)
        }.joinToString(" · ")
        if (meta.isNotEmpty()) {
            Text(
                meta,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val thought = record.thoughtPreview.trim()
        val answer = record.answerPreview.trim()
        if (thought.isEmpty() && answer.isEmpty()) {
            Text(
                when (stage) {
                    "调用工具中" -> "模型正在调用工具，等待下一段输出…"
                    "等待首段内容" -> "已收到上游响应头，等待首段内容返回…"
                    "等待上游响应" -> "已发出请求，正在等待上游响应头（尚未收到响应头）…"
                    else -> "等待模型输出…"
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        } else {
            if (thought.isNotEmpty()) {
                LiveTextBlock(
                    label = "思考",
                    meta = previewNote(record.thoughtChars, thought),
                    text = displayTail(thought, if (compact) 220 else 900),
                    tone = thinkingColor(),
                    maxLines = if (compact) 6 else 18,
                )
            }
            if (answer.isNotEmpty()) {
                LiveTextBlock(
                    label = "正文",
                    meta = previewNote(record.answerChars, answer),
                    text = displayTail(answer, if (compact) 160 else 700),
                    tone = colors.primary,
                    maxLines = if (compact) 4 else 14,
                )
            }
        }
    }
}

/** Finished record preview: keeps the tail of the thinking stream and visible answer for troubleshooting. */
@Composable
internal fun OutputPreviewCard(record: InvocationRecord, modifier: Modifier = Modifier) {
    val thought = record.thoughtPreview.trim()
    val answer = record.answerPreview.trim()
    if (thought.isEmpty() && answer.isEmpty()) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        SectionTitle("模型输出预览")
        GatewayCard(contentPadding = 12.dp, spacing = 8.dp) {
            if (thought.isNotEmpty()) {
                LiveTextBlock(
                    label = "思考",
                    meta = previewNote(record.thoughtChars, thought),
                    text = displayTail(thought, 1200),
                    tone = thinkingColor(),
                    maxLines = 24,
                )
            }
            if (answer.isNotEmpty()) {
                LiveTextBlock(
                    label = "正文",
                    meta = previewNote(record.answerChars, answer),
                    text = displayTail(answer, 800),
                    tone = MaterialTheme.colorScheme.primary,
                    maxLines = 16,
                )
            }
            Text(
                "仅保留末尾片段用于排查，完整请求与响应请在开启保存后查看。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LiveTextBlock(label: String, meta: String, text: String, tone: Color, maxLines: Int) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(tone.copy(alpha = 0.08f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = tone, maxLines = 1)
            Spacer(Modifier.weight(1f))
            Text(
                meta,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun previewNote(total: Long, shown: String): String =
    if (total > shown.length.toLong()) "共 ${number(total)} 字 · 显示末尾" else "${number(total)} 字"

/** Keeps the newest [maxChars] characters so live blocks show the latest text rather than the oldest. */
private fun displayTail(raw: String, maxChars: Int): String {
    if (raw.length <= maxChars) return raw
    var cut = raw.takeLast(maxChars)
    if (cut.isNotEmpty() && cut[0].isLowSurrogate()) cut = cut.substring(1)
    return "…" + cut.trimStart()
}
