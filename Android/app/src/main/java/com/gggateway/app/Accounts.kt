package com.gggateway.app

import android.content.ClipboardManager
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gggateway.gateway.Account
import com.gggateway.gateway.DiagnosticRedaction
import com.gggateway.gateway.Cooldown
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.GatewayPreferences
import com.gggateway.gateway.InvocationCounts
import com.gggateway.gateway.QuotaDay
import com.gggateway.gateway.RoutingStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.abs

@Composable
internal fun AccountToolbar(nav: BridgeNavigation, count: Int) {
    if (nav.accountSegment == AccountSegment.MODELS && !nav.sorting) {
        TextButton(onClick = { nav.open(Page.QuotaSettings) }) { Text("配额上限") }
    } else if (nav.sorting) {
        TextButton(onClick = { nav.sorting = false }) { Text("完成") }
    } else {
        if (count > 1) TextButton(onClick = { nav.sorting = true }) { Text("排序") }
        if (count > 0) IconButton(onClick = { nav.showEmail = !nav.showEmail }) {
            Icon(if (nav.showEmail) BridgeIcons.Visible else BridgeIcons.Hidden,
                if (nav.showEmail) "隐藏所有邮箱" else "显示所有邮箱",
                tint = MaterialTheme.colorScheme.primary)
        }
        IconButton(onClick = { nav.open(Page.Add) }) {
            Icon(Icons.Outlined.Add, "添加账号", tint = MaterialTheme.colorScheme.primary)
        }
    }
}

private enum class AccountAction(val label: String) { RENAME("重命名"), DELETE("删除账号") }

