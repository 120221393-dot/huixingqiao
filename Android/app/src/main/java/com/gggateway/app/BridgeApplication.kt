package com.gggateway.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.core.content.ContextCompat
import com.gggateway.gateway.Account
import com.gggateway.gateway.CloudflareTunnelClient
import com.gggateway.gateway.DiagnosticRedaction
import com.gggateway.gateway.ErrorStore
import com.gggateway.gateway.GatewayConfig
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.GatewayPreferences
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.InvocationStore
import com.gggateway.gateway.LocalGateway
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.ModelQuotaStore
import com.gggateway.gateway.PlaygroundClient
import com.gggateway.gateway.RawTrafficStore
import com.gggateway.gateway.RuntimeLogStore
import com.gggateway.gateway.StreamPower
import com.gggateway.gateway.VertexClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.UnrecoverableKeyException
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class BridgeApplication : Application() {
    // Measured on the main thread. A running foreground service does not imply a visible UI.
    internal var startedActivities = 0
    val runtime: BridgeRuntime by lazy { BridgeRuntime(this) }

    override fun onCreate() {
        super.onCreate()
        ProxyStore.init(this)
    }
}

class BridgeRuntime(val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val updateChecker = AppUpdateChecker(context, scope)
    internal val updateInstaller = AppUpdateInstaller(context)
    val issue = MutableStateFlow<String?>(null)
    val transitioning = MutableStateFlow(false)
    val serviceRequested = MutableStateFlow(false)
    internal val serviceOperations = Mutex()
    internal var serviceOwner: Any? = null
    private var serviceCommand = 0L
    private var nextServiceCommand = 0L
    val refreshing = MutableStateFlow<Set<String>>(emptySet())
    private val encrypted = ProtectedSettings(context)
    private val initial = runCatching { encrypted.loadOrCreate() }
    private val settingsUnreadable = MutableStateFlow(initial.isFailure)
    val settingsRecoveryRequired = settingsUnreadable.asStateFlow()
    private val storageProblem = MutableStateFlow(initial.exceptionOrNull()?.let(::settingsReadMessage))
    val storageFailure = storageProblem.asStateFlow()
    private val startProblem = MutableStateFlow<String?>(null)
    val startupFailure = startProblem.asStateFlow()
    private val webViewProblem = MutableStateFlow<String?>(null)
    val webViewSupportIssue = webViewProblem.asStateFlow()
    private val overlayAllowed = MutableStateFlow(Settings.canDrawOverlays(context))
    val overlayPermissionGranted = overlayAllowed.asStateFlow()

    fun refreshOverlayPermission() {
        overlayAllowed.value = Settings.canDrawOverlays(context)
    }

    val state = GatewayState(initial.getOrElse { GatewayPreferences() }) { preferences ->
        if (settingsUnreadable.value) throw GatewayFailure(500, storageProblem.value ?: "无法读取本地设置。")
        try {
            withContext(Dispatchers.IO) { encrypted.save(preferences) }
            storageProblem.value = null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val keyUnavailable = requiresSettingsRecovery(error)
            val message = if (keyUnavailable) settingsReadMessage(error) else "无法保存本地设置。"
            storageProblem.value = message
            if (keyUnavailable) settingsUnreadable.value = true
            throw GatewayFailure(500, message)
        }
    }
    private val config = { state.snapshot.config }
    val logs = RuntimeLogStore(context.noBackupFilesDir.resolve("runtime-logs"), config, scope)
    val invocations = InvocationStore(context.noBackupFilesDir.resolve("invocations"), config)
    val errors = ErrorStore(context.noBackupFilesDir.resolve("errors"))
    val captures = RawTrafficStore(context.noBackupFilesDir.resolve("captures"), config)
    val quotas = ModelQuotaStore(context.noBackupFilesDir.resolve("model-quotas.json"))
    val signers: AndroidSignerPool = AndroidSignerPool(
        context,
        state,
        logs,
        scope,
        onEditBeginning = { id -> client.cancelAccount(id) },
        onRegionPaused = { message -> pauseForRegion(message) },
        captures = captures,
    )
    private val client: PlaygroundClient = PlaygroundClient(
        state,
        signers,
        logs,
        captures,
        onRegionPaused = { message -> signers.pauseForRegion(message) },
    )
    // Vertex Express channel (`ver-` models): same service, port, API key, tunnel and keep-alive as the account pool.
    val vertex: VertexClient = VertexClient(state, logs)
    // Robin channel (`rb-` models): Google OAuth accounts on the Gemini mobile app backend.
    val robin: com.gggateway.gateway.RobinClient = com.gggateway.gateway.RobinClient(state, logs)
    // Gemini API free-tier channel (`ai-` models): pasted AIza keys on the public Gemini API endpoint.
    val geminiApi: com.gggateway.gateway.GeminiApiClient = com.gggateway.gateway.GeminiApiClient(state, logs)
    internal val power = RequestPower(context)
    val gateway = LocalGateway(state, client, invocations, logs, captures, power,
        elapsedTime = SystemClock::elapsedRealtime, vertex = vertex, robin = robin, geminiApi = geminiApi, errors = errors)
    val tunnel = CloudflareTunnelClient(
        localPortProvider = { gateway.boundPort },
        apiKeyProvider = { state.snapshot.config.apiKey },
        tunnelOriginToken = gateway.tunnelOriginToken,
        logs = logs,
        clientArch = "android_${android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifBlank { "arm64" }}",
    )
    val tunnelStatus = tunnel.status
    val serviceStartedAt = gateway.runningSince

    private val initialize = scope.async {
        webViewProblem.value = withContext(Dispatchers.Main.immediate) {
            signers.detectWebView()
            signers.supportIssue()
        }
        captures.load()
        errors.load()
        invocations.prune()
        if (!settingsUnreadable.value) runCatching { migrateDataDefaults() }
        runCatching { context.cacheDir.resolve("last_auth_failure_diag.json").delete() }
        if (!settingsUnreadable.value) {
            cleanWebProfiles()
        }
    }

    init {
        storageProblem.value?.let { logs.log("Storage", it, LogLevel.WARN) }
        logs.log("App", context.getString(R.string.gateway_initialized))
        scope.launch {
            state.state.combine(settingsUnreadable) { preferences, unavailable ->
                if (unavailable) null
                else preferences.accounts.asSequence().flatMap { it.cooldowns.values.asSequence() }.minOfOrNull { it.until }
            }.distinctUntilChanged().collectLatest { deadline ->
                if (deadline == null) return@collectLatest
                var remaining = deadline - System.currentTimeMillis()
                while (remaining > 0) {
                    delay(remaining)
                    remaining = deadline - System.currentTimeMillis()
                }
                try {
                    state.pruneExpiredCooldowns()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logs.log("Session", "清理过期冷却记录失败（${error.javaClass.simpleName}）。", LogLevel.WARN)
                }
            }
        }
    }

    suspend fun awaitInitialization() { initialize.await() }

    /**
     * 一次性升级旧默认值：默认保存每次请求的输入输出（请求与响应，便于在调用记录里直接查看），
     * 并把仍是旧默认值的存储上限提升到 500MB；用户手动改过的值（非旧默认）不会被覆盖。
     */
    private suspend fun migrateDataDefaults() {
        val prefs = context.getSharedPreferences("hxq-migrations", Context.MODE_PRIVATE)
        if (prefs.getBoolean("record_defaults_v2", false)) return
        state.update { current ->
            val c = current.config
            val next = c.copy(
                saveCaptures = true,
                invocationLimitMB = if (c.invocationLimitMB == 100) 500 else c.invocationLimitMB,
                captureLimitMB = if (c.captureLimitMB == 200) 500 else c.captureLimitMB,
                captureHours = if (c.captureHours == 168) 720 else c.captureHours,
            ).normalized()
            if (next == c) current else current.copy(config = next)
        }
        prefs.edit().putBoolean("record_defaults_v2", true).apply()
    }

    fun toggle() {
        val start = !serviceRequested.value
        if (start && (settingsUnreadable.value || webViewProblem.value != null)) return
        val previousTransition = transitioning.value
        val previousCommand = serviceCommand
        val command = requestService(start)
        val intent = Intent(context, GatewayService::class.java)
            .setAction(if (start) GatewayService.START else GatewayService.STOP)
            .putExtra(GatewayService.COMMAND, command)
        try {
            if (start) ContextCompat.startForegroundService(context, intent) else context.startService(intent)
        } catch (error: Exception) {
            if (isServiceCommand(command)) {
                serviceCommand = previousCommand
                serviceRequested.value = !start
                transitioning.value = previousTransition
            }
            if (start) reportStartupFailure(error) else report(error)
        }
    }

    internal fun requestService(start: Boolean): Long {
        serviceCommand = ++nextServiceCommand
        if (start) startProblem.value = null
        serviceRequested.value = start
        transitioning.value = start
        return serviceCommand
    }

    internal fun isServiceCommand(command: Long): Boolean = serviceCommand == command

    internal fun reportStartupFailure(error: Throwable) {
        if (error is CancellationException) return
        val message = DiagnosticRedaction.sanitize(error.message ?: error.javaClass.simpleName)
        startProblem.value = message
        logs.log("HTTP", "服务启动失败 · $message", LogLevel.ERROR)
    }

    suspend fun recoverSettings(reset: Boolean) {
        awaitInitialization()
        serviceOperations.withLock {
            if (!settingsUnreadable.value) return
            if (serviceRequested.value || gateway.phase.value != GatewayPhase.STOPPED) throw GatewayFailure(409, "请先停止本地服务。")
            withContext(NonCancellable) {
                try {
                    state.reloadFromStorage {
                        withContext(Dispatchers.IO) { if (reset) encrypted.reset() else encrypted.loadOrCreate() }
                    }
                } catch (error: Exception) {
                    val message = if (reset) "无法重置本地设置。" else settingsReadMessage(error)
                    storageProblem.value = message
                    logs.log("Storage", "$message ${error.javaClass.simpleName}", LogLevel.WARN)
                    throw GatewayFailure(500, message)
                }
                storageProblem.value = null
                settingsUnreadable.value = false
                if (reset) updateChecker.resetPreferences()
                cleanWebProfiles()
            }
        }
    }

    /**
     * 导出全部本地数据（密钥/账户/订阅/记录/日志/抓包/配额）为一个明文 zip 备份，写到给定 Uri。
     * 备份含密钥与 cookie，仅用于本机迁移，切勿上传或转发。
     */
    suspend fun exportBackup(uri: Uri) {
        awaitInitialization()
        withContext(Dispatchers.IO) {
            val settingsJson = BackupRestore.codec.encodeToString(state.snapshot)
            val proxyRaw = ProxyStore.exportRaw()
            val output = context.contentResolver.openOutputStream(uri)
                ?: throw IOException("无法打开备份目标位置")
            output.use { raw ->
                ZipOutputStream(BufferedOutputStream(raw)).use { zip ->
                    BackupRestore.writeTextEntry(
                        zip, BackupRestore.ENTRY_MANIFEST,
                        BackupRestore.manifestJson(System.currentTimeMillis()),
                    )
                    BackupRestore.writeTextEntry(zip, BackupRestore.ENTRY_SETTINGS, settingsJson)
                    BackupRestore.writeTextEntry(zip, BackupRestore.ENTRY_PROXY, proxyRaw)
                    val dataRoot = context.noBackupFilesDir
                    BackupRestore.addDir(zip, BackupRestore.DATA_PREFIX + "invocations", File(dataRoot, "invocations"))
                    BackupRestore.addDir(zip, BackupRestore.DATA_PREFIX + "errors", File(dataRoot, "errors"))
                    BackupRestore.addDir(zip, BackupRestore.DATA_PREFIX + "runtime-logs", File(dataRoot, "runtime-logs"))
                    BackupRestore.addDir(zip, BackupRestore.DATA_PREFIX + "captures", File(dataRoot, "captures"))
                    BackupRestore.addFile(zip, BackupRestore.DATA_PREFIX + "model-quotas.json", File(dataRoot, "model-quotas.json"))
                }
            }
        }
    }

    /** 从备份 zip 恢复全部本地数据。需先停止本地服务。 */
    suspend fun importBackup(uri: Uri) {
        awaitInitialization()
        serviceOperations.withLock {
            if (serviceRequested.value || gateway.phase.value != GatewayPhase.STOPPED) {
                throw GatewayFailure(409, "请先停止本地服务，再导入备份。")
            }
            withContext(NonCancellable) {
                val staging = File(context.cacheDir, "hxq-restore-${System.currentTimeMillis()}")
                try {
                    val unpacked = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            BackupRestore.unpack(input, staging)
                        } ?: throw IOException("无法打开备份文件")
                    }
                    // 1. 设置（密钥/账户/凭证）——用本包 KeyStore 密钥重新加密写入
                    withContext(Dispatchers.IO) { encrypted.save(unpacked.settings) }
                    state.reloadFromStorage { withContext(Dispatchers.IO) { encrypted.loadOrCreate() } }
                    // 2. 订阅
                    ProxyStore.replaceAll(unpacked.proxy)
                    // 3. 历史数据文件
                    withContext(Dispatchers.IO) {
                        val dataRoot = context.noBackupFilesDir
                        copyInto(File(staging, "invocations"), File(dataRoot, "invocations"))
                        copyInto(File(staging, "errors"), File(dataRoot, "errors"))
                        copyInto(File(staging, "runtime-logs"), File(dataRoot, "runtime-logs"))
                        copyInto(File(staging, "captures"), File(dataRoot, "captures"))
                        val quotasFile = File(staging, "model-quotas.json")
                        if (quotasFile.isFile) {
                            quotasFile.copyTo(File(dataRoot, "model-quotas.json"), overwrite = true)
                        }
                    }
                    // 4. 触发重载
                    captures.load()
                    errors.load()
                    invocations.prune()
                    logs.prune()
                    storageProblem.value = null
                    settingsUnreadable.value = false
                } finally {
                    withContext(Dispatchers.IO) { staging.deleteRecursively() }
                }
            }
        }
    }

    private fun copyInto(source: File, target: File) {
        if (!source.isDirectory) return
        target.mkdirs()
        source.listFiles()?.forEach { child ->
            val dest = File(target, child.name)
            if (child.isDirectory) copyInto(child, dest)
            else if (child.isFile) child.copyTo(dest, overwrite = true)
        }
    }

    private fun settingsReadMessage(error: Throwable) =
        if (requiresSettingsRecovery(error)) "本地设置的加密密钥不可用。" else "无法读取本地设置。"

    private fun requiresSettingsRecovery(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
        it is SettingsKeyUnavailable || it is KeyPermanentlyInvalidatedException || it is UnrecoverableKeyException
    }

    private suspend fun cleanWebProfiles() {
        try {
            signers.cleanupProfiles()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logs.log("Session", "网页存储清理失败（${error.javaClass.simpleName}）。", LogLevel.WARN)
        }
    }

    suspend fun saveConfig(change: (GatewayConfig) -> GatewayConfig) {
        state.update { it.copy(config = change(it.config).normalized()) }
        scope.launch { captures.prune(); invocations.prune(); logs.prune() }
    }

    fun report(error: Throwable) {
        if (error is CancellationException) return
        val message = error.message ?: error.javaClass.simpleName
        issue.value = message
        logs.log("App", message, LogLevel.WARN)
    }

    suspend fun refresh(account: Account, reload: Boolean = true) {
        if (gateway.phase.value != GatewayPhase.RUNNING || state.snapshot.regionPause != null || account.id in refreshing.value) return
        refreshing.value += account.id
        try {
            if (reload) {
                try {
                    signers.refreshPage(account)
                } catch (error: GatewayFailure) {
                    if (error is com.gggateway.gateway.AuthRequiredFailure) {
                        state.updateAccount(account.id, account.revision) {
                            if (!signers.isEditing(account.id)) it.copy(loginRequired = true) else it
                        }
                    }
                    logs.log("Session", "[${account.label}] ${error.message}", LogLevel.WARN)
                    if (error.status == 401 || error is com.gggateway.gateway.AuthRequiredFailure ||
                        error is com.gggateway.gateway.VerificationRequiredFailure || error is com.gggateway.gateway.RegionPaused
                    ) {
                        return
                    }
                }
            }
            if (state.snapshot.regionPause == null) {
                client.refresh(account.id, allowDisabled = true)
            }
        } finally { refreshing.value -= account.id }
    }

    fun refreshAfterEdit(id: String) {
        if (state.snapshot.regionPause != null) return
        if (gateway.phase.value != GatewayPhase.RUNNING) {
            scope.launch {
                if (state.snapshot.regionPause != null) return@launch
                try {
                    client.probeTier(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    logs.log("Upstream", "登录后检测账号等级失败：${error.message ?: error.javaClass.simpleName}", LogLevel.WARN)
                }
            }
            return
        }
        scope.launch(Dispatchers.Main.immediate) {
            if (state.snapshot.regionPause != null) return@launch
            state.account(id)?.let {
                try { refresh(it) } catch (error: Exception) { report(error) }
            }
        }
    }

    private suspend fun pauseForRegion(message: String) {
        val wasPaused = state.snapshot.regionPause != null
        state.update { it.copy(regionPause = message) }
        client.cancelAllForRegion()
        signers.pauseForRegion(message)
        if (!wasPaused) {
            logs.log("Pool", "当前出口地区不受支持，已暂停上游调用", LogLevel.WARN)
        }
    }

    suspend fun resumeUpstream() {
        state.update { it.copy(regionPause = null) }
        logs.log("Pool", "已恢复上游调用")
        if (gateway.phase.value == GatewayPhase.RUNNING) scope.launch { client.refreshAll() }
    }

    internal class RequestPower(context: Context) : StreamPower {
        private val power = context.getSystemService(PowerManager::class.java)
        private val wifi = context.getSystemService(WifiManager::class.java)
        private val guard = Any()
        private var clients = 0
        private var serviceActive = false
        private var wake: PowerManager.WakeLock? = null
        private var wireless: WifiManager.WifiLock? = null

        /** 服务运行期间持续持有唤醒锁与 WLAN 锁，避免锁屏后空闲阶段被休眠导致客户端断联。 */
        fun setServiceActive(active: Boolean) {
            synchronized(guard) {
                if (serviceActive == active) return
                serviceActive = active
                syncLocks()
            }
        }

        override fun acquire(): AutoCloseable {
            synchronized(guard) {
                clients++
                syncLocks()
            }
            val done = AtomicBoolean()
            return AutoCloseable {
                if (done.compareAndSet(false, true)) synchronized(guard) {
                    clients = (clients - 1).coerceAtLeast(0)
                    syncLocks()
                }
            }
        }

        private fun syncLocks() {
            if (serviceActive || clients > 0) {
                runCatching {
                    val lock = wake ?: power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GGGateway:Request")?.apply {
                        setReferenceCounted(false)
                    }?.also { wake = it }
                    if (lock != null) {
                        if (serviceActive) lock.acquire() else lock.acquire(35 * 60_000L)
                    }
                }
                if (wireless?.isHeld != true) {
                    wireless = runCatching {
                        wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "GGGateway:Request")?.apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                    }.getOrNull()
                }
            } else {
                runCatching { wake?.takeIf { it.isHeld }?.release() }
                runCatching { wireless?.takeIf { it.isHeld }?.release() }
                wake = null
                wireless = null
            }
        }
    }
}
