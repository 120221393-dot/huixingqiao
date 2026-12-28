package com.gggateway.app

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.gggateway.gateway.AccountTier
import com.gggateway.gateway.ApiProtocol
import com.gggateway.gateway.CaptureCategory
import com.gggateway.gateway.CaptureSummary
import com.gggateway.gateway.CapturePreview
import com.gggateway.gateway.Catalog
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.InvocationCounts
import com.gggateway.gateway.InvocationEvent
import com.gggateway.gateway.InvocationRecord
import com.gggateway.gateway.InvocationStatus
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.LogLaunch
import com.gggateway.gateway.ModelQuotaStore
import com.gggateway.gateway.QuotaDay
import com.gggateway.gateway.RuntimeLog
import com.gggateway.gateway.VertexCost
import com.gggateway.gateway.VertexModels
import com.gggateway.gateway.RobinModels
import com.gggateway.gateway.GeminiApiModels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToLong

internal enum class RecordSection(val label: String) { CALLS("调用记录"), CAPTURES("请求与响应"), LOGS("运行日志") }

internal enum class HistoryRange(val label: String, val window: Long? = null) {
    CURRENT_CYCLE("本额度周期"),
    PREVIOUS_CYCLE("上一额度周期"),
    LAST_24_HOURS("近 24 小时", 86_400_000L),
    ALL("全部时间"),
    CUSTOM("自定义"),
}

private enum class InvocationFilter(val label: String) {
    ALL("全部"), SUCCESS("成功"), FAILURE("失败");

    fun matches(status: InvocationStatus): Boolean = when (this) {
        ALL -> true
        SUCCESS -> status == InvocationStatus.SUCCESS
        FAILURE -> status == InvocationStatus.ERROR || status == InvocationStatus.CANCELLED
    }
}

@Composable
internal fun RecordsToolbar(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val section = nav.recordSection
    if (section == RecordSection.LOGS) {
        RuntimeLogsToolbar(runtime, nav)
        return
    }
    val calls = section == RecordSection.CALLS
    val scope = rememberCoroutineScope()
    var confirm by rememberSaveable(section) { mutableStateOf(false) }
    val canClear = if (calls) {
        val visible by runtime.invocations.visible.collectAsStateWithLifecycle()
        val bytes by runtime.invocations.savedBytes.collectAsStateWithLifecycle()
        bytes > 0 || visible.values.any { it.status != InvocationStatus.ACTIVE }
    } else {
        val captures by runtime.captures.summaries.collectAsStateWithLifecycle()
        captures.isNotEmpty()
    }
    val action = if (calls) "清空调用记录" else "清空请求和响应数据"
    IconButton(onClick = { confirm = true }, enabled = canClear) {
        Icon(Icons.Outlined.Delete, action)
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("$action？") },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                scope.perform(runtime) {
                    if (calls) runtime.invocations.clearCompleted() else runtime.captures.clear()
                }
            }) { Text("清空", color = MaterialTheme.colorScheme.error) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecordsScreen(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val section = nav.recordSection
    var callsQuery by key(nav.recordsRevision) { rememberSaveable { mutableStateOf("") } }
    var captureQuery by rememberSaveable { mutableStateOf("") }
    val callsState = key(nav.recordsRevision) { rememberSaveableStateHolder() }
    val diagnosticsState = rememberSaveableStateHolder()
    val focus = LocalFocusManager.current
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).imePadding()) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            RecordSection.entries.forEachIndexed { index, candidate ->
                SegmentedButton(selected = candidate == section, onClick = { focus.clearFocus(); nav.recordSection = candidate },
                    shape = SegmentedButtonDefaults.itemShape(index, RecordSection.entries.size)) { Text(candidate.label) }
            }
        }
        when (section) {
            RecordSection.CALLS -> callsState.SaveableStateProvider(RecordSection.CALLS.name) {
                SearchBox(callsQuery, { callsQuery = it }, "搜索模型、账号、请求 ID、报错")
                InvocationList(runtime, nav, callsQuery)
            }
            RecordSection.CAPTURES -> diagnosticsState.SaveableStateProvider(RecordSection.CAPTURES.name) {
                SearchBox(captureQuery, { captureQuery = it }, "搜索模型、路径、协议或账号")
                CaptureList(runtime, nav, captureQuery)
            }
            RecordSection.LOGS -> diagnosticsState.SaveableStateProvider(RecordSection.LOGS.name) {
                SearchBox(nav.logsQuery, { nav.logsQuery = it }, "搜索日志")
                RuntimeLogs(runtime, nav, nav.logsQuery)
            }
        }
    }
}

@Composable
private fun SearchBox(query: String, update: (String) -> Unit, prompt: String) {
    val focus = LocalFocusManager.current
    OutlinedTextField(query, update, modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp), singleLine = true,
        leadingIcon = { Icon(Icons.Outlined.Search, null) }, placeholder = { Text(prompt) },
        trailingIcon = if (query.isEmpty()) null else ({ IconButton(onClick = { update("") }) { Icon(Icons.Outlined.Close, "清空搜索") } }),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }))
}