private val Account.loginActionTitle: String get() = if (signedIn || loginRequired) "重新登录" else "网页登录"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountsScreen(
    runtime: BridgeRuntime, nav: BridgeNavigation, phase: GatewayPhase, preferences: GatewayPreferences,
    unsupportedAccountIds: Set<String>, catalogAccounts: List<Account>,
) {
    val scope = rememberCoroutineScope()
    val accounts = preferences.accounts
    val quota = quotaTime()
    val today = history(runtime, QuotaDay.start(quota).toEpochMilli())
    val byAccount = remember(today) { today.groupBy { it.accountId }.mapValues { InvocationCounts.calculate(it.value) } }
    val pageStates by runtime.signers.pageStatuses.collectAsStateWithLifecycle()
    val refreshing by runtime.refreshing.collectAsStateWithLifecycle()
    val webView by runtime.signers.webViewSupport.collectAsStateWithLifecycle()
    val running = phase == GatewayPhase.RUNNING
    val signerStatuses = if (running) pageStates else emptyMap()
    if (nav.sorting) {
        AccountOrder(runtime, accounts, unsupportedAccountIds, signerStatuses)
        return
    }
    Column(Modifier.fillMaxSize()) {
        SingleChoiceSegmentedButtonRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 2.dp, bottom = 6.dp),
        ) {
            AccountSegment.entries.forEachIndexed { idx, seg ->
                SegmentedButton(
                    selected = nav.accountSegment == seg,
                    onClick = { nav.accountSegment = seg },
                    shape = SegmentedButtonDefaults.itemShape(idx, AccountSegment.entries.size),
                ) {
                    Text(seg.label)
                }
            }
        }
        if (nav.accountSegment == AccountSegment.MODELS) {
            ModelQuotaListContent(
                runtime = runtime,
                nav = nav,
                accounts = accounts,
                catalogAccounts = catalogAccounts,
                unsupportedAccountIds = unsupportedAccountIds,
            )
            return@Column
        }
        val deadlines = remember(accounts) { accounts.flatMap { account -> account.cooldowns.values.map { it.until } } }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                val now = deadlineClock(deadlines)
                GatewayCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(number(preferences.availableAccountCount(now, unsupportedAccountIds)),
                                style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.Bold)
                            Text("/ ${number(accounts.size)} 可参与调度", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Column(
                            Modifier.clip(MaterialTheme.shapes.small)
                                .clickable(onClickLabel = "查看全部账号模型额度") { nav.openQuotas(null) }
                                .heightIn(min = 48.dp).padding(horizontal = 4.dp),
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                        ) {
                            val tone = MaterialTheme.colorScheme.primary
                            Text(number(today.size), style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                                color = tone, fontWeight = FontWeight.Bold)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("查看全池额度", style = MaterialTheme.typography.labelMedium, color = tone, fontWeight = FontWeight.SemiBold)
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(15.dp), tint = tone)
                            }
                        }
                    }
                    if (accounts.isNotEmpty()) PoolHealth(accounts, now, unsupportedAccountIds, pageStatuses = signerStatuses)
                    HorizontalDivider()
                    QuotaDayCaption(quota, showsCountdown = true)
                }
            }
            item { SectionTitle("调度方式") }
            item {
                GatewayCard {
                    FunctionChoices(
                        RoutingStrategy.entries, preferences.config.routing, title = { it.label }, horizontal = true,
                        icon = { if (it == RoutingStrategy.STICKY) BridgeIcons.Priority else Icons.Outlined.Refresh },
                    ) { strategy ->
                        scope.perform(runtime) { runtime.saveConfig { it.copy(routing = strategy) } }
                    }
                    Text(if (preferences.config.routing == RoutingStrategy.STICKY) "优先使用顺位最靠前的可用账号，失败或冷却时自动切换。"
                        else "按可用账号的顺位依次轮换。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            item { SectionTitle("账号") }
            if (accounts.isEmpty()) item {
                GatewayCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Outlined.Person, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                        Text("暂无账号", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "添加 Google 账号后即可开始使用，支持网页登录或导入 Cookie。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Button(onClick = { nav.open(Page.Add) }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Outlined.Add, null, modifier = Modifier.size(18.dp))
                            Text(" 添加账号")
                        }
                    }
                }
            }
            itemsIndexed(accounts, key = { _, account -> account.id }) { index, account ->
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

@Composable
private fun AccountCard(runtime: BridgeRuntime, nav: BridgeNavigation, account: Account, index: Int, running: Boolean,
    regionPaused: Boolean, refreshing: Boolean, pageStatus: String?, calls: InvocationCounts?,
    storageUnavailable: Boolean, loginIssue: String?, canDisplay: Boolean) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toast = LocalToast.current
    var emailMenu by remember { mutableStateOf(false) }
    val now = deadlineClock(remember(account.cooldowns) { account.cooldowns.values.map { it.until } })
    val globalCooldown = account.cooldown("", now)
    val status = accountDisplayStatus(account, now, storageUnavailable, pageStatus)
    val secondaryStatus = secondaryAccountStatus(status, pageStatus)
    val statusTone = status.tone()
    val colors = MaterialTheme.colorScheme
    val verification = account.verification
    val signedIn = account.signedIn && !account.loginRequired && !storageUnavailable
    val clearsCooldownOnCard = signedIn && account.verification == null && globalCooldown != null
    GatewayCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AccountIdentity(account, index + 1, status, Modifier.weight(1f))
            Switch(checked = account.enabled, onCheckedChange = { value ->
                scope.perform(runtime) { runtime.state.updateAccount(account.id) { it.copy(enabled = value) } }
            })
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (status == AccountDisplayStatus.COOLDOWN && globalCooldown != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(6.dp).background(statusTone, CircleShape))
                    CountdownText(globalCooldown.until, MaterialTheme.typography.labelMedium, "冷却 ", color = statusTone)
                }
            } else {
                DotStatusText(status.title, statusTone)
            }
            Spacer(Modifier.weight(1f))
            if (secondaryStatus != null) {
                Text(
                    secondaryStatus,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box {
            val address = account.email.trim()
            Surface(shape = RoundedCornerShape(8.dp), color = colors.surfaceContainerLowest, contentColor = colors.onSurfaceVariant) {
                Row(Modifier.fillMaxWidth().combinedClickable(enabled = address.isNotEmpty(), onClick = { nav.showEmail = !nav.showEmail },
                    onLongClick = { emailMenu = true }, onLongClickLabel = "复制邮箱").padding(9.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Email, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (address.isEmpty()) {
                        Text(if (account.signedIn) "邮箱待同步" else "尚未登录 Google 账号", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    } else {
                        val visible = if (nav.showEmail) address else account.maskedEmail
                        val sizing = if (nav.showEmail) account.maskedEmail else address
                        Box(Modifier.weight(1f)) {
                            Text(sizing, Modifier.alpha(0f).clearAndSetSemantics {}, fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall)
                            Text(visible, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        }
                        Icon(if (nav.showEmail) BridgeIcons.Visible else BridgeIcons.Hidden, null, Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            DropdownMenu(expanded = emailMenu, onDismissRequest = { emailMenu = false }) {
                DropdownMenuItem(text = { Text("复制邮箱") }, onClick = {
                    emailMenu = false; copyText(context, "Google 邮箱", address, sensitive = true); toast("已复制邮箱")
                })
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier.weight(1f).heightIn(min = 34.dp),
                shape = RoundedCornerShape(9.dp),
                color = colors.surfaceContainerLowest,
                contentColor = colors.onSurface,
                onClick = { nav.calls(account.id) },
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
                    Text("本周期调用", style = style, color = colors.onSurfaceVariant)
                    Spacer(Modifier.weight(1f))
                    Text("${number(calls?.total ?: 0)} 次", style = style, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(14.dp), tint = colors.outline)
                }
            }
            Surface(
                modifier = Modifier.heightIn(min = 34.dp),
                shape = RoundedCornerShape(9.dp),
                color = colors.primaryContainer,
                contentColor = colors.primary,
                onClick = { nav.openQuotas(account.id) },
            ) {
                Row(
                    Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("模型额度", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(14.dp))
                }
            }
        }
        if (storageUnavailable && account.signedIn || account.loginRequired) {
            val reason = if (storageUnavailable && account.signedIn) "当前系统 WebView 无法读取此账号的登录状态" else "认证失败"
            val recovery = if (loginIssue == null) "请重新登录或导入 Cookie。" else "请重新导入 Cookie。"
            AccountNotice("$reason，$recovery", pendingAccountColor())
        } else if (verification != null) {
            AccountNotice(
                "$verification\n完成 Google 账号验证后点击「已验证，恢复使用」即可。",
                pendingAccountColor(),
            )
        } else if (globalCooldown != null && globalCooldown.reason.isNotBlank()) {
            AccountNotice(globalCooldown.reason, colors.error)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                !signedIn -> AccountCredentialButtons(runtime, nav, account, loginIssue == null)
                account.verification != null -> {
                    if (canDisplay) {
                        AccountActionButton("查看网页", BridgeIcons.Browser, enabled = running, tone = pendingAccountColor()) {
                            nav.open(Page.Web(account.id))
                        }
                    }
                    AccountActionButton("已验证，恢复使用", Icons.Outlined.CheckCircle) {
                        scope.perform(runtime) { runtime.state.updateAccount(account.id, account.revision) { it.copy(verification = null) } }
                    }
                }
                else -> {
                    AccountActionButton(if (refreshing) "刷新中" else "刷新", Icons.Outlined.Refresh,
                        enabled = running && !regionPaused && !refreshing) {
                        scope.perform(runtime) { runtime.refresh(account) }
                    }
                    if (clearsCooldownOnCard) {
                        AccountActionButton("清除冷却", Icons.Outlined.Delete, tone = colors.error) {
                            scope.perform(runtime) { clearCooldowns(runtime, account) }
                        }
                    } else if (canDisplay) {
                        AccountActionButton("查看网页", BridgeIcons.Browser, enabled = running) {
                            nav.open(Page.Web(account.id))
                        }
                    }
                }
            }
            AccountActionsMenu(runtime, nav, account, running, credentialActionsOnCard = !signedIn)
        }
    }
}

@Composable
private fun AccountNotice(text: String, tone: Color) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp), color = tone.copy(alpha = 0.09f),
        border = BorderStroke(1.dp, tone.copy(alpha = 0.17f))) {
        SelectionContainer(Modifier.padding(8.dp)) {
            Text(text, style = MaterialTheme.typography.bodySmall, color = tone)
        }
    }
}

@Composable
private fun RowScope.AccountActionButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    tone: Color = MaterialTheme.colorScheme.primary,
    perform: () -> Unit,
) {
    FilledTonalButton(
        onClick = perform,
        enabled = enabled,
        modifier = Modifier.weight(1f),
        shape = RoundedCornerShape(9.dp),
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = tone.copy(alpha = 0.11f), contentColor = tone),
        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 6.dp),
    ) {
        Icon(icon, null, Modifier.size(15.dp))
        Text(label, Modifier.padding(start = 5.dp), style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun RowScope.AccountCredentialButtons(runtime: BridgeRuntime, nav: BridgeNavigation, account: Account, loginAllowed: Boolean) {
    if (loginAllowed) {
        AccountActionButton(account.loginActionTitle, BridgeIcons.Globe) {
            nav.openLogin(account, runtime.signers.requiresReloginConfirmation(account))
        }
    }
    AccountActionButton("导入 Cookie", BridgeIcons.Import, tone = MaterialTheme.colorScheme.onSurfaceVariant) {
        nav.open(Page.Import(account.id, account.label))
    }
}

@Composable
internal fun AccountActionsMenu(runtime: BridgeRuntime, nav: BridgeNavigation, account: Account, running: Boolean,
    refreshing: Boolean = false, includePrimaryActions: Boolean = false, credentialActionsOnCard: Boolean = false,
    trigger: (@Composable (open: () -> Unit) -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    var menu by remember(account.id) { mutableStateOf(false) }
    var action by rememberSaveable(account.id) { mutableStateOf<AccountAction?>(null) }
    val open = { menu = true }
    Box {
        if (trigger != null) trigger(open)
        else FilledTonalIconButton(
            onClick = open,
            modifier = Modifier.size(width = 42.dp, height = 38.dp),
            shape = RoundedCornerShape(9.dp),
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        ) { Icon(Icons.Outlined.MoreVert, "账号操作", Modifier.size(19.dp)) }
        if (menu) {
            val now = System.currentTimeMillis()
            val regionPaused = runtime.state.snapshot.regionPause != null
            val globalCooldown = account.cooldown("", now)
            val modelCooldowns = account.cooldowns.any { (model, cooldown) -> model.isNotBlank() && cooldown.until > now }
            val signedIn = account.signedIn && !account.loginRequired && runtime.signers.supportsAccount(account)
            val showWeb = includePrimaryActions || !signedIn || globalCooldown != null && account.verification == null
            val clearsCooldownOnCard = signedIn && account.verification == null && globalCooldown != null
            fun closeThen(perform: () -> Unit) { menu = false; perform() }
            DropdownMenu(expanded = true, onDismissRequest = { menu = false }) {
                if (includePrimaryActions) {
                    DropdownMenuItem(text = { Text("查看本周期调用") }, onClick = { closeThen { nav.calls(account.id) } })
                    DropdownMenuItem(text = { Text("查看模型额度") }, onClick = { closeThen { nav.openQuotas(account.id) } })
                    if (signedIn) DropdownMenuItem(text = { Text(if (refreshing) "刷新中" else "刷新") },
                        enabled = running && !regionPaused && !refreshing,
                        onClick = { closeThen { scope.perform(runtime) { runtime.refresh(account) } } })
                }
                if (includePrimaryActions || signedIn && !credentialActionsOnCard) {
                    if (runtime.signers.loginIssue(account.id) == null) DropdownMenuItem(text = { Text(account.loginActionTitle) },
                        onClick = { closeThen { nav.openLogin(account, runtime.signers.requiresReloginConfirmation(account)) } })
                    DropdownMenuItem(text = { Text(if (signedIn) "重新导入 Cookie" else "导入 Cookie") },
                        onClick = { closeThen { nav.open(Page.Import(account.id, account.label)) } })
                }
                if (showWeb && runtime.signers.canDisplay(account)) DropdownMenuItem(text = { Text("查看网页") }, enabled = running,
                    onClick = { closeThen { nav.open(Page.Web(account.id)) } })
                DropdownMenuItem(text = { Text("重命名") }, onClick = { closeThen { action = AccountAction.RENAME } })
                if (runtime.state.snapshot.accounts.indexOfFirst { it.id == account.id } > 0) {
                    DropdownMenuItem(text = { Text("移到首位") }, onClick = { closeThen { scope.perform(runtime) { runtime.state.reorder(account.id, 0) } } })
                }
                if (includePrimaryActions) {
                    DropdownMenuItem(text = { Text(if (account.enabled) "停用账号" else "启用账号") }, onClick = {
                        closeThen { scope.perform(runtime) { runtime.state.updateAccount(account.id) { it.copy(enabled = !it.enabled) } } }
                    })
                }
                if ((globalCooldown != null || modelCooldowns) && (includePrimaryActions || !clearsCooldownOnCard)) {
                    DropdownMenuItem(text = { Text("清除冷却") }, onClick = { closeThen { scope.perform(runtime) { clearCooldowns(runtime, account) } } })
                }
                if (account.verification != null && (includePrimaryActions || !signedIn)) {
                    DropdownMenuItem(text = { Text("已验证，恢复使用") }, onClick = {
                        closeThen { scope.perform(runtime) { runtime.state.updateAccount(account.id, account.revision) { it.copy(verification = null) } } }
                    })
                }
                DropdownMenuItem(text = { Text("删除账号", color = MaterialTheme.colorScheme.error) }, onClick = { closeThen { action = AccountAction.DELETE } })
            }
        }
    }
    action?.let { selected ->
        var label by rememberSaveable(account.id, selected) { mutableStateOf(account.label) }
        var cookiePasteWarning by rememberSaveable(account.id, selected) { mutableStateOf(false) }
        val cleanLabel = DiagnosticRedaction.sanitizeAccountLabel(label)
        val labelLooksLikeCookie = cookiePasteWarning || DiagnosticRedaction.looksLikeCookie(label)
        AlertDialog(onDismissRequest = { action = null }, title = { Text(selected.label) }, text = {
            when (selected) {
                AccountAction.RENAME -> OutlinedTextField(
                    value = label,
                    onValueChange = { next ->
                        if (DiagnosticRedaction.looksLikeCookie(next)) {
                            cookiePasteWarning = true
                        } else {
                            cookiePasteWarning = false
                            label = next.replace(Regex("[\r\n]+"), " ").take(80)
                        }
                    },
                    label = { Text("账号名称") },
                    isError = labelLooksLikeCookie,
                    supportingText = if (labelLooksLikeCookie) ({ Text("这里填写账号名称，请不要粘贴 Cookie。") }) else null,
                    singleLine = true,
                )
                AccountAction.DELETE -> Text("删除「${account.label}」并清除其本地登录状态和网页数据？")
            }
        }, dismissButton = { TextButton(onClick = { action = null }) { Text("取消") } }, confirmButton = {
            TextButton(enabled = selected != AccountAction.RENAME || (cleanLabel.isNotEmpty() && !DiagnosticRedaction.looksLikeCookie(label)), onClick = {
                action = null
                runtime.scope.perform(runtime) {
                    when (selected) {
                        AccountAction.RENAME -> runtime.state.updateAccount(account.id) { it.copy(label = cleanLabel) }
                        AccountAction.DELETE -> runtime.signers.delete(account)
                    }
                }
            }) { Text(if (selected == AccountAction.RENAME) "保存" else selected.label) }
        })
    }
}

private suspend fun clearCooldowns(runtime: BridgeRuntime, account: Account) {
    val clearedAt = System.currentTimeMillis()
    runtime.state.updateAccount(account.id, account.revision) {
        it.copy(cooldowns = emptyMap(), cooldownClearedAt = clearedAt)
    }
}

@Composable
private fun AccountOrder(
    runtime: BridgeRuntime,
    accounts: List<Account>,
    unsupportedAccountIds: Set<String>,
    pageStatuses: Map<String, String>,
) {
    val list = rememberLazyListState()
    val accountIndexes = remember(accounts) { accounts.mapIndexed { index, account -> account.id to index }.toMap() }
    val deadlines = remember(accounts) { accounts.flatMap { account -> account.cooldowns.values.map { it.until } } }
    val now = deadlineClock(deadlines)
    var dragged by remember { mutableStateOf<String?>(null) }
    var offset by remember { mutableFloatStateOf(0f) }
    LazyColumn(state = list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { SectionTitle("调度顺位") }
        itemsIndexed(accounts, key = { _, account -> account.id }) { index, account ->
            val dragging = dragged == account.id
            val status = accountDisplayStatus(account, now, account.id in unsupportedAccountIds, pageStatuses[account.id])
            val tone = status.tone()
            val position = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)
                .then(if (dragging) Modifier.zIndex(1f).graphicsLayer { translationY = offset } else Modifier)
            GatewayCard(position) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp).semantics(mergeDescendants = true) {
                        customActions = buildList {
                            if (index > 0) add(CustomAccessibilityAction("上移") {
                                runtime.scope.perform(runtime) { runtime.state.reorder(account.id, index - 1) }
                                true
                            })
                            if (index < accounts.lastIndex) add(CustomAccessibilityAction("下移") {
                                runtime.scope.perform(runtime) { runtime.state.reorder(account.id, index + 1) }
                                true
                            })
                        }
                    },
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AccountIdentity(account, index + 1, status, Modifier.weight(1f))
                    DotStatusText(status.title, tone)
                    val currentIndex by rememberUpdatedState(index)
                    val currentIndexes by rememberUpdatedState(accountIndexes)
                    Box(Modifier.size(44.dp).pointerInput(account.id) {
                        detectVerticalDragGestures(onDragStart = {
                            dragged = account.id
                            offset = 0f
                        }, onDragCancel = {
                            if (dragged == account.id) dragged = null
                        }, onDragEnd = {
                            if (dragged == account.id) {
                                val rows = list.layoutInfo.visibleItemsInfo
                                val row = rows.firstOrNull { it.key == account.id }
                                val center = row?.let { it.offset + it.size / 2f + offset }
                                val nearest = center?.let { y ->
                                    rows.asSequence().filter { candidate ->
                                        (candidate.key as? String)?.let(currentIndexes::containsKey) == true
                                    }
                                        .minByOrNull { abs(it.offset + it.size / 2f - y) }
                                }
                                val destination = (nearest?.key as? String)?.let(currentIndexes::get)
                                dragged = null
                                if (destination != null && destination != currentIndex) {
                                    runtime.scope.perform(runtime) { runtime.state.reorder(account.id, destination) }
                                }
                            }
                        }) { change, drag ->
                            change.consume()
                            if (dragged == account.id) offset += drag
                        }
                    }, contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.Menu, "拖动排序", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item {
            Text("拖动右侧手柄调整顺位，松手后立即生效。", Modifier.padding(horizontal = 2.dp, vertical = 5.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun AddAccountScreen(runtime: BridgeRuntime, nav: BridgeNavigation, count: Int) {
    var label by rememberSaveable { mutableStateOf("") }
    var cookiePasteWarning by rememberSaveable { mutableStateOf(false) }
    val defaultLabel = "账号 ${count + 1}"
    val labelLooksLikeCookie = cookiePasteWarning || DiagnosticRedaction.looksLikeCookie(label)
    val accountLabel = DiagnosticRedaction.sanitizeAccountLabel(label)
        .takeUnless { it.isEmpty() || DiagnosticRedaction.looksLikeCookie(it) } ?: defaultLabel
    val webView by runtime.signers.webViewSupport.collectAsStateWithLifecycle()
    val loginIssue = runtime.signers.loginIssue(null, webView)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = label,
            onValueChange = { next ->
                if (DiagnosticRedaction.looksLikeCookie(next)) {
                    cookiePasteWarning = true
                    if (DiagnosticRedaction.looksLikeCookie(label)) label = ""
                } else {
                    cookiePasteWarning = false
                    label = next.replace(Regex("[\r\n]+"), " ").take(80)
                }
            },
            label = { Text("账号名称（可选）") },
            placeholder = { Text(defaultLabel) },
            isError = labelLooksLikeCookie,
            supportingText = if (labelLooksLikeCookie) ({ Text("检测到粘贴了 Cookie，请点下方「导入 Cookie」粘贴。") }) else null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        GatewayCard {
            Button(onClick = { nav.open(Page.Login(null, accountLabel)) }, enabled = loginIssue == null,
                modifier = Modifier.fillMaxWidth()) {
                Icon(BridgeIcons.Globe, null, Modifier.size(16.dp))
                Text("网页登录", Modifier.padding(start = 6.dp))
            }
            loginIssue?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            FilledTonalButton(onClick = { nav.open(Page.Import(null, accountLabel)) }, modifier = Modifier.fillMaxWidth()) {
                Icon(BridgeIcons.Import, null, Modifier.size(16.dp))
                Text("导入 Cookie", Modifier.padding(start = 6.dp))
            }
        }
    }
}

@Composable
internal fun CookieScreen(runtime: BridgeRuntime, nav: BridgeNavigation, page: Page.Import) {
    val initialIndex = remember(page.accountId) { page.accountId?.let(runtime.state::account)?.authUser ?: 0 }
    var authUser by rememberSaveable(page.accountId) { mutableStateOf(initialIndex.toString()) }
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resolver = context.applicationContext.contentResolver
    val toast = LocalToast.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    val cookieFileLimit = 2 * 1024 * 1024
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runtime.scope.perform(runtime) {
            val input = withContext(Dispatchers.IO) {
                resolver.openInputStream(uri)?.use { stream ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        require(read <= cookieFileLimit - output.size()) { "Cookie 文件过大。" }
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray().decodeToString()
                } ?: error("无法读取 Cookie 文件。")
            }
            if (nav.page === page && !nav.pageBusy) nav.cookieDraft = input
        }
    }
    Column(Modifier.fillMaxSize().imePadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(value = nav.cookieDraft, onValueChange = { nav.cookieDraft = it }, enabled = !nav.pageBusy,
                modifier = Modifier.fillMaxWidth(), minLines = 8, maxLines = 12,
                label = { Text("Cookie 文本或 JSON") }, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            Text("支持浏览器 Cookie JSON（含 Playwright 导出的 cookies 数组）、键值对 JSON、HTTP Cookie 请求头和 Netscape 文件。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = {
                    val pasted = runCatching {
                        clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                    }.getOrNull()
                    when {
                        pasted.isNullOrBlank() -> toast("剪贴板没有可粘贴的文本")
                        pasted.length > cookieFileLimit -> toast("剪贴板中的 Cookie 内容过大")
                        else -> nav.cookieDraft = pasted
                    }
                }, enabled = !nav.pageBusy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text("从剪贴板粘贴")
                }
                FilledTonalButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !nav.pageBusy,
                    modifier = Modifier.weight(1f)) { Text("从文件读取") }
            }
            OutlinedTextField(value = authUser, onValueChange = { authUser = it.filter(Char::isDigit).take(6) }, enabled = !nav.pageBusy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), label = { Text("Google 账号序号（可选）") },
                placeholder = { Text(initialIndex.toString()) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text(if (page.accountId == null) "填写 AI Studio 地址中 /u/ 后的数字，留空使用 0。"
                    else "填写 AI Studio 地址中 /u/ 后的数字，留空沿用当前序号。") })
        }
        Button(onClick = {
            val input = nav.cookieDraft
            val index = authUser.toIntOrNull()
            nav.pageBusy = true
            runtime.scope.perform(runtime) {
                try {
                    runtime.awaitInitialization()
                    val previous = page.accountId?.let { requireNotNull(runtime.state.account(it)) { "找不到这个账号。" } }
                    val id = runtime.signers.importCookies(previous, page.label, input, index ?: previous?.authUser ?: 0)
                    runtime.refreshAfterEdit(id)
                    toast("已导入 Cookie")
                    if (nav.page === page) nav.accountAdded()
                } finally { if (nav.page === page) nav.pageBusy = false }
            }
        }, enabled = nav.cookieDraft.isNotBlank() && !nav.pageBusy, modifier = Modifier.fillMaxWidth()) {
            Text(when {
                nav.pageBusy -> "正在导入"
                page.accountId == null -> "导入并添加"
                phase == GatewayPhase.RUNNING && preferences.regionPause == null -> "导入并刷新"
                else -> "导入"
            })
        }
    }
}

@Composable
internal fun LoginScreen(runtime: BridgeRuntime, nav: BridgeNavigation, page: Page.Login) {
    val toast = LocalToast.current
    val activity = LocalContext.current.activityContext()
    var problem by remember { mutableStateOf<String?>(null) }
    val draft by produceState<AndroidSignerPool.LoginDraft?>(null, page) {
        try {
            runtime.awaitInitialization()
            val previous = page.accountId?.let { requireNotNull(runtime.state.account(it)) { "找不到这个账号。" } }
            value = runtime.signers.beginLogin(page.requestId, previous, page.label,
                requireNotNull(activity) { "网页登录需要打开应用界面。" }, page.confirmedResetRevision) { nav.page === page }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { problem = error.message?.takeIf(String::isNotBlank) ?: "无法打开登录页。" }
    }
    val current = draft
    if (current == null) {
        if (problem == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else EmptyContent(problem.orEmpty())
        return
    }
    val browser = current.page
    val open by browser.isOpen.collectAsStateWithLifecycle()
    val busy by browser.loading.collectAsStateWithLifecycle()
    val error by browser.failure.collectAsStateWithLifecycle()
    val hasLogin by browser.hasLogin.collectAsStateWithLifecycle()
    LifecycleResumeEffect(browser) {
        browser.updateLoginStatus()
        onPauseOrDispose {}
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    WebStatusPill(if (hasLogin) "已检测到 Google 登录态" else "请完成 Google 登录",
                        if (hasLogin) positive() else pendingAccountColor())
                }
                IconButton(onClick = { browser.adjustZoom(false) }, enabled = open) { Icon(BridgeIcons.Minus, "缩小网页") }
                IconButton(onClick = { browser.adjustZoom(true) }, enabled = open) { Icon(Icons.Outlined.Add, "放大网页") }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp)) }
        if (open) WebHost(browser, Modifier.weight(1f).fillMaxWidth())
        Button(onClick = {
            nav.pageBusy = true
            runtime.scope.launch(Dispatchers.Main.immediate) {
                try {
                    val id = runtime.signers.finishLogin(current)
                    runtime.refreshAfterEdit(id)
                    toast("已登录")
                    if (nav.page == page) nav.accountAdded()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { runtime.report(failure) }
                finally { if (nav.page == page) nav.pageBusy = false }
            }
        }, enabled = open && !nav.pageBusy && !busy, modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Text(if (nav.pageBusy) "正在保存" else if (page.accountId == null) "添加账号" else "完成登录")
        }
    }
}

private enum class AccountWebAction { REFRESH, RELOAD }

@Composable
internal fun AccountWebScreen(runtime: BridgeRuntime, nav: BridgeNavigation, route: Page.Web) {
    val scope = rememberCoroutineScope()
    val preferences by runtime.state.state.collectAsStateWithLifecycle()
    val regionPaused = preferences.regionPause != null
    var error by remember(route) { mutableStateOf<String?>(null) }
    var display by remember(route) { mutableStateOf<AndroidSignerPool.DisplayPage?>(null) }
    var opening by remember(route) { mutableStateOf(true) }
    var working by remember(route) { mutableStateOf<AccountWebAction?>(null) }
    LaunchedEffect(route) {
        try {
            val account = requireNotNull(runtime.state.account(route.accountId)) { "找不到这个账号。" }
            display = runtime.signers.openPage(route.requestId, account) { nav.page === route }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法打开账号网页。"
        } finally { opening = false }
    }
    fun runAction(action: AccountWebAction) {
        if (opening || working != null) return
        working = action
        error = null
        scope.launch {
            try {
                val account = requireNotNull(runtime.state.account(route.accountId)) { "找不到这个账号。" }
                when (action) {
                    AccountWebAction.REFRESH -> {
                        display = runtime.signers.openPage(route.requestId, account) { nav.page === route }
                        runtime.signers.refreshPage(account)
                        runtime.refresh(account, reload = false)
                    }
                    AccountWebAction.RELOAD -> display = runtime.signers.reloadDisplayPage(route.requestId, account) { nav.page === route }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "账号网页操作失败。"
            } finally { working = null }
        }
    }
    val browser = display?.page
    val pageStatuses by runtime.signers.pageStatuses.collectAsStateWithLifecycle()
    val detailStatus = pageStatuses[route.accountId]?.takeIf { it.isNotBlank() }
    val open = browser?.isOpen?.collectAsStateWithLifecycle()?.value == true
    val loading = browser?.loading?.collectAsStateWithLifecycle()?.value == true
    val ready = browser?.isSignerReady?.collectAsStateWithLifecycle()?.value == true
    val failure = browser?.failure?.collectAsStateWithLifecycle()?.value
    val notice = error ?: failure
    val preparing = opening || loading || working != null
    val status = when {
        working == AccountWebAction.REFRESH -> "正在刷新会话"
        preparing -> "正在加载网页"
        notice != null -> "网页遇到问题"
        ready -> "页面会话已就绪"
        open -> "页面会话待准备"
        else -> "网页已关闭"
    }
    val tone = when {
        preparing -> pendingAccountColor()
        notice != null -> MaterialTheme.colorScheme.error
        ready -> positive()
        open -> pendingAccountColor()
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    BackHandler(enabled = open) { if (browser?.goBack() != true) nav.back() }
    Column(Modifier.fillMaxSize().imePadding()) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        WebStatusPill(status, tone)
                    }
                    TextButton(
                        onClick = { runAction(AccountWebAction.REFRESH) },
                        enabled = !opening && working == null && !regionPaused,
                    ) { Text("刷新会话") }
                    TextButton(onClick = { runAction(AccountWebAction.RELOAD) }, enabled = !opening && working == null) { Text("重载") }
                }
                if (detailStatus != null && detailStatus != status) {
                    Text(
                        "状态：$detailStatus",
                        modifier = Modifier.padding(bottom = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                notice?.let {
                    AccountNotice(it, MaterialTheme.colorScheme.error)
                    Spacer(Modifier.heightIn(min = 8.dp))
                }
            }
        }
        if (opening || loading || working != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (browser != null && open) WebHost(browser, Modifier.weight(1f).fillMaxWidth())
    }
}

@Composable
private fun WebStatusPill(text: String, tone: Color) {
    Surface(shape = CircleShape, color = tone.copy(alpha = 0.11f), border = BorderStroke(1.dp, tone.copy(alpha = 0.22f))) {
        DotStatusText(text, tone, Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

@Composable
private fun WebHost(browser: AndroidSignerPool.SignerPage, modifier: Modifier) {
    androidx.compose.runtime.key(browser) {
        AndroidView(modifier = modifier, factory = { context -> FrameLayout(context) }, onReset = null,
            onRelease = browser::detach, update = browser::attach)
    }
}
