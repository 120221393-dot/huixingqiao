package com.gggateway.app

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.gggateway.gateway.Appearance
import com.gggateway.gateway.CloudflareTunnelClient
import com.gggateway.gateway.CloudflareTunnelPhase
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.InvocationStatus
import com.gggateway.gateway.LocalApiKey
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.OverlayStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket

class GatewayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runtime get() = (application as BridgeApplication).runtime
    private val owner = Any()
    private val systemDark = MutableStateFlow(false)
    private var running: Job? = null
    private var notificationUpdates: Job? = null
    private var overlayUpdates: Job? = null
    private var tunnelUpdates: Job? = null
    private var powerUpdates: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var reconnectDebounce: Job? = null
    private var healthCheck: Job? = null
    private var lastSeenNetworkId: Long? = null
    private var networkLostSinceLastAvailable: Boolean = false
    private var overlay: FloatingOverlayController? = null
    private var overlayOpListener: AppOpsManager.OnOpChangedListener? = null
    private var cleanup: Job? = null
    private var receivedCommand: Long? = null
    private var latestStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        systemDark.value = isSystemNight(resources.configuration)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "本地服务", NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.gateway_service_description)
                setShowBadge(false)
            }
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        systemDark.value = isSystemNight(newConfig)
        overlay?.onConfigurationChanged(newConfig)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val action = intent?.action
        if (action !in setOf(START, STOP)) {
            if (running == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // 系统回收后以 START_REDELIVER_INTENT 重新投递原 START 意图；新进程中的旧命令号已失效，
        // 此时按当前配置重新登记一条启动命令，让网关随服务一起恢复。
        val supplied = intent!!.getLongExtra(COMMAND, -1).takeIf { it >= 0 }
        val command = when {
            action == START && (supplied == null || !runtime.isServiceCommand(supplied)) -> runtime.requestService(true)
            supplied != null -> supplied
            else -> runtime.requestService(action == START)
        }
        if (action == START) {
            try {
                val message = if (running?.isActive == true && runtime.gateway.phase.value == GatewayPhase.RUNNING) {
                    "运行中 · ${runtime.state.snapshot.config.baseUrl}"
                } else "正在启动本地服务…"
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(message),
                    if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
            } catch (error: Exception) {
                if (runtime.isServiceCommand(command)) {
                    runtime.serviceOwner = owner
                    runtime.reportStartupFailure(error)
                    shutDown(runtime.requestService(false))
                }
                return START_NOT_STICKY
            }
        }
        if (runtime.isServiceCommand(command)) {
            runtime.serviceOwner = owner
            if (action == START) start(command) else shutDown(command)
        }
        return if (action == START) START_REDELIVER_INTENT else START_NOT_STICKY
    }

    private fun start(command: Long) {
        if (receivedCommand == command && running?.isActive == true) return
        receivedCommand = command
        val previous = running?.also { it.cancel() }
        val stopping = cleanup
        running = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                stopping?.join()
                val initialized = withTimeoutOrNull(INITIALIZATION_TIMEOUT_MS) { runtime.awaitInitialization() }
                if (initialized == null) error("应用初始化超时（WebView 检测未完成），请重试")
                runtime.serviceOperations.withLock {
                    if (!owns(command)) return@launch
                    closeGateway()
                    if (!owns(command)) return@launch
                    runtime.signers.start()
                }
                runtime.state.state.map { Triple(it.config.port, it.config.ipv6Loopback, it.config.allowLan) }.distinctUntilChanged()
                    .collectLatest {
                        runtime.serviceOperations.withLock {
                            if (!owns(command)) return@withLock
                            if (runtime.gateway.phase.value != GatewayPhase.STOPPED) runtime.gateway.stop()
                            val started = withTimeoutOrNull(START_TIMEOUT_MS) { runtime.gateway.start() }
                            if (started == null) {
                                runtime.gateway.stop()
                                error("本地服务启动超时，请重试")
                            }
                            if (owns(command)) runtime.transitioning.value = false
                        }
                    }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (owns(command)) {
                    runtime.reportStartupFailure(error)
                    shutDown(runtime.requestService(false))
                }
            }
        }
        notificationUpdates?.cancel()
        notificationUpdates = scope.launch {
            combine(runtime.gateway.phase, runtime.state.state, runtime.tunnelStatus) { phase, settings, tunnel ->
                when {
                    settings.regionPause != null -> "调用已暂停，检查出口网络"
                    phase == GatewayPhase.RUNNING && tunnel.phase == CloudflareTunnelPhase.CONNECTED && tunnel.hostnames.isNotEmpty() ->
                        "运行中 · https://${tunnel.hostnames.first()}"
                    phase == GatewayPhase.RUNNING && tunnel.phase == CloudflareTunnelPhase.CONNECTED ->
                        "运行中 · ${settings.config.baseUrl}（公网隧道已连接）"
                    phase == GatewayPhase.RUNNING && settings.config.allowLan -> "运行中 · ${settings.config.baseUrl}（含局域网）"
                    phase == GatewayPhase.RUNNING -> "运行中 · ${settings.config.baseUrl}"
                    else -> "正在启动本地服务…"
                }
            }.distinctUntilChanged().collect { text ->
                if (owns(command)) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
            }
        }
        tunnelUpdates?.cancel()
        // 运行期间持续持有唤醒锁/WLAN 锁（可在「设置 → 后台运行」关闭），避免锁屏空闲时被休眠断联。
        powerUpdates?.cancel()
        powerUpdates = scope.launch {
            combine(
                runtime.gateway.phase,
                runtime.state.state.map { it.config.keepAwake }.distinctUntilChanged(),
            ) { phase, keepAwake -> phase != GatewayPhase.STOPPED && keepAwake }
                .distinctUntilChanged()
                .collect { runtime.power.setServiceActive(it) }
        }
        watchNetworkChanges(true)
        startHealthCheck(command)
        tunnelUpdates = scope.launch {
            combine(
                runtime.gateway.phase,
                runtime.state.state.map { settings ->
                    val cfg = settings.config
                    val validKey = LocalApiKey.valid(LocalApiKey.normalize(cfg.apiKey))
                    Triple(
                        cfg.cloudflareTunnelEnabled && validKey,
                        cfg.cloudflareTunnelToken.trim(),
                        cfg.cloudflareTunnelConnections.coerceIn(CloudflareTunnelClient.MIN_CONNECTIONS, CloudflareTunnelClient.MAX_CONNECTIONS),
                    )
                },
            ) { phase, (enabled, token, connections) ->
                if (phase == GatewayPhase.RUNNING && enabled && token.isNotBlank()) token to connections else null
            }.distinctUntilChanged().collect { active ->
                if (!owns(command)) return@collect
                if (active != null) {
                    runCatching { runtime.tunnel.start(active.first, active.second) }
                        .onFailure { error -> runtime.logs.log("Tunnel", "启动 Cloudflare 隧道失败：${error.message}", LogLevel.WARN) }
                } else {
                    runtime.tunnel.stop()
                }
            }
        }
        overlayUpdates?.cancel()
        watchOverlayPermission(true)
        runtime.refreshOverlayPermission()
        overlayUpdates = scope.launch {
            combine(
                runtime.gateway.phase,
                runtime.state.state,
                runtime.invocations.visible,
                systemDark,
                runtime.overlayPermissionGranted,
            ) { phase, settings, visible, sysDark, permitted ->
                val enabled = settings.config.floatingOverlay
                val orbState = when {
                    settings.regionPause != null -> OverlayOrbState.ERROR
                    phase == GatewayPhase.RUNNING && visible.values.any { it.status == InvocationStatus.ACTIVE } -> OverlayOrbState.GENERATING
                    phase == GatewayPhase.RUNNING -> OverlayOrbState.RUNNING
                    else -> OverlayOrbState.STARTING
                }
                val dark = when (settings.config.appearance) {
                    Appearance.DARK -> true
                    Appearance.LIGHT -> false
                    Appearance.SYSTEM -> sysDark
                }
                OverlaySpec(enabled && permitted, orbState, dark, settings.config.overlayStyle)
            }.distinctUntilChanged().collect { spec ->
                if (!owns(command)) return@collect
                if (spec.active) {
                    val controller = overlay ?: FloatingOverlayController(this@GatewayService) { message ->
                        runtime.logs.log("Overlay", message, LogLevel.WARN)
                    }.also { overlay = it }
                    controller.show(spec.state, spec.dark, spec.style)
                } else {
                    overlay?.hide()
                }
            }
        }
        running?.start()
    }

    private fun shutDown(command: Long) {
        receivedCommand = command
        val previous = running?.also { it.cancel() }
        running = null
        notificationUpdates?.cancel()
        overlayUpdates?.cancel()
        tunnelUpdates?.cancel()
        powerUpdates?.cancel()
        powerUpdates = null
        healthCheck?.cancel()
        healthCheck = null
        runtime.power.setServiceActive(false)
        watchNetworkChanges(false)
        watchOverlayPermission(false)
        overlay?.hide()
        val earlierCleanup = cleanup
        cleanup = runtime.scope.launch(Dispatchers.Main.immediate) {
            previous?.join()
            earlierCleanup?.join()
            runtime.serviceOperations.withLock {
                if (owns(command)) runCatching { closeGateway() }.onFailure(runtime::report)
            }
            if (owns(command) && stopSelfResult(latestStartId)) {
                runtime.serviceOwner = null
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
    }

    override fun onDestroy() {
        val previous = running
        val stopping = cleanup
        val command = receivedCommand
        scope.cancel()
        powerUpdates = null
        healthCheck?.cancel()
        healthCheck = null
        runtime.power.setServiceActive(false)
        watchNetworkChanges(false)
        watchOverlayPermission(false)
        overlay?.hide()
        overlay = null
        if (command != null && owns(command)) runtime.scope.launch(Dispatchers.Main.immediate) {
            previous?.join()
            stopping?.join()
            runtime.serviceOperations.withLock {
                if (!owns(command)) return@withLock
                runCatching { closeGateway() }.onFailure(runtime::report)
                if (owns(command)) {
                    runtime.serviceOwner = null
                    runtime.requestService(false)
                }
            }
        }
        super.onDestroy()
    }

    private fun watchOverlayPermission(active: Boolean) {
        val appOps = getSystemService(AppOpsManager::class.java) ?: return
        if (!active) {
            overlayOpListener?.let { listener ->
                runCatching { appOps.stopWatchingMode(listener) }
            }
            overlayOpListener = null
            return
        }
        if (overlayOpListener != null) return
        val listener = AppOpsManager.OnOpChangedListener { op, pkg ->
            if ((op == null || op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW) && (pkg == null || pkg == packageName)) {
                runtime.refreshOverlayPermission()
            }
        }
        if (runCatching { appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, listener) }.isSuccess) {
            overlayOpListener = listener
        }
    }

    private fun isSystemNight(config: Configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun owns(command: Long): Boolean = runtime.serviceOwner === owner && runtime.isServiceCommand(command)

    private fun watchNetworkChanges(active: Boolean) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        if (!active) {
            reconnectDebounce?.cancel()
            reconnectDebounce = null
            lastSeenNetworkId = null
            networkLostSinceLastAvailable = false
            networkCallback?.let { cb -> runCatching { cm.unregisterNetworkCallback(cb) } }
            networkCallback = null
            return
        }
        if (networkCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val id = network.networkHandle
                scope.launch {
                    val previous = lastSeenNetworkId
                    val hadLoss = networkLostSinceLastAvailable
                    lastSeenNetworkId = id
                    networkLostSinceLastAvailable = false
                    if (previous != null && (previous != id || hadLoss)) {
                        scheduleTunnelReconnect()
                    }
                }
            }

            override fun onLost(network: Network) {
                val id = network.networkHandle
                scope.launch {
                    if (lastSeenNetworkId == id) {
                        networkLostSinceLastAvailable = true
                    }
                }
            }
        }
        if (runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess) {
            networkCallback = cb
        }
    }

    private fun scheduleTunnelReconnect() {
        val phase = runtime.tunnelStatus.value.phase
        if (phase != CloudflareTunnelPhase.CONNECTED &&
            phase != CloudflareTunnelPhase.CONNECTING &&
            phase != CloudflareTunnelPhase.RECONNECTING
        ) return
        reconnectDebounce?.cancel()
        reconnectDebounce = scope.launch {
            delay(1_000)
            val current = runtime.tunnelStatus.value.phase
            if (current == CloudflareTunnelPhase.CONNECTED ||
                current == CloudflareTunnelPhase.CONNECTING ||
                current == CloudflareTunnelPhase.RECONNECTING
            ) {
                runtime.logs.log("Tunnel", "检测到网络切换，正在重连 Cloudflare 隧道")
                runtime.tunnel.triggerReconnect()
            }
        }
    }

    /**
     * 本地网关监听自愈看门狗：周期性探测回环端口是否仍可连接。
     * 服务在运行时，Ktor 监听可能因异常退出或 accept 卡死，而 phase 仍停留在 RUNNING，
     * 导致客户端「时不时连不上」。连续多次探测失败就自动重启本地监听，无需人工干预。
     */
    private fun startHealthCheck(command: Long) {
        healthCheck?.cancel()
        healthCheck = scope.launch {
            var consecutiveFailures = 0
            while (true) {
                delay(HEALTH_CHECK_INTERVAL_MS)
                if (!owns(command)) return@launch
                val port = runtime.gateway.boundPort ?: continue
                if (runtime.gateway.phase.value != GatewayPhase.RUNNING) {
                    consecutiveFailures = 0
                    continue
                }
                val reachable = withContext(Dispatchers.IO) { probeLoopback(port) }
                if (reachable) {
                    consecutiveFailures = 0
                    continue
                }
                consecutiveFailures++
                if (consecutiveFailures < HEALTH_CHECK_FAILURE_THRESHOLD) continue
                runtime.logs.log("HTTP", "本地端口 $port 连续无响应，正在自动重启本地服务…", LogLevel.WARN)
                runtime.serviceOperations.withLock {
                    if (!owns(command)) return@withLock
                    runCatching { runtime.gateway.stop() }
                    val started = withTimeoutOrNull(START_TIMEOUT_MS) { runtime.gateway.start() }
                    if (started == null) {
                        runCatching { runtime.gateway.stop() }
                        runtime.logs.log("HTTP", "本地服务自动重启超时", LogLevel.ERROR)
                    }
                }
                consecutiveFailures = 0
            }
        }
    }

    private fun probeLoopback(port: Int): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), PROBE_TIMEOUT_MS.toInt())
            true
        }
    }.getOrDefault(false)

    private suspend fun closeGateway() = withContext(NonCancellable) {
        coroutineScope {
            val stopTunnel = launch { runCatching { runtime.tunnel.stop() } }
            try { runtime.gateway.stop() } finally { runtime.signers.stop() }
            stopTunnel.join()
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, GatewayService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification).setContentTitle(getString(R.string.app_name))
            .setContentText(text).setContentIntent(open).addAction(R.drawable.ic_notification, "停止服务", stop)
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE).build()
    }

    private data class OverlaySpec(
        val active: Boolean,
        val state: OverlayOrbState,
        val dark: Boolean,
        val style: OverlayStyle,
    )

    companion object {
        const val START = "com.gggateway.app.START"
        const val STOP = "com.gggateway.app.STOP"
        const val COMMAND = "service-command"
        private const val CHANNEL = "local-gateway"
        private const val NOTIFICATION_ID = 18080
        private const val INITIALIZATION_TIMEOUT_MS = 12_000L
        private const val START_TIMEOUT_MS = 25_000L
        private const val HEALTH_CHECK_INTERVAL_MS = 30_000L
        private const val HEALTH_CHECK_FAILURE_THRESHOLD = 2
        private const val PROBE_TIMEOUT_MS = 2_000L
    }
}