private data class ActiveFilterChip(
    val id: String,
    val title: String,
    val monospaced: Boolean = false,
    val onRemove: () -> Unit,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun InvocationList(runtime: BridgeRuntime, nav: BridgeNavigation, query: String) {
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val quota = quotaTime()
    val currentStart = QuotaDay.start(quota).toEpochMilli()
    val previousStart = QuotaDay.previousStart(quota).toEpochMilli()

    var range by rememberSaveable { mutableStateOf(nav.initialRecordRange) }
    var customStartMs by rememberSaveable { mutableLongStateOf(currentStart) }
    var customEndMs by rememberSaveable { mutableLongStateOf(System.currentTimeMillis()) }
    var selectedAccount by rememberSaveable { mutableStateOf(nav.todayAccount) }
    var protocol by rememberSaveable { mutableStateOf<ApiProtocol?>(null) }
    var model by rememberSaveable { mutableStateOf(nav.initialRecordModel?.let(Catalog::canonicalUpstreamModel)?.takeIf(String::isNotEmpty)) }
    var status by rememberSaveable { mutableStateOf(InvocationFilter.ALL) }
    var showFilterSheet by rememberSaveable { mutableStateOf(false) }
    var limit by rememberSaveable(range, customStartMs, customEndMs, selectedAccount, protocol, model, status, query) { mutableIntStateOf(50) }

    val customLo = minOf(customStartMs, customEndMs)
    val customHiExclusive = maxOf(customStartMs, customEndMs).let { hi ->
        if (hi > Long.MAX_VALUE - 60_000L) Long.MAX_VALUE else hi + 60_000L
    }

    val (since, untilExclusive) = remember(range, currentStart, previousStart, customLo, customHiExclusive) {
        when (range) {
            HistoryRange.CURRENT_CYCLE -> currentStart to Long.MAX_VALUE
            HistoryRange.PREVIOUS_CYCLE -> previousStart to currentStart
            HistoryRange.LAST_24_HOURS -> (System.currentTimeMillis() - 86_400_000L) to Long.MAX_VALUE
            HistoryRange.ALL -> 0L to Long.MAX_VALUE
            HistoryRange.CUSTOM -> customLo to customHiExclusive
        }
    }

    val records = historyRange(runtime, since = since, untilExclusive = untilExclusive)
    val archivedRevision by runtime.invocations.revision.collectAsStateWithLifecycle()
    val historicalOptions by produceState(com.gggateway.gateway.HistoricalFilterOptions(), archivedRevision) {
        value = runtime.invocations.historicalFilterOptions()
    }
    val cutoff = range.window?.let { window ->
        val deadlines = remember(records, window) {
            records.flatMap { rec ->
                buildList {
                    add(rec.startedAt + window + 1)
                    rec.quotaAttempts?.forEach { att ->
                        att.startedAt?.let { add(it + window + 1) }
                    }
                }
            }
        }
        deadlineClock(deadlines) - window
    } ?: since

    val accountLabels = remember(records, historicalOptions.accountLabels, preferences.accounts) {
        buildMap {
            records.forEach { record ->
                record.accountId?.let { putIfAbsent(it, record.accountLabel.ifBlank { "历史账号" }) }
                record.quotaAttempts?.forEach { att ->
                    if (att.accountId.isNotBlank()) putIfAbsent(att.accountId, att.accountLabel.ifBlank { "历史账号" })
                }
            }
            historicalOptions.accountLabels.forEach { (id, label) -> putIfAbsent(id, label) }
            preferences.accounts.forEach { put(it.id, it.label) }
        }
    }
    val accountTiers = remember(records, preferences.accounts) {
        buildMap<String, AccountTier> {
            records.forEach { record ->
                val id = record.accountId
                if (id != null && record.tier != AccountTier.UNKNOWN) putIfAbsent(id, record.tier)
                record.quotaAttempts?.forEach { att ->
                    if (att.accountId.isNotBlank() && att.tier != AccountTier.UNKNOWN) putIfAbsent(att.accountId, att.tier)
                }
            }
            preferences.accounts.forEach { if (it.tier != AccountTier.UNKNOWN) put(it.id, it.tier) }
        }
    }
    val accountOptions = remember(accountLabels, selectedAccount, preferences.accounts) {
        val ordered = preferences.accounts.map { it.id } +
            accountLabels.keys.filter { id -> preferences.accounts.none { it.id == id } }.sortedBy { accountLabels[it].orEmpty() }
        (ordered + listOfNotNull(selectedAccount)).distinct()
    }

    val scopedWithoutModel = remember(records, cutoff, untilExclusive, selectedAccount, protocol) {
        records.filter { record ->
            (protocol == null || record.protocol == protocol) &&
                record.matchesScope(
                    since = cutoff,
                    untilExclusive = untilExclusive,
                    targetAccountId = selectedAccount,
                )
        }
    }
    val modelCounts = remember(scopedWithoutModel, cutoff, untilExclusive, selectedAccount) {
        val map = linkedMapOf<String, Int>()
        for (rec in scopedWithoutModel) {
            val matchedModels = linkedSetOf<String>()
            val attempts = rec.quotaAttempts
            if (!attempts.isNullOrEmpty()) {
                attempts.forEach { att ->
                    val ts = att.startedAt ?: rec.startedAt
                    val attU = Catalog.canonicalUpstreamModel(att.upstreamModel.ifBlank { rec.filterModel })
                    if (attU.isNotEmpty() && ts in cutoff until untilExclusive &&
                        (selectedAccount == null || att.accountId == selectedAccount)
                    ) {
                        matchedModels += attU
                    }
                }
                val finalAcc = rec.accountId?.takeIf { it.isNotBlank() }
                if (finalAcc != null && attempts.none { it.accountId == finalAcc }) {
                    val recU = Catalog.canonicalUpstreamModel(rec.filterModel)
                    val tailTs = rec.latestActivityAt
                    if (recU.isNotEmpty() && tailTs in cutoff until untilExclusive &&
                        (selectedAccount == null || finalAcc == selectedAccount)
                    ) {
                        matchedModels += recU
                    }
                }
            } else {
                val recU = Catalog.canonicalUpstreamModel(rec.filterModel)
                if (recU.isNotEmpty() && rec.startedAt in cutoff until untilExclusive &&
                    (selectedAccount == null || rec.accountId == selectedAccount)
                ) {
                    matchedModels += recU
                }
            }
            for (u in matchedModels) map[u] = (map[u] ?: 0) + 1
        }
        map
    }
    val allKnownModels = remember(preferences.accounts, records, historicalOptions.models, model) {
        val cat = Catalog.merge(preferences.accounts).entries.map { it.model.name }
        val hist = records.map { it.filterModel } + historicalOptions.models
        ModelQuotaStore.orderedUniqueUpstreamModels(
            cat + hist + listOfNotNull(model),
            emptyMap(),
            emptyList(),
            excludeAliases = false,
        )
    }

    val selection = remember(scopedWithoutModel, cutoff, untilExclusive, selectedAccount, model, query) {
        val search = query.trim()
        val targetModel = model?.let(Catalog::canonicalUpstreamModel)?.takeIf(String::isNotEmpty)
        scopedWithoutModel.filter { record ->
            record.matchesScope(
                since = cutoff,
                untilExclusive = untilExclusive,
                targetAccountId = selectedAccount,
                targetCanonicalModel = targetModel,
            ) &&
                (search.isEmpty() || listOf(
                    record.model, record.upstreamModel, record.accountLabel, record.id, record.path,
                    record.error.orEmpty(), record.errorStatus.orEmpty(), record.httpStatus?.toString().orEmpty(),
                    invocationStatusLabel(record), record.status.label,
                ).any { it.contains(search, ignoreCase = true) })
        }
    }
    val shown = remember(selection, status) { selection.filter { status.matches(it.status) } }
    val statusCounts = remember(selection) {
        InvocationFilter.entries.associateWith { filter -> selection.count { filter.matches(it.status) } }
    }
    val today = quota.atZone(ZoneId.systemDefault()).toLocalDate()
    val dayGroups = remember(shown, limit) { groupByLocalDay(shown.take(limit)) { localDay(it.startedAt) } }
    val dayCounts = remember(shown) { shown.groupingBy { localDay(it.startedAt) }.eachCount() }

    val activeChips = remember(range, customStartMs, customEndMs, selectedAccount, accountLabels, model, protocol) {
        buildList {
            if (range != HistoryRange.CURRENT_CYCLE) {
                val rangeTitle = if (range == HistoryRange.CUSTOM) {
                    val s = QuotaDay.monthDayHourMinute(Instant.ofEpochMilli(minOf(customStartMs, customEndMs)))
                    val e = QuotaDay.monthDayHourMinute(Instant.ofEpochMilli(maxOf(customStartMs, customEndMs)))
                    "$s – $e"
                } else {
                    range.label
                }
                add(ActiveFilterChip("range", rangeTitle) {
                    range = HistoryRange.CURRENT_CYCLE
                })
            }
            selectedAccount?.let { accId ->
                add(ActiveFilterChip("acc", accountLabels[accId] ?: "已选账号") {
                    selectedAccount = null
                })
            }
            model?.let { m ->
                val disp = Catalog.canonicalDisplayModel(m).ifEmpty { m }
                add(ActiveFilterChip("model", disp, monospaced = true) {
                    model = null
                })
            }
            protocol?.let { proto ->
                add(ActiveFilterChip("proto", proto.label) {
                    protocol = null
                })
            }
        }
    }
    val activeFilterCount = activeChips.size
    val filtered = activeFilterCount > 0 || status != InvocationFilter.ALL || query.isNotEmpty()
    val colors = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                        .background(colors.surfaceVariant, RoundedCornerShape(9.dp))
                        .padding(2.dp)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InvocationFilter.entries.forEach { category ->
                        val isSelected = status == category
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (isSelected) colors.surface else Color.Transparent)
                                .selectable(isSelected, role = Role.RadioButton) { status = category }
                                .padding(horizontal = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "${category.label} ${number(statusCounts.getValue(category))}",
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = colors.onSurface,
                                maxLines = 1,
                                autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 12.sp),
                            )
                        }
                    }
                }

                Surface(
                    onClick = { showFilterSheet = true },
                    shape = RoundedCornerShape(9.dp),
                    color = if (activeFilterCount > 0) colors.primaryContainer else colors.surfaceVariant,
                    contentColor = if (activeFilterCount > 0) colors.primary else colors.onSurface,
                    modifier = Modifier.height(34.dp),
                ) {
                    Row(
                        Modifier.padding(horizontal = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(BridgeIcons.Filter, contentDescription = null, modifier = Modifier.size(15.dp))
                        Text("筛选", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        if (activeFilterCount > 0) {
                            Box(
                                Modifier
                                    .heightIn(min = 18.dp)
                                    .widthIn(min = 18.dp)
                                    .background(colors.primary, CircleShape)
                                    .padding(horizontal = 5.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "$activeFilterCount",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    fontWeight = FontWeight.Bold,
                                    color = colors.onPrimary,
                                )
                            }
                        }
                    }
                }
            }

            if (activeChips.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    activeChips.forEach { chip ->
                        Surface(
                            onClick = chip.onRemove,
                            shape = CircleShape,
                            color = colors.primaryContainer,
                            contentColor = colors.primary,
                        ) {
                            Row(
                                Modifier.heightIn(min = 28.dp).padding(start = 10.dp, end = 5.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    chip.title,
                                    style = if (chip.monospaced) {
                                        MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
                                    } else {
                                        MaterialTheme.typography.labelMedium
                                    },
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Box(
                                    Modifier.size(18.dp).background(colors.primary.copy(alpha = 0.16f), CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Outlined.Close, "移除筛选", Modifier.size(11.dp))
                                }
                            }
                        }
                    }
                    if (activeChips.size > 1) {
                        Box(
                            Modifier
                                .heightIn(min = 28.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button) {
                                    range = HistoryRange.CURRENT_CYCLE
                                    selectedAccount = null
                                    model = null
                                    protocol = null
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "全部清除",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Column(Modifier.padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    InvocationStatistics(shown)
                    Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        val prefix = if (range == HistoryRange.CURRENT_CYCLE) "本额度周期 · " else ""
                        Text("${prefix}共 ${number(shown.size)} 条", style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"), color = colors.onSurfaceVariant)
                        if (phase == GatewayPhase.RUNNING) DotStatusText("实时", positive())
                    }
                }
            }
            if (!preferences.config.retainInvocations) item {
                Text(
                    "「保留调用记录」已关闭：本次记录只在 App 运行期间可见，关闭 App 后将看不到。可在 设置 → 数据 → 调用记录 中重新开启。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            if (shown.isEmpty()) item { EmptyContent(if (filtered) "没有符合当前筛选的调用记录" else "暂无调用记录") }
            dayGroups.forEachIndexed { index, group ->
                stickyHeader(key = "inv-day-$index-${group.day}") {
                    StickyDateHeader(dayHeader(group.day, today), count = dayCounts[group.day])
                }
                groupedRows(group.items, key = { it.id }) { record -> InvocationRow(record, { nav.open(Page.Invocation(record.id)) }) }
                if (index < dayGroups.lastIndex) {
                    item(key = "inv-gap-$index-${group.day}") { Spacer(Modifier.height(6.dp)) }
                }
            }
            if (shown.size > limit) item { TextButton(onClick = { limit += 50 }, modifier = Modifier.fillMaxWidth()) { Text("加载更多") } }
        }
    }

    if (showFilterSheet) {
        InvocationFilterSheet(
            quotaInstant = quota,
            range = range,
            customStartMs = customStartMs,
            customEndMs = customEndMs,
            selectedAccount = selectedAccount,
            accountOptions = accountOptions,
            accountLabels = accountLabels,
            accountTiers = accountTiers,
            selectedModel = model,
            allKnownModels = allKnownModels,
            modelCounts = modelCounts,
            selectedProtocol = protocol,
            activeFilterCount = activeFilterCount,
            onSelectRange = { next ->
                if (next == HistoryRange.CUSTOM && range != HistoryRange.CUSTOM) {
                    customStartMs = currentStart
                    customEndMs = System.currentTimeMillis()
                }
                range = next
            },
            onChangeCustomStart = { customStartMs = it },
            onChangeCustomEnd = { customEndMs = it },
            onSelectAccount = { selectedAccount = it },
            onSelectModel = { model = it },
            onSelectProtocol = { protocol = it },
            onReset = {
                range = HistoryRange.CURRENT_CYCLE
                selectedAccount = null
                model = null
                protocol = null
            },
            onDismiss = { showFilterSheet = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InvocationFilterSheet(
    quotaInstant: Instant,
    range: HistoryRange,
    customStartMs: Long,
    customEndMs: Long,
    selectedAccount: String?,
    accountOptions: List<String>,
    accountLabels: Map<String, String>,
    accountTiers: Map<String, AccountTier>,
    selectedModel: String?,
    allKnownModels: List<String>,
    modelCounts: Map<String, Int>,
    selectedProtocol: ApiProtocol?,
    activeFilterCount: Int,
    onSelectRange: (HistoryRange) -> Unit,
    onChangeCustomStart: (Long) -> Unit,
    onChangeCustomEnd: (Long) -> Unit,
    onSelectAccount: (String?) -> Unit,
    onSelectModel: (String?) -> Unit,
    onSelectProtocol: (ApiProtocol?) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var modelSearch by rememberSaveable { mutableStateOf("") }
    var showAllAccounts by rememberSaveable { mutableStateOf(false) }
    var showAllModels by rememberSaveable { mutableStateOf(false) }

    fun pickDateTime(initialMillis: Long, onPicked: (Long) -> Unit) {
        val zone = ZoneId.systemDefault()
        val initial = Instant.ofEpochMilli(initialMillis).atZone(zone)
        DatePickerDialog(
            context,
            { _, year, monthZeroBased, dayOfMonth ->
                TimePickerDialog(
                    context,
                    { _, hourOfDay, minute ->
                        val picked = LocalDateTime.of(year, monthZeroBased + 1, dayOfMonth, hourOfDay, minute)
                            .atZone(zone)
                            .toInstant()
                            .toEpochMilli()
                        onPicked(picked)
                    },
                    initial.hour,
                    initial.minute,
                    true,
                ).show()
            },
            initial.year,
            initial.monthValue - 1,
            initial.dayOfMonth,
        ).show()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.background,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(onClick = onReset, enabled = activeFilterCount > 0) { Text("重置") }
                Text("筛选", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = onDismiss) { Text("完成", fontWeight = FontWeight.SemiBold) }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionTitle("时间")
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = colors.surface,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        HistoryRange.entries.forEachIndexed { idx, item ->
                            if (idx > 0) HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                            val subtitle = when (item) {
                                HistoryRange.CURRENT_CYCLE -> {
                                    val s = QuotaDay.monthDayHourMinute(QuotaDay.start(quotaInstant))
                                    val e = QuotaDay.monthDayHourMinute(QuotaDay.next(quotaInstant))
                                    "$s – $e"
                                }
                                HistoryRange.PREVIOUS_CYCLE -> {
                                    val s = QuotaDay.monthDayHourMinute(QuotaDay.previousStart(quotaInstant))
                                    val e = QuotaDay.monthDayHourMinute(QuotaDay.start(quotaInstant))
                                    "$s – $e"
                                }
                                HistoryRange.LAST_24_HOURS -> {
                                    val s = QuotaDay.monthDayHourMinute(Instant.ofEpochMilli(System.currentTimeMillis() - 86_400_000L))
                                    "$s 起"
                                }
                                HistoryRange.CUSTOM -> {
                                    val s = QuotaDay.monthDayHourMinute(Instant.ofEpochMilli(minOf(customStartMs, customEndMs)))
                                    val e = QuotaDay.monthDayHourMinute(Instant.ofEpochMilli(maxOf(customStartMs, customEndMs)))
                                    "$s – $e"
                                }
                                else -> null
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectRange(item) }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(item.label, style = MaterialTheme.typography.bodyMedium)
                                    if (subtitle != null) {
                                        Text(
                                            subtitle,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (range == item) {
                                    Icon(Icons.Outlined.Check, "已选中", Modifier.size(18.dp), tint = colors.primary)
                                }
                            }
                        }

                        if (range == HistoryRange.CUSTOM) {
                            HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { pickDateTime(customStartMs, onChangeCustomStart) }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("开始", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    QuotaDay.monthDayHourMinute(Instant.ofEpochMilli(customStartMs)),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = colors.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { pickDateTime(customEndMs, onChangeCustomEnd) }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("结束", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    QuotaDay.monthDayHourMinute(Instant.ofEpochMilli(customEndMs)),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = colors.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }

            if (accountOptions.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionTitle("账号")
                    val visibleAccounts = if (showAllAccounts || accountOptions.size <= 5) accountOptions else accountOptions.take(5)
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.outlineVariant),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectAccount(null) }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("全部账号", style = MaterialTheme.typography.bodyMedium)
                                if (selectedAccount == null) {
                                    Icon(Icons.Outlined.Check, "已选中", Modifier.size(18.dp), tint = colors.primary)
                                }
                            }
                            visibleAccounts.forEach { accId ->
                                HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelectAccount(accId) }
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            accountLabels[accId] ?: "历史账号",
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        accountTiers[accId]?.takeIf { it != AccountTier.UNKNOWN }?.let { tier ->
                                            Badge(tier.label, tierColor(tier))
                                        }
                                    }
                                    if (selectedAccount == accId) {
                                        Icon(Icons.Outlined.Check, "已选中", Modifier.size(18.dp), tint = colors.primary)
                                    }
                                }
                            }
                            if (accountOptions.size > 5) {
                                HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { showAllAccounts = !showAllAccounts }
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        if (showAllAccounts) "收起" else "展开其余 ${accountOptions.size - 5} 个账号",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.primary,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Icon(
                                        if (showAllAccounts) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = colors.outline,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionTitle("模型")
                val q = modelSearch.trim().lowercase(Locale.ROOT)
                val matchedModels = allKnownModels.filter { upstream ->
                    val disp = Catalog.canonicalDisplayModel(upstream).lowercase(Locale.ROOT)
                    q.isEmpty() || q in disp || q in upstream.lowercase(Locale.ROOT)
                }
                val usedModels = matchedModels.filter { (modelCounts[it] ?: 0) > 0 }
                    .sortedByDescending { modelCounts[it] ?: 0 }
                val unusedModels = matchedModels.filter { (modelCounts[it] ?: 0) == 0 }

                if (allKnownModels.size > 6 || q.isNotEmpty()) {
                    OutlinedTextField(
                        value = modelSearch,
                        onValueChange = { modelSearch = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        leadingIcon = { Icon(Icons.Outlined.Search, null) },
                        placeholder = { Text("筛选模型 ID") },
                        trailingIcon = if (modelSearch.isEmpty()) null else ({
                            IconButton(onClick = { modelSearch = "" }) { Icon(Icons.Outlined.Close, "清空") }
                        }),
                    )
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = colors.surface,
                    border = BorderStroke(1.dp, colors.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        if (q.isEmpty()) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectModel(null) }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("全部模型", style = MaterialTheme.typography.bodyMedium)
                                if (selectedModel == null) {
                                    Icon(Icons.Outlined.Check, "已选中", Modifier.size(18.dp), tint = colors.primary)
                                }
                            }
                        }

                        var hasPrevRow = q.isEmpty()
                        usedModels.forEach { upstream ->
                            if (hasPrevRow) HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                            hasPrevRow = true
                            FilterModelRow(
                                upstream = upstream,
                                count = modelCounts[upstream] ?: 0,
                                selected = selectedModel != null && Catalog.canonicalUpstreamModel(selectedModel) == upstream,
                                onClick = { onSelectModel(upstream) },
                            )
                        }

                        if (q.isNotEmpty()) {
                            unusedModels.forEach { upstream ->
                                if (hasPrevRow) HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                                hasPrevRow = true
                                FilterModelRow(
                                    upstream = upstream,
                                    count = 0,
                                    selected = selectedModel != null && Catalog.canonicalUpstreamModel(selectedModel) == upstream,
                                    onClick = { onSelectModel(upstream) },
                                )
                            }
                        } else if (unusedModels.isNotEmpty()) {
                            if (hasPrevRow) HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { showAllModels = !showAllModels }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (showAllModels) "收起" else "展开其余 ${unusedModels.size} 个未调用的模型",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                                Icon(
                                    if (showAllModels) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = colors.outline,
                                )
                            }
                            if (showAllModels) {
                                unusedModels.forEach { upstream ->
                                    HorizontalDivider(Modifier.padding(start = 14.dp), color = colors.outlineVariant)
                                    FilterModelRow(
                                        upstream = upstream,
                                        count = 0,
                                        selected = selectedModel != null && Catalog.canonicalUpstreamModel(selectedModel) == upstream,
                                        onClick = { onSelectModel(upstream) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionTitle("协议")
                val protocols: List<ApiProtocol?> = listOf(null, ApiProtocol.OPENAI, ApiProtocol.GEMINI)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    protocols.forEachIndexed { idx, proto ->
                        SegmentedButton(
                            selected = selectedProtocol == proto,
                            onClick = { onSelectProtocol(proto) },
                            shape = SegmentedButtonDefaults.itemShape(idx, protocols.size),
                        ) {
                            Text(proto?.label ?: "全部")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterModelRow(
    upstream: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            Catalog.canonicalDisplayModel(upstream),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = if (count > 0) colors.onSurface else colors.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count > 0) {
            Text(
                "${number(count)} 次",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
        if (selected) {
            Icon(Icons.Outlined.Check, "已选中", Modifier.size(18.dp), tint = colors.primary)
        }
    }
}

private data class DayGroup<K, T>(val day: K, val items: List<T>)

private fun <K, T> groupByLocalDay(items: List<T>, dayOf: (T) -> K): List<DayGroup<K, T>> {
    val result = mutableListOf<Pair<K, MutableList<T>>>()
    for (item in items) {
        val day = dayOf(item)
        val last = result.lastOrNull()
        if (last != null && last.first == day) {
            last.second.add(item)
        } else {
            result.add(day to mutableListOf(item))
        }
    }
    return result.map { (day, bucket) -> DayGroup(day, bucket) }
}

@Composable
private fun StickyDateHeader(title: String, count: Int? = null) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(colors.background).padding(top = 8.dp, bottom = 6.dp).semantics { heading() },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = colors.onSurfaceVariant)
        if (count != null) {
            Text(
                "${number(count)} 条",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant.copy(alpha = 0.8f),
            )
        }
    }
}

@Composable
private fun RecordFilterPill(label: String, selected: Boolean, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        label,
        modifier = Modifier.clip(CircleShape)
            .background(if (selected) colors.onSurface else colors.surface)
            .selectable(selected, role = Role.RadioButton, onClick = choose)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        color = if (selected) colors.surface else colors.onSurface,
        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
    )
}

private fun <T> LazyListScope.groupedRows(records: List<T>, key: (T) -> Any, row: @Composable (T) -> Unit) {
    itemsIndexed(records, key = { _, record -> key(record) }) { index, record ->
        val first = index == 0
        val last = index == records.lastIndex
        val colors = MaterialTheme.colorScheme
        val cardShape = MaterialTheme.shapes.large
        val square = CornerSize(0.dp)
        val shape = cardShape.copy(
            topStart = if (first) cardShape.topStart else square,
            topEnd = if (first) cardShape.topEnd else square,
            bottomStart = if (last) cardShape.bottomStart else square,
            bottomEnd = if (last) cardShape.bottomEnd else square,
        )
        Column(Modifier.fillMaxWidth().clip(shape).background(colors.surface).drawWithCache {
            val stroke = Stroke(2.dp.toPx())
            // Extend the outline beyond adjoining rows so only the outer group edges remain visible.
            val top = if (first) 0f else stroke.width
            val bottom = if (last) 0f else stroke.width
            val outline = shape.createOutline(Size(size.width, size.height + top + bottom), layoutDirection, this)
            onDrawWithContent {
                drawContent()
                translate(top = -top) { drawOutline(outline, colors.outlineVariant, style = stroke) }
            }
        }) {
            row(record)
            if (!last) HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = colors.outlineVariant)
        }
    }
}

private val InvocationRecord.filterModel: String get() = upstreamModel.ifBlank { model }

@Composable
private fun InvocationStatistics(records: List<InvocationRecord>) {
    val stats = remember(records) {
        val counts = InvocationCounts.calculate(records)
        val cancelled = records.count { it.status == InvocationStatus.CANCELLED }
        val ttft = records.asSequence().filter { it.stream && it.status == InvocationStatus.SUCCESS }
            .mapNotNull { it.ttftMs?.takeIf { first -> first >= 0 }?.toDouble() }.average().takeIf(Double::isFinite)?.roundToLong()
        val input = records.sumOf { it.inputTotal?.toDouble() ?: 0.0 }
        val output = records.sumOf { it.outputTotal?.toDouble() ?: 0.0 }
        val cached = records.sumOf { it.cachedInput.toDouble() }
        val thinking = records.sumOf { it.thinkingTokens.coerceAtLeast(0).toDouble() }
        val success = percentage(counts.success.toDouble(), (counts.success + counts.errors).toDouble())
        val speed = generationSpeed(counts.averageSpeed)
        listOf(
            Triple("调用", "${number(counts.total)} 次", "成功率 $success · 取消 ${number(cancelled)}"),
            Triple("平均首字", duration(ttft), "生成均速 $speed"),
            Triple("输入 Token", compactTokens(input.toLong()), "缓存命中 ${percentage(cached, input)}"),
            Triple("输出 Token", compactTokens(output.toLong()), "含思考 ${percentage(thinking, output)}"),
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        stats.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (title, value, note) -> StatCard(title, value, note, Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun StatCard(title: String, value: String, note: String?, modifier: Modifier) = GatewayCard(modifier, contentPadding = 10.dp, spacing = 4.dp) {
    Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, modifier = Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
        fontWeight = FontWeight.SemiBold, autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = 16.sp), maxLines = 1,
        overflow = TextOverflow.Ellipsis)
    if (note != null) Text(note, style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun compactTokens(count: Long): String {
    val sign = if (count < 0) "-" else ""
    val value = kotlin.math.abs(count).toDouble()
    if (value < 1_000.0) return "$sign${value.toLong()}"
    val units = arrayOf("K", "M", "B", "T")
    var scaled = value / 1_000.0
    var unitIndex = 0
    while (scaled >= 999.5 && unitIndex < units.lastIndex) {
        scaled /= 1_000.0
        unitIndex++
    }
    val formatted = when {
        scaled >= 100.0 -> String.format(Locale.US, "%.0f", scaled)
        scaled >= 10.0 -> String.format(Locale.US, "%.1f", scaled).removeSuffix(".0")
        else -> String.format(Locale.US, "%.2f", scaled).trimEnd('0').trimEnd('.')
    }
    return "$sign$formatted${units[unitIndex]}"
}
private fun generationSpeed(value: Double?): String = value?.let { "${number(it.roundToLong())} t/s" } ?: "—"

private val InvocationRecord.cachedInput: Long get() = cacheTokens.coerceIn(0L, inputTokens?.coerceAtLeast(0L) ?: 0L)

private fun percentage(count: Double, total: Double): String =
    if (total > 0.0) String.format(Locale.ROOT, "%.1f", count / total * 100.0).removeSuffix(".0") + "%" else "—"

private fun isStreamingDelivery(delivery: String): Boolean =
    delivery == "SSE" || delivery == "JSON 流" || delivery == "流式"

private fun deliveryShortLabel(delivery: String): String =
    if (isStreamingDelivery(delivery)) "流式" else "非流"

private fun deliveryDetailLabel(delivery: String): String = when (delivery) {
    "SSE" -> "流式（SSE）"
    "JSON 流" -> "流式（JSON 流）"
    "流式" -> "流式"
    else -> "非流"
}

@Composable
private fun deliveryTagColor(delivery: String): Color =
    if (isStreamingDelivery(delivery)) thinkingColor() else tierColor(AccountTier.PRO)

@Composable
internal fun InvocationRow(record: InvocationRecord, open: () -> Unit, compact: Boolean = false) {
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            InvocationStatusTag(record)
            Text(record.model.ifBlank { record.path }, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, maxLines = if (compact) 1 else 2,
                overflow = TextOverflow.Ellipsis)
            Text(
                if (compact) compactRowTime(record.startedAt) else localTime(record.startedAt),
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Badge(record.protocol.label, MaterialTheme.colorScheme.primary)
            Badge(deliveryShortLabel(record.delivery), deliveryTagColor(record.delivery))
            if (record.accountLabel.isNotBlank()) {
                SecondaryTag(record.accountLabel, Modifier.weight(1f, fill = false))
            }
            if (record.tier != AccountTier.UNKNOWN) {
                Badge(record.tier.label, tierColor(record.tier))
            }
        }
        val error = record.error
        if (!error.isNullOrBlank()) {
            Text(error, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis,
                color = invocationErrorTextColor(record), style = MaterialTheme.typography.bodySmall)
        } else if (!compact && (record.inputTotal != null || record.outputTotal != null)) {
            val inputNote = buildList {
                if (record.cachedInput > 0) {
                    add("缓存 ${number(record.cachedInput)}")
                    add(percentage(record.cachedInput.toDouble(), (record.inputTotal ?: 0L).toDouble()))
                }
                if (record.toolInputTokens > 0) add("工具 ${number(record.toolInputTokens)}")
            }.joinToString(" · ").takeIf(String::isNotEmpty)
            val outputNote = record.thinkingTokens.takeIf { it > 0 }?.let { "思考 ${number(it)}" }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InvocationTokenCell("输入", record.inputTotal, inputNote, if (record.cachedInput > 0) positive() else toolInputColor(), Modifier.weight(1f))
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                InvocationTokenCell("输出", record.outputTotal, outputNote, MaterialTheme.colorScheme.primary, Modifier.weight(1f))
            }
        }
        InvocationTimingLine(record, compact)
        if (!compact && record.status == InvocationStatus.ACTIVE) {
            val answer = record.answerPreview.trim()
            val thought = record.thoughtPreview.trim()
            val preview = answer.ifEmpty { thought }
            if (preview.isNotEmpty()) {
                val isThought = answer.isEmpty()
                Text(
                    (if (isThought) "思考 · " else "正文 · ") + preview.takeLast(90).replace('\n', ' ').trim(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isThought) thinkingColor() else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        InvocationTags(record, schedulingOnly = compact)
    }
}

@Composable
private fun InvocationTimingLine(record: InvocationRecord, compact: Boolean) {
    val active = record.status == InvocationStatus.ACTIVE
    val elapsedSeconds = if (active && record.durationMs == null) {
        val owner = LocalLifecycleOwner.current
        val startedAt = record.startedAt
        val seconds by produceState((System.currentTimeMillis() - startedAt).coerceAtLeast(0) / 1000, owner, startedAt) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0)
                    value = elapsed / 1000
                    delay(1000 - elapsed % 1000)
                }
            }
        }
        seconds
    } else null
    val timings = buildList {
        if (compact && record.error == null) {
            val input = record.inputTotal
            val output = record.outputTotal
            if (input != null && output != null) add("输入 ${number(input)} · 输出 ${number(output)}")
        }
        record.ttftMs?.let { add("首字 ${duration(it)}") }
        if (active && isThinkingLive(record)) add("思考中")
        else if (active && record.livePhase == "tool") add("调用工具中")
        else if (record.stream && record.ttftMs == null && active) add("等待首字")
        record.durationMs?.let { add("耗时 ${duration(it)}") }
        elapsedSeconds?.let { add("已用 ${it}s") }
        if (!compact) record.tokensPerSecond?.let { add(generationSpeed(it)) }
    }
    val generating = !compact && record.stream && active && record.ttftMs != null
    if (timings.isEmpty() && !generating) return
    val liveLabel = if (isThinkingLive(record)) "思考中" else "生成中"
    val colors = MaterialTheme.colorScheme
    Text(
        buildAnnotatedString {
            append(timings.joinToString(" · "))
            if (generating && liveLabel !in timings) {
                if (timings.isNotEmpty()) append(" · ")
                withStyle(SpanStyle(color = colors.primary)) { append(liveLabel) }
            }
        },
        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
        color = colors.onSurfaceVariant,
    )
}

@Composable
private fun invocationErrorTextColor(record: InvocationRecord): Color =
    if (record.status == InvocationStatus.CANCELLED) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error

@Composable
private fun InvocationTokenCell(title: String, count: Long?, note: String?, tone: Color, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(count?.let(::number) ?: "—", style = style, fontWeight = FontWeight.SemiBold)
        }
        note?.let { Text(it, style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"), color = tone) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InvocationTags(record: InvocationRecord, schedulingOnly: Boolean = false) {
    val tags = buildList {
        if (record.retryCount > 0) add("重试 ×${record.retryCount}")
        if (record.switchCount > 0) add("切号 ×${record.switchCount}")
        if (record.continued > 0) add("续写 ${record.continued} 轮")
        if (!schedulingOnly) {
            val toolCount = record.toolCallCount ?: record.tools.size
            if (toolCount > 0) add("工具 ×$toolCount")
            if (record.groundingSources > 0) add("搜索来源 ${record.groundingSources}")
            if (record.imageInput) add("图片输入")
            if (record.blocked) add("内容拦截")
        }
    }
    if (tags.isNotEmpty()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            tags.forEach { Badge(it, if (it == "内容拦截") pendingAccountColor() else MaterialTheme.colorScheme.primary) }
        }
    }
}

private fun isCancelledInvocation(record: InvocationRecord): Boolean =
    record.status == InvocationStatus.CANCELLED || record.httpStatus == 499

private fun invocationStatusLabel(record: InvocationRecord): String =
    if (isCancelledInvocation(record)) {
        "取消"
    } else {
        record.httpStatus?.toString() ?: if (record.status == InvocationStatus.ACTIVE && record.stream) {
            deliveryShortLabel(record.delivery)
        } else record.status.label
    }

@Composable
private fun InvocationStatusTag(record: InvocationRecord) {
    val label = invocationStatusLabel(record)
    val fixedBox = isCancelledInvocation(record) || record.httpStatus != null || label.length <= 2
    StatusCodeBadge(label, invocationColor(record), fixedThreeDigitSize = fixedBox)
}

@Composable
private fun invocationColor(record: InvocationRecord) = when {
    record.status == InvocationStatus.CANCELLED -> MaterialTheme.colorScheme.onSurfaceVariant
    record.httpStatus == 429 || record.blocked -> pendingAccountColor()
    record.status == InvocationStatus.SUCCESS -> positive()
    record.status == InvocationStatus.ACTIVE -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.error
}

@Composable
internal fun InvocationScreen(runtime: BridgeRuntime, nav: BridgeNavigation, id: String) {
    val version by runtime.invocations.revision.collectAsStateWithLifecycle()
    val live by runtime.invocations.visible.collectAsStateWithLifecycle()
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val toast = LocalToast.current
    var loaded by remember(id) { mutableStateOf(false) }
    val saved by produceState<InvocationRecord?>(null, id, version) {
        value = runtime.invocations.detail(id)
        loaded = true
    }
    val record = live[id] ?: saved
    if (record == null) {
        if (!loaded) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else EmptyContent("找不到这条调用记录")
        return
    }
    val captureIndex by runtime.captures.summaries.collectAsStateWithLifecycle()
    val capture = record.captureId?.takeIf { id -> captureIndex.any { it.id == id } }
    SelectionContainer {
        InvocationDetail(record, capture, preferences.config.saveCaptures, nav, copyId = {
            runCatching { copyText(context, "请求 ID", record.id) }.onSuccess { toast("已复制请求 ID") }.onFailure(runtime::report)
        })
    }
}

@Composable
private fun InvocationDetail(record: InvocationRecord, capture: String?, saveCaptures: Boolean, nav: BridgeNavigation,
    copyId: () -> Unit) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            GatewayCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    InvocationStatusTag(record)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(record.model.ifBlank { record.path }, style = MaterialTheme.typography.titleSmall,
                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                        Text(
                            fullDateTime(record.startedAt),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val accountTier = record.tier.takeUnless { it == AccountTier.UNKNOWN }?.label.orEmpty()
                        val meta = listOf(
                            record.protocol.label,
                            deliveryDetailLabel(record.delivery),
                            record.accountLabel,
                            accountTier,
                        ).filter { it.isNotBlank() }.joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                InvocationTags(record)
                record.error?.let { Text(it, color = invocationErrorTextColor(record), style = MaterialTheme.typography.bodySmall) }
                when {
                    capture != null -> CompactJumpTonalButton(
                        text = "查看请求与响应",
                        onClick = { nav.open(Page.Capture(capture)) },
                    )
                    saveCaptures -> Text(
                        if (record.status == InvocationStatus.ACTIVE) "请求完成后可查看保存的请求与响应。" else "此请求暂无请求与响应记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (record.status == InvocationStatus.ACTIVE) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    SectionTitle("实时动态")
                    LiveActivityCard(record, compact = false)
                }
            }
        } else if (record.thoughtPreview.isNotBlank() || record.answerPreview.isNotBlank()) {
            item { OutputPreviewCard(record) }
        }
        item { InvocationMetrics(record) }
        if (record.events.isNotEmpty()) item { InvocationTimeline(record.events) }
        if (record.inputTotal != null || record.outputTotal != null) item { TokenComposition(record) }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                SectionTitle("请求信息")
                GatewayCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("请求 ID", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(record.id, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                        IconButton(onClick = copyId) { Icon(BridgeIcons.Copy, "复制请求 ID") }
                    }
                    DetailValue("路径", record.path, monospaced = true)
                    if (record.model.isNotBlank()) DetailValue("客户端模型", record.model, monospaced = true)
                    if (record.upstreamModel.isNotEmpty()) DetailValue("上游模型", record.upstreamModel, monospaced = true)
                    if (record.upstreamModel.isNotBlank()) DetailValue("思考配置", record.thinking ?: "模型默认")
                    if (record.accountLabel.isNotEmpty()) {
                        val account = buildList {
                            add(record.accountLabel)
                            if (record.tier != AccountTier.UNKNOWN) add(record.tier.label)
                            if (record.switchCount > 0) add("尝试 ${record.switchCount + 1} 个")
                        }.joinToString(" · ")
                        DetailValue(if (record.status == InvocationStatus.SUCCESS) "命中账号" else "最后尝试账号", account)
                    }
                    if (record.channel == VertexModels.CHANNEL) {
                        DetailValue("渠道", "${VertexModels.DISPLAY_CHANNEL}（${VertexModels.PREFIX}* · 与 Playground 共用同一网关）")
                    }
                    if (record.channel == RobinModels.CHANNEL) {
                        DetailValue("渠道", "${RobinModels.DISPLAY_CHANNEL}（${RobinModels.PREFIX}* · Google OAuth 授权 · 与 Playground/Vertex 共用同一网关）")
                    }
                    if (record.channel == GeminiApiModels.CHANNEL) {
                        DetailValue("渠道", "${GeminiApiModels.DISPLAY_CHANNEL}（${GeminiApiModels.PREFIX}* · Google AI Studio 免费层 · 与其它渠道共用同一网关）")
                    }
                    record.estimatedUsd?.let { usd ->
                        DetailValue("估算费用", "${VertexCost.formatUsd(usd)} · ${VertexCost.formatCny(usd)}（按官网标价估算，非账单）")
                    }
                    DetailValue("重试 / 续写", "${record.retryCount} 次 / ${record.continued} 轮", monospaced = true)
                    record.finishReason?.let { DetailValue("上游结束原因", it, monospaced = true) }
                    record.clientFinishReason?.takeIf { it != record.finishReason }?.let { DetailValue("客户端结束原因", it, monospaced = true) }
                    record.errorStatus?.let { DetailValue("错误类型", it, monospaced = true) }
                    if (record.tools.isNotEmpty()) DetailValue("工具", record.tools.joinToString(" · "), monospaced = true)
                    if (record.groundingSources > 0) DetailValue("搜索来源", "${record.groundingSources} 个", monospaced = true)
                }
            }
        }
    }
}

@Composable
private fun InvocationMetrics(record: InvocationRecord) {
    val metrics = listOf(
        "首字" to duration(record.ttftMs),
        "总耗时" to duration(record.durationMs),
        "生成速度" to generationSpeed(record.tokensPerSecond),
    )
    if (LocalDensity.current.fontScale >= 1.5f) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            metrics.forEach { (title, value) -> StatCard(title, value, null, Modifier.fillMaxWidth()) }
        }
    } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            metrics.forEach { (title, value) -> StatCard(title, value, null, Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun InvocationTimeline(events: List<InvocationEvent>) {
    val colors = MaterialTheme.colorScheme
    val connectorColor = strongBorderColor()
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("调度与执行时间线")
            Text("相对收到请求", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        GatewayCard(contentPadding = 12.dp, spacing = 0.dp) {
            events.forEachIndexed { index, event ->
                val (icon, tone) = timelineStyle(event.title)
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Column(Modifier.width(27.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(27.dp).background(tone.copy(alpha = 0.12f), CircleShape), contentAlignment = Alignment.Center) {
                            Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp), tint = tone)
                        }
                        if (index < events.lastIndex) {
                            Box(Modifier.width(1.dp).weight(1f).background(connectorColor))
                        }
                    }
                    Column(Modifier.weight(1f).padding(top = 3.dp, bottom = if (index < events.lastIndex) 12.dp else 2.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(event.timelineTitle, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        val detail = event.timelineDetail
                        if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Text("+${duration(event.offsetMs)}", Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"), color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

// 事件原名还用于区分成功、取消和失败。只统一展示文案，已有记录同样适用。
private val InvocationEvent.timelineTitle: String
    get() = when (title) {
        "选中账号" -> "选择账号"
        "选中渠道" -> "选择渠道"
        "网页签名" -> "签名完成"
        "收到首包", "收到上游首段响应" -> "首段响应"
        "收到响应头" -> "响应头"
        "长输出续写" -> "自动续写"
        "请求完成", "请求取消", "请求失败" -> "请求结束"
        else -> title
    }

private val InvocationEvent.timelineDetail: String
    get() = detail.ifBlank {
        when (title) {
            "收到首包" -> "收到上游首段内容"
            "收到上游首段响应" -> title
            else -> ""
        }
    }

@Composable
private fun timelineStyle(title: String): Pair<ImageVector, Color> {
    val colors = MaterialTheme.colorScheme
    return when (title) {
        "收到请求" -> Icons.Outlined.Info to colors.onSurfaceVariant
        "解析模型" -> BridgeIcons.Processor to colors.onSurfaceVariant
        "选中账号", "选择账号" -> Icons.Outlined.Person to colors.primary
        "切换账号" -> BridgeIcons.Swap to colors.primary
        "选中渠道", "选择渠道" -> BridgeIcons.Vertex to colors.tertiary
        "切换 Key" -> BridgeIcons.Swap to colors.tertiary
        "切换区域" -> BridgeIcons.Globe to pendingAccountColor()
        "重试" -> Icons.Outlined.Refresh to pendingAccountColor()
        "跳过账号", "模型冷却" -> BridgeIcons.Clock to pendingAccountColor()
        "签名完成", "网页签名" -> Icons.Outlined.Edit to colors.primary
        "收到首包", "收到上游首段响应", "收到响应头", "首段响应" -> BridgeIcons.Bolt to colors.primary
        "长输出续写", "自动续写" -> Icons.Outlined.Refresh to colors.primary
        "工具调用" -> Icons.Outlined.Build to colors.primary
        "搜索来源" -> Icons.Outlined.Search to colors.primary
        "请求完成", "请求结束" -> Icons.Outlined.Check to positive()
        "请求取消" -> Icons.Outlined.Close to colors.onSurfaceVariant
        "请求失败", "上游尝试失败" -> BridgeIcons.AlertCircle to colors.error
        else -> Icons.Outlined.Info to colors.onSurfaceVariant
    }
}

@Composable
private fun TokenComposition(record: InvocationRecord) {
    val cached = record.cachedInput
    val hasToolInput = record.toolInputTokens > 0
    val rows = listOfNotNull(Triple("未缓存输入", (record.inputTokens ?: 0).coerceAtLeast(0) - cached, MaterialTheme.colorScheme.primary),
        Triple("缓存命中", cached, positive()),
        Triple("工具输入", record.toolInputTokens, toolInputColor()).takeIf { hasToolInput },
        Triple("思考", record.thinkingTokens.coerceAtLeast(0), thinkingColor()),
        Triple("输出正文", (record.outputTokens ?: 0).coerceAtLeast(0), tierColor(AccountTier.PRO)))
    val total = rows.sumOf { it.second.toDouble() }
    val tenths = remember(rows) {
        if (total == 0.0) return@remember emptyList()
        val exact = rows.map { it.second / total * 1000.0 }
        val rounded = exact.map { it.toInt() }.toMutableList()
        exact.indices.sortedByDescending { exact[it] - rounded[it] }.take((1000 - rounded.sum()).coerceAtLeast(0))
            .forEach { rounded[it]++ }
        rounded
    }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        SectionTitle("Token 构成")
        GatewayCard {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val cacheRate = percentage(cached.toDouble(), (record.inputTotal ?: 0L).toDouble())
                val thoughtRate = percentage(record.thinkingTokens.coerceAtLeast(0).toDouble(), (record.outputTotal ?: 0L).toDouble())
                val cacheNote = "缓存命中率 $cacheRate" + if (hasToolInput) " · 含工具输入" else ""
                InvocationTokenTotal("输入", record.inputTotal, cacheNote, Modifier.weight(1f))
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                InvocationTokenTotal("输出", record.outputTotal, "思考占比 $thoughtRate", Modifier.weight(1f))
            }
            if (total > 0.0) Row(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape)) {
                rows.filter { it.second > 0 }.forEach { (_, count, color) ->
                    Box(Modifier.weight((count / total).toFloat()).fillMaxHeight().background(color))
                }
            }
            rows.forEachIndexed { index, (label, count, color) ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DotStatusText(label, color, Modifier.weight(1f))
                    Text(number(count), style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"))
                    if (total > 0.0) Text(percentage(tenths[index].toDouble(), 1000.0),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun InvocationTokenTotal(title: String, count: Long?, note: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(count?.let(::number) ?: "—", Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.SemiBold, autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = 16.sp), maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        Text(note, style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun CaptureList(runtime: BridgeRuntime, nav: BridgeNavigation, search: String) {
    val summary by runtime.captures.summaries.collectAsStateWithLifecycle()
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    var category by rememberSaveable { mutableStateOf<CaptureCategory?>(CaptureCategory.CHAT) }
    val captures = remember(summary, category, search) {
        val term = search.trim()
        summary.filter { entry -> (category == null || entry.category == category) &&
            (term.isEmpty() || listOf(entry.clientPath, entry.model, entry.protocolKind, entry.accountLabel).any { it.contains(term, true) }) }
    }
    val dayGroups = remember(captures) { groupByLocalDay(captures) { parseLogDay(it.createdAt) } }
    val today = LocalDate.now()
    LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Column(Modifier.padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CaptureCategory.entries.forEach { key -> RecordFilterPill(key.label, category == key) { category = key } }
                    RecordFilterPill("全部", category == null) { category = null }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    val style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
                    val color = MaterialTheme.colorScheme.onSurfaceVariant
                    Text("共 ${number(captures.size)} 条", style = style, color = color)
                    Text("${memory(summary.sumOf { it.byteSize })} / ${preferences.config.captureLimitMB} MB", style = style, color = color)
                }
            }
        }
        if (captures.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 36.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val saving = preferences.config.saveCaptures
                val colors = MaterialTheme.colorScheme
                Icon(BridgeIcons.Inbox, contentDescription = null, modifier = Modifier.size(36.dp), tint = colors.outline)
                Text(if (saving) "当前分类下暂无请求与响应" else "请求与响应保存已关闭",
                    style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center, fontWeight = FontWeight.Medium)
                Text(if (saving) "发送请求后会在这里展示原始报文" else "可在「设置 → 请求与响应」中开启保存。",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }
        dayGroups.forEachIndexed { index, group ->
            val keyDay = group.day?.toString() ?: "unknown"
            stickyHeader(key = "cap-day-$index-$keyDay") {
                StickyDateHeader(group.day?.let { dayHeader(it, today) } ?: "未知日期", count = group.items.size)
            }
            groupedRows(group.items, key = { it.id }) { entry -> CaptureRow(entry) { nav.open(Page.Capture(entry.id)) } }
            if (index < dayGroups.lastIndex) {
                item(key = "cap-gap-$index-$keyDay") { Spacer(Modifier.height(6.dp)) }
            }
        }
    }
}

@Composable
private fun CaptureRow(entry: CaptureSummary, open: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        val secondary = MaterialTheme.colorScheme.onSurfaceVariant
        val smallNumbers = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            CaptureStatusTag(entry.httpStatus)
            Text(
                entry.model.ifBlank { entry.clientPath },
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(displayLogTime(entry.createdAt), style = smallNumbers, color = secondary)
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (entry.protocolKind.isNotBlank()) Badge(entry.protocolKind, MaterialTheme.colorScheme.primary)
            if (entry.category == CaptureCategory.CHAT) {
                val streamColor = if (entry.stream) thinkingColor() else tierColor(AccountTier.PRO)
                Badge(if (entry.stream) "流式" else "非流", streamColor)
            } else {
                Badge("其他", secondary)
            }
            if (entry.accountLabel.isNotBlank()) {
                SecondaryTag(entry.accountLabel, Modifier.weight(1f, fill = false))
            }
        }
        Text(
            "${duration(entry.durationMs)} · ${memory(entry.byteSize)}",
            style = smallNumbers,
            color = secondary,
        )
    }
}

@Composable
private fun CaptureStatusTag(code: Int, showsProtocol: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val tone = when (code) {
        in 200..399 -> positive()
        429 -> pendingAccountColor()
        0, 499 -> colors.onSurfaceVariant
        else -> colors.error
    }
    val label = when {
        code == 499 -> "取消"
        code == 0 -> "—"
        showsProtocol -> "HTTP $code"
        else -> code.toString()
    }
    StatusCodeBadge(label, tone, fixedThreeDigitSize = !showsProtocol)
}

@Composable
private fun SecondaryTag(text: String, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(modifier, shape = RoundedCornerShape(6.dp), color = color.copy(alpha = 0.12f)) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun displayLogTime(timestamp: String, date: Boolean = false): String =
    runCatching { localTime(Instant.parse(timestamp).toEpochMilli(), date) }.getOrDefault(timestamp)

private fun displayFullDateTime(timestamp: String): String =
    runCatching { fullDateTime(Instant.parse(timestamp).toEpochMilli()) }.getOrDefault(timestamp)

private fun parseLogDay(timestamp: String): LocalDate? =
    runCatching { localDay(Instant.parse(timestamp).toEpochMilli()) }.getOrNull()

private const val clipboardCharacterLimit = 150_000

private data class LogClearTarget(val launchId: Long?)

@Composable
private fun RuntimeLogsToolbar(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val context = LocalContext.current
    val resolver = context.applicationContext.contentResolver
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    var clear by remember { mutableStateOf<LogClearTarget?>(null) }
    var copying by remember { mutableStateOf(false) }
    var waitingForExport by rememberSaveable { mutableStateOf(false) }
    var exportBatch by rememberSaveable { mutableStateOf<Long?>(null) }
    fun matchesLogFilter(entry: RuntimeLog, minLevel: LogLevel?, term: String): Boolean =
        (minLevel == null || entry.level >= minLevel) &&
            (term.isEmpty() || entry.message.contains(term, ignoreCase = true) || entry.category.contains(term, ignoreCase = true))

    val exportLogs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val target = exportBatch
        val activeLevel = nav.logsLevel
        val activeTerm = nav.logsQuery.trim()
        waitingForExport = false
        exportBatch = null
        if (uri != null) runtime.scope.perform(runtime) {
            copying = true
            try {
                withContext(Dispatchers.IO) {
                    val stream = resolver.openOutputStream(uri) ?: error("无法保存日志文件。")
                    stream.bufferedWriter().use { writer ->
                        runtime.logs.visit(target) { record ->
                            if (matchesLogFilter(record, activeLevel, activeTerm)) {
                                writer.appendLine(record.dumpLine())
                            }
                            true
                        }
                    }
                }
                        toast(if (activeLevel != null || activeTerm.isNotEmpty()) "已保存筛选日志" else "已保存日志")
            } finally { copying = false }
        }
    }
    val selected = nav.selectedLogLaunchId
    val hasLogFilter = nav.logsLevel != null || nav.logsQuery.isNotBlank()
    val hasLiveLogs by remember(runtime) { runtime.logs.latest.map { it.isNotEmpty() }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = false)
    val enabled = (selected != null || hasLiveLogs) && !copying && !waitingForExport
    IconButton(enabled = enabled, onClick = {
        waitingForExport = true
        exportBatch = selected
        try {
            exportLogs.launch("gggateway-logs-${selected ?: runtime.logs.launchId}.txt")
        } catch (error: Exception) {
            waitingForExport = false
            exportBatch = null
            toast(error.message ?: "无法导出日志文件")
        }
    }) { Icon(BridgeIcons.Export, if (hasLogFilter) "导出筛选后的日志" else "导出日志文件") }
    IconButton(enabled = enabled, onClick = {
        val activeLevel = nav.logsLevel
        val activeTerm = nav.logsQuery.trim()
        val filteredCopy = activeLevel != null || activeTerm.isNotEmpty()
        scope.perform(runtime) {
            copying = true
            try {
                val buffer = StringBuilder()
                var copied = 0
                val complete = runtime.logs.visit(selected) { entry ->
                    if (!matchesLogFilter(entry, activeLevel, activeTerm)) return@visit true
                    val line = entry.dumpLine()
                    if (line.length + buffer.length + 1 > clipboardCharacterLimit) false
                    else {
                        buffer.appendLine(line)
                        copied++
                        true
                    }
                }
                when {
                    !complete -> {
                        waitingForExport = true
                        exportBatch = selected
                        toast("日志较大，可完整保存为文件")
                        try { exportLogs.launch("gggateway-logs-${selected ?: runtime.logs.launchId}.txt") }
                        catch (error: Exception) {
                            waitingForExport = false
                            exportBatch = null
                            throw error
                        }
                    }
                    copied == 0 -> toast("暂无日志")
                    else -> {
                        copyText(context, "运行日志", buffer.toString(), sensitive = true)
                        toast(if (filteredCopy) "已复制 $copied 条筛选日志" else "已复制 $copied 条日志")
                    }
                }
            } finally { copying = false }
        }
    }) { Icon(BridgeIcons.Copy, if (hasLogFilter) "复制筛选后的日志" else "复制当前批次日志") }
    IconButton(enabled = enabled, onClick = { clear = LogClearTarget(selected) }) { Icon(Icons.Outlined.Delete, "清空所选批次的日志") }
    clear?.let { target ->
        AlertDialog(onDismissRequest = { clear = null }, title = { Text("清空所选启动批次的日志？") },
            dismissButton = { TextButton(onClick = { clear = null }) { Text("取消") } }, confirmButton = {
                TextButton(onClick = {
                    clear = null
                    scope.perform(runtime) {
                        runtime.logs.clear(target.launchId)
                        if (nav.selectedLogLaunchId == target.launchId) nav.selectedLogLaunchId = null
                        nav.logListRevision++
                    }
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            })
    }
}

@Composable
private fun RuntimeLogs(runtime: BridgeRuntime, nav: BridgeNavigation, search: String) {
    val selected = nav.selectedLogLaunchId
    val reload = nav.logListRevision
    val level = nav.logsLevel
    var count by rememberSaveable(selected, reload) { mutableIntStateOf(600) }
    val launches by produceState<List<LogLaunch>?>(null, reload) { value = runtime.logs.launches() }
    val live = if (selected == null) runtime.logs.latest.collectAsStateWithLifecycle().value else emptyList()
    val archived by key(selected, reload) {
        produceState<List<RuntimeLog>?>(null, count) { value = runtime.logs.page(selected, limit = count) }
    }
    LaunchedEffect(selected, launches) {
        if (selected != null && launches?.none { it.id == selected } == true) nav.selectedLogLaunchId = null
    }
    val logs = remember(live, archived, selected, level, search) {
        val minimum = level
        val term = search.trim()
        val saved = archived.orEmpty()
        val source = if (selected == null) (live.asReversed() + saved).distinctBy { it.id } else saved
        source.filter {
            (minimum == null || it.level >= minimum) && (term.isEmpty() || it.message.contains(term, true) || it.category.contains(term, true))
        }.sortedByDescending { it.id }
    }
    LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val history = launches.orEmpty()
                if (history.isNotEmpty()) {
                    ChoiceSetting("App 启动批次", selected, listOf(null) + history.map { it.id }, { id ->
                        if (id == null) "本次启动"
                        else localTime(history.firstOrNull { it.id == id }?.started?.toEpochMilli() ?: id, true)
                    }) { nav.selectedLogLaunchId = it }
                }
                FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(null, LogLevel.INFO, LogLevel.WARN, LogLevel.ERROR).forEach { filter ->
                        val label = when (filter) {
                            null -> "全部"
                            LogLevel.ERROR -> "ERROR"
                            else -> "$filter+"
                        }
                        RecordFilterPill(label, level == filter) { nav.logsLevel = filter }
                    }
                }
            }
        }
        if (logs.isEmpty()) item {
            if (archived == null) Box(Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(20.dp))
            } else EmptyContent("暂无日志")
        }
        groupedRows(logs, key = { it.id }) { entry -> RuntimeLogRow(entry) }
        if ((archived?.size ?: 0) >= count) item { TextButton(onClick = { count += 600 }, modifier = Modifier.fillMaxWidth()) { Text("加载更早的日志") } }
    }
}

@Composable
private fun RuntimeLogRow(entry: RuntimeLog) {
    val colors = MaterialTheme.colorScheme
    val levelTone = when (entry.level) {
        LogLevel.DEBUG -> colors.onSurfaceVariant
        LogLevel.INFO -> colors.primary
        LogLevel.WARN -> pendingAccountColor()
        LogLevel.ERROR -> colors.error
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            val style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")
            Text(displayLogTime(entry.timestamp), style = style, color = colors.onSurfaceVariant)
            Text(entry.level.name, style = style, fontWeight = FontWeight.Bold, color = levelTone)
            if (entry.category.isNotBlank()) SecondaryTag(entry.category, Modifier.weight(1f, fill = false))
        }
        SelectionContainer {
            Text(entry.message, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}

private fun RuntimeLog.dumpLine(): String = "[$timestamp] [$level] [$category] $message"

private enum class CaptureSide(val label: String) { REQUEST("请求"), UPSTREAM("上游响应"), CLIENT("返回客户端") }
private enum class CaptureFormat(val label: String) { MERGED("合并结果"), FRAGMENTS("流式分片"), RAW("原始报文") }
private const val captureTruncationNotice = "[内容过长，已截断]"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CaptureScreen(runtime: BridgeRuntime, nav: BridgeNavigation, id: String) {
    val context = LocalContext.current
    val resolver = context.applicationContext.contentResolver
    val toast = LocalToast.current
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val pending = nav.captureExport?.takeIf { it.captureId == id }
        if (pending != null) nav.captureExport = null
        if (uri != null && pending != null) runtime.scope.perform(runtime) {
            fun destination() = resolver.openOutputStream(uri)?.bufferedWriter() ?: error("无法保存文件。")
            if (pending.wireIndex != null) {
                check(runtime.captures.exportWireRequest(id, pending.wireIndex, ::destination)) { "找不到已保存的上游请求。" }
            } else if (pending.readClientRequest) {
                check(runtime.captures.exportClientRequest(id, pending.content, pending.requestLine, ::destination)) { "找不到已保存的请求。" }
            } else {
                withContext(Dispatchers.IO) { destination().use { it.write(pending.content) } }
            }
            toast("已保存文件")
        }
    }
    var loading by remember(id) { mutableStateOf(true) }
    val capture by produceState<CapturePreview?>(null, id) {
        value = runtime.captures.preview(id)
        loading = false
    }
    val entry = capture?.traffic
    if (entry == null) {
        if (loading) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else EmptyContent("找不到已保存的请求与响应")
        return
    }
    var side by rememberSaveable { mutableStateOf(CaptureSide.REQUEST) }
    var preferred by rememberSaveable(side) { mutableStateOf(if (side == CaptureSide.CLIENT) CaptureFormat.MERGED else CaptureFormat.RAW) }
    var prefersWire by rememberSaveable { mutableStateOf(false) }
    var preferredRound by rememberSaveable { mutableIntStateOf(entry.upstreamRounds.firstOrNull()?.number ?: 1) }
    val wireRounds = remember(entry) { entry.upstreamRounds.filter { it.wireBody.isNotBlank() } }
    val responseRounds = remember(entry) { entry.upstreamRounds.filter { it.rawResponse.isNotBlank() } }
    val hasWire = entry.upstreamWireBody.isNotBlank() || wireRounds.isNotEmpty()
    val showWire = prefersWire && hasWire
    val clientRequest = side == CaptureSide.REQUEST && !showWire
    val rounds = when (side) {
        CaptureSide.REQUEST -> if (showWire) wireRounds else emptyList()
        CaptureSide.UPSTREAM -> responseRounds
        CaptureSide.CLIENT -> emptyList()
    }
    val round = rounds.firstOrNull { it.number == preferredRound } ?: rounds.firstOrNull()
    val wireIndex = if (side == CaptureSide.REQUEST && showWire) {
        round?.let { entry.upstreamRounds.indexOf(it) } ?: -1
    } else null
    val requestTruncated = (clientRequest && capture?.clientRequestTruncated == true) ||
        (wireIndex != null && capture?.truncatedWireIndices?.contains(wireIndex) == true)
    val requestLine = remember(entry.summary.method, entry.summary.clientPath) {
        listOf(entry.summary.method, entry.summary.clientPath).filter(String::isNotBlank).joinToString(" ")
    }
    val preview = remember(entry, side, showWire, round, requestLine) {
        when (side) {
            CaptureSide.REQUEST -> if (showWire) round?.wireBody ?: entry.upstreamWireBody
                else buildList {
                    if (requestLine.isNotEmpty()) add(requestLine)
                    if (entry.clientRequestHeaders.isNotBlank()) add("--- 请求头 ---\n${entry.clientRequestHeaders}")
                    if (entry.clientRequestBody.isNotBlank()) add("--- 请求体 ---\n${entry.clientRequestBody}")
                }.joinToString("\n\n")
            CaptureSide.UPSTREAM -> round?.rawResponse ?: entry.upstreamRawResponse
            CaptureSide.CLIENT -> entry.clientRawResponse
        }
    }
    val merged = when (side) { CaptureSide.REQUEST -> ""; CaptureSide.UPSTREAM -> entry.upstreamMergedResponse; CaptureSide.CLIENT -> entry.clientMergedResponse }
    val chunks = when (side) { CaptureSide.REQUEST -> emptyList(); CaptureSide.UPSTREAM -> entry.upstreamChunks; CaptureSide.CLIENT -> entry.clientChunks }
    val fragments = remember(chunks) { chunks.filter { it.isNotBlank() && it.trim() != captureTruncationNotice } }
    val fragmentLimitReached = remember(chunks) { chunks.any { it.trim() == captureTruncationNotice } }
    val fragmentsTruncated = remember(fragments, fragmentLimitReached) {
        fragmentLimitReached || fragments.any { it.trimEnd().endsWith(captureTruncationNotice) }
    }
    val modes = remember(preview, merged, fragments, fragmentLimitReached, entry.summary.stream) {
        buildList {
            if (merged.isNotBlank() && merged.trim() != preview.trim()) add(CaptureFormat.MERGED)
            if (fragments.size > 1 || fragmentLimitReached || entry.summary.stream && fragments.singleOrNull()?.trim()?.let { it != preview.trim() } == true) {
                add(CaptureFormat.FRAGMENTS)
            }
            if (preview.isNotBlank()) add(CaptureFormat.RAW)
            if (isEmpty() && fragments.isNotEmpty()) add(CaptureFormat.FRAGMENTS)
        }
    }
    val format = preferred.takeIf { it in modes } ?: CaptureFormat.RAW.takeIf { it in modes } ?: modes.firstOrNull()
    val text = when (format) {
        CaptureFormat.MERGED -> merged
        CaptureFormat.RAW -> preview
        else -> ""
    }
    fun exportText(): String = if (format == CaptureFormat.FRAGMENTS) buildString {
        fragments.forEachIndexed { index, fragment ->
            if (index > 0) append("\n\n")
            append("# 分片 ${index + 1}\n")
            append(fragment)
        }
        if (fragmentLimitReached) {
            if (isNotEmpty()) append("\n\n")
            append(captureTruncationNotice)
        }
    } else text
    val copySize = if (format == CaptureFormat.FRAGMENTS) remember(fragments, fragmentLimitReached) {
        fragments.withIndex().sumOf { (index, fragment) -> fragment.length + "# 分片 ${index + 1}\n".length + 2 } +
            if (fragmentLimitReached) captureTruncationNotice.length + 2 else 0
    } else text.length
    fun copyCapture(label: String, value: String, message: String) {
        runCatching { copyText(context, label, value, sensitive = true) }.onSuccess { toast(message) }.onFailure(runtime::report)
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        CaptureHeader(entry.summary) { invocation -> nav.open(Page.Invocation(invocation)) }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            CaptureSide.entries.forEachIndexed { index, part ->
                SegmentedButton(side == part, { side = part }, SegmentedButtonDefaults.itemShape(index, CaptureSide.entries.size)) { Text(part.label) }
            }
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                if (side == CaptureSide.REQUEST && hasWire) {
                    ChoiceSetting("请求来源", showWire, listOf(false, true), { if (it) "发往上游" else "客户端请求" }) { prefersWire = it }
                }
                if (round != null && format == CaptureFormat.RAW && rounds.size > 1) {
                    ChoiceSetting("上游轮次", round.number, rounds.map { it.number }, { "第 $it 轮" }) { preferredRound = it }
                }
                if (modes.size > 1) FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    modes.forEach { mode -> FilterChip(format == mode, { preferred = mode }, {
                        Text(if (mode == CaptureFormat.FRAGMENTS && fragments.isNotEmpty()) "${mode.label} (${fragments.size})" else mode.label)
                    }) }
                }
            }
            if (text.isEmpty() && format != CaptureFormat.FRAGMENTS) item { EmptyContent("没有保存该部分的数据") }
            else {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (!requestTruncated && copySize <= clipboardCharacterLimit) TextButton(onClick = {
                            copyCapture("请求与响应", exportText(), "已复制")
                        }) { Text(if (format == CaptureFormat.FRAGMENTS) "复制全部分片" else "复制") }
                        TextButton(enabled = nav.captureExport == null, onClick = {
                            nav.captureExport = if (clientRequest) CaptureExport(
                                id,
                                entry.clientRequestHeaders,
                                readClientRequest = true,
                                requestLine = requestLine,
                            ) else if (wireIndex != null) {
                                CaptureExport(id, "", wireIndex = wireIndex)
                            } else CaptureExport(id, exportText())
                            runCatching { export.launch("gggateway-capture-${entry.summary.id.take(8)}.txt") }.onFailure {
                                nav.captureExport = null
                                runtime.report(it)
                            }
                        }) { Text("存为文件") }
                    }
                }
                if (format == CaptureFormat.FRAGMENTS) {
                    itemsIndexed(fragments) { index, fragment ->
                        val label = "分片 ${index + 1}"
                        GatewayCard {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(label, style = MaterialTheme.typography.titleSmall)
                                IconButton(onClick = { copyCapture(label, fragment, "已复制$label") }) { Icon(BridgeIcons.Copy, "复制$label") }
                            }
                            CaptureCode(fragment)
                        }
                    }
                    if (fragmentsTruncated) item {
                        Text("部分分片已截断", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else item { GatewayCard { CaptureCode(text, requestTruncated) } }
            }
        }
    }
}

@Composable
private fun CompactJumpTonalButton(
    text: String,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(34.dp),
        shape = RoundedCornerShape(9.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = colors.primaryContainer,
            contentColor = colors.primary,
        ),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun CaptureHeader(summary: CaptureSummary, openInvocation: (String) -> Unit) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            CaptureStatusTag(summary.httpStatus, showsProtocol = true)
            Text(summary.protocolKind, Modifier.weight(1f), style = style, color = secondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(duration(summary.durationMs), style = style, color = secondary)
            Text(memory(summary.byteSize), style = style, color = secondary)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(displayFullDateTime(summary.createdAt), style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = secondary)
            if (summary.accountLabel.isNotBlank()) {
                Text(
                    summary.accountLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        summary.invocationId?.let { id ->
            CompactJumpTonalButton(
                text = "查看对应调用",
                icon = Icons.AutoMirrored.Outlined.List,
                onClick = { openInvocation(id) },
            )
        }
    }
}

private val codeTokens = Regex(""""(?:[^"\\]|\\.)*"\s*(?=:)|"(?:[^"\\]|\\.)*"|\b(?:true|false|null)\b|(?<![\w])-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?""")
private val captureMarkerTokens = Regex("""(?m)^(?:--- [^\n]+ ---|(?:data|event|id|retry):|:[^\n]*)$|(?m)^(?:data|event|id|retry):""")

@Composable
private fun CaptureCode(text: String, previewLimited: Boolean = false) {
    val key = captureSyntaxKeyColor()
    val string = captureSyntaxStringColor()
    val scalar = captureSyntaxScalarColor()
    val marker = MaterialTheme.colorScheme.onSurfaceVariant
    val sample = remember(text) {
        val prefix = text.take(24_000)
        if (prefix.lastOrNull()?.isHighSurrogate() == true) prefix.dropLast(1) else prefix
    }
    val highlighted by produceState(AnnotatedString(sample), sample, key, string, scalar, marker) {
        value = withContext(Dispatchers.Default) {
            AnnotatedString.Builder(sample).apply {
                for (token in codeTokens.findAll(sample)) {
                    val isKey = sample.getOrNull(token.range.last + 1) == ':'
                    val color = if (isKey) key else if (token.value.startsWith('"')) string else scalar
                    addStyle(SpanStyle(color = color), token.range.first, token.range.last + 1)
                }
                for (token in captureMarkerTokens.findAll(sample)) {
                    addStyle(SpanStyle(color = marker), token.range.first, token.range.last + 1)
                }
            }.toAnnotatedString()
        }
    }
    if (previewLimited || sample.length < text.length) Text("仅显示预览，可将已保存的数据导出为文件。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SelectionContainer { Text(highlighted, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
}
