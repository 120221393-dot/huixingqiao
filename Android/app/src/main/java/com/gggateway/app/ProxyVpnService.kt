package com.gggateway.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import go.Seq
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.Func
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface as BoxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

internal object ProxyVpnState {
    val running = MutableStateFlow(false)
    val connecting = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val nodeName = MutableStateFlow("")
    val startedAt = MutableStateFlow(0L)
}

/** 记录当前默认网络，供 libbox 平台接口与本地 DNS 使用。 */
internal object ProxyPlatform {
    @Volatile var defaultNetwork: Network? = null
    @Volatile var connectivity: ConnectivityManager? = null
}

internal class StringListIterator(private val items: List<String>) : StringIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < items.size
    override fun len(): Int = items.size - index
    override fun next(): String = items[index++]
}

internal class NetworkInterfaceListIterator(private val items: List<BoxNetworkInterface>) : NetworkInterfaceIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < items.size
    override fun next(): BoxNetworkInterface = items[index++]
}

internal class RoutePrefixListIterator(private val items: List<RoutePrefix>) : RoutePrefixIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < items.size
    override fun next(): RoutePrefix = items[index++]
}

/** Android 平台本地 DNS：把 sing-box 的 local DNS 请求交给系统 DnsResolver。 */
internal object ProxyLocalResolver : LocalDNSTransport {
    override fun raw(): Boolean = true

    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val network = ProxyPlatform.defaultNetwork ?: error("no default network")
        val cm = ProxyPlatform.connectivity ?: error("no connectivity manager")
        val signal = android.os.CancellationSignal()
        ctx.onCancel(Func { signal.cancel() })
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        var done = false
        val callback = object : android.net.DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) {
                if (done) return
                done = true
                if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
            }

            override fun onError(error: android.net.DnsResolver.DnsException) {
                if (done) return
                done = true
                val cause = error.cause
                if (cause is android.system.ErrnoException) ctx.errnoCode(cause.errno) else ctx.errorCode(2)
            }
        }
        try {
            android.net.DnsResolver.getInstance().rawQuery(
                network, message, android.net.DnsResolver.FLAG_NO_RETRY, executor, signal, callback,
            )
        } catch (error: Exception) {
            if (!done) {
                done = true
                ctx.errorCode(2)
            }
        }
        // rawQuery 是异步的；保持调用线程短暂等待结果回调。
        val deadline = System.currentTimeMillis() + 12_000
        while (!done && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        if (!done) {
            done = true
            signal.cancel()
        }
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val addresses = runCatching { java.net.InetAddress.getAllByName(domain) }.getOrElse {
            ctx.errorCode(3)
            return
        }
        val filtered = when {
            network.endsWith("4") || network.contains("ipv4") -> addresses.filter { it !is Inet6Address }
            network.endsWith("6") || network.contains("ipv6") -> addresses.filterIsInstance<Inet6Address>()
            else -> addresses.toList()
        }
        if (filtered.isEmpty()) {
            ctx.errorCode(3)
            return
        }
        ctx.success(filtered.mapNotNull { it.hostAddress }.joinToString("\n"))
    }
}

internal class ProxyVpnService : VpnService(), PlatformInterface, CommandServerHandler {
    companion object {
        const val ACTION_START = "com.gggateway.app.proxy.action.START"
        const val ACTION_STOP = "com.gggateway.app.proxy.action.STOP"
        private const val TAG = "ProxyVpnService"
        private const val CHANNEL_ID = "gg_proxy_vpn"
        private const val NOTIFICATION_ID = 18081

        @Volatile private var libboxReady = false

        @Volatile private var instance: ProxyVpnService? = null

        fun start(context: Context): Intent =
            Intent(context, ProxyVpnService::class.java).setAction(ACTION_START)

        fun stop(context: Context): Intent =
            Intent(context, ProxyVpnService::class.java).setAction(ACTION_STOP)

        /**
         * 让测量节点延迟 / DNS 查询的套接字绕过隧道，避免测到的是当前代理而不是节点本身。
         * 优先绑定到非 VPN 的底层网络（即使 protect 不可用也能绕过），再退回 VpnService.protect。
         */
        fun protectSocket(socket: java.net.Socket): Boolean {
            val bound = ProxyPlatform.defaultNetwork?.let { network ->
                runCatching { network.bindSocket(socket); true }.getOrDefault(false)
            } ?: false
            if (bound) return true
            return instance?.let { service -> runCatching { service.protect(socket) }.getOrDefault(false) } ?: false
        }

        fun protectDatagramSocket(socket: java.net.DatagramSocket): Boolean {
            val bound = ProxyPlatform.defaultNetwork?.let { network ->
                runCatching { network.bindSocket(socket); true }.getOrDefault(false)
            } ?: false
            if (bound) return true
            return instance?.let { service -> runCatching { service.protect(socket) }.getOrDefault(false) } ?: false
        }

        @Synchronized
        private fun ensureLibbox(context: Context) {
            if (libboxReady) return
            val app = context.applicationContext
            Seq.setContext(app)
            val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
            val work = File(app.filesDir, "proxy").apply { mkdirs() }
            ProxyGeoIp.ensure(app)
            val options = io.nekohasekai.libbox.SetupOptions().apply {
                basePath = app.filesDir.path
                workingPath = work.path
                tempPath = app.cacheDir.path
                fixAndroidStack = false
                logMaxLines = 400
                debug = false
                crashReportSource = ""
                appVersion = packageInfo.longVersionCode.toString()
                appMarketingVersion = packageInfo.versionName.orEmpty()
            }
            Libbox.setup(options)
            libboxReady = true
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val stopping = AtomicBoolean(false)
    private var server: CommandServer? = null
    private var tun: ParcelFileDescriptor? = null
    private var monitorCallback: ConnectivityManager.NetworkCallback? = null
    private var monitorThread: android.os.HandlerThread? = null
    private var activeListener: InterfaceUpdateListener? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ProxyPlatform.connectivity = getSystemService(ConnectivityManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            scope.launch { shutdown(stopSelf = true) }
            return START_NOT_STICKY
        }
        stopping.set(false)
        startAsForeground("正在连接代理…")
        ProxyVpnState.connecting.value = true
        ProxyVpnState.error.value = null
        // 启动路径不共用 Dispatchers.IO：节点测速 / 隧道延迟测量也在 IO 上跑，大订阅测速时
        // IO 线程池可能排队，导致这里迟迟拿不到线程、界面一直停在「正在连接…」。
        scope.launch(Dispatchers.Default) {
            try {
                val settings = ProxyStore.state.value
                val node = settings.selected ?: error("尚未导入可用的代理节点，请先在下方导入订阅")
                val config = try {
                    ProxyStore.configForService()
                } catch (error: Throwable) {
                    throw IllegalStateException("生成代理配置失败：${error.message ?: error.javaClass.simpleName}", error)
                }
                val label = settings.targetLabel.ifBlank { node.tag }
                ProxyVpnState.nodeName.value = label
                ensureLibbox(applicationContext)
                synchronized(lock) {
                    if (server == null) {
                        val created = CommandServer(this@ProxyVpnService, this@ProxyVpnService)
                        created.start()
                        server = created
                    }
                    try {
                        server?.startOrReloadService(config, OverrideOptions())
                    } catch (error: Throwable) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        throw IllegalStateException("启动代理内核失败：${error.message ?: error.javaClass.simpleName}", error)
                    }
                }
                ProxyVpnState.running.value = true
                ProxyVpnState.connecting.value = false
                ProxyVpnState.startedAt.value = System.currentTimeMillis()
                notifyForeground("已连接 · $label")
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Log.w(TAG, "start failed", error)
                ProxyVpnState.running.value = false
                ProxyVpnState.connecting.value = false
                ProxyVpnState.error.value = if (error is UnsatisfiedLinkError || error.cause is UnsatisfiedLinkError) {
                    "当前设备架构（${Build.SUPPORTED_ABIS.firstOrNull() ?: "未知"}）未内置代理内核，仅支持 arm64 设备"
                } else {
                    error.message ?: error.javaClass.simpleName
                }
                shutdown(stopSelf = true)
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        scope.launch { shutdown(stopSelf = true) }
        super.onRevoke()
    }

    override fun onDestroy() {
        stopping.set(true)
        instance = null
        closeMonitor()
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        server = null
        closeTun()
        ProxyVpnState.running.value = false
        ProxyVpnState.connecting.value = false
        ProxyPlatform.defaultNetwork = null
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun shutdown(stopSelf: Boolean) {
        if (!stopping.compareAndSet(false, true)) return
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        server = null
        closeTun()
        closeMonitor()
        ProxyPlatform.defaultNetwork = null
        ProxyVpnState.running.value = false
        ProxyVpnState.connecting.value = false
        ProxyPlatform.connectivity = getSystemService(ConnectivityManager::class.java)
        if (stopSelf) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun closeTun() {
        runCatching { tun?.close() }
        tun = null
    }

    private fun closeMonitor() {
        val callback = monitorCallback ?: return
        monitorCallback = null
        activeListener = null
        runCatching { ProxyPlatform.connectivity?.unregisterNetworkCallback(callback) }
        runCatching { monitorThread?.quitSafely() }
        monitorThread = null
    }

    // -----------------------------------------------------------------------------------------
    // 通知
    // -----------------------------------------------------------------------------------------

    private fun buildNotification(text: String): android.app.Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "网络代理", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "网络代理 VPN 连接状态"
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, stop(this), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("汇星桥 · 网络代理")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, "断开", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun startAsForeground(text: String) {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(text),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
    }

    private fun notifyForeground(text: String) {
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text)) }
    }

    // -----------------------------------------------------------------------------------------
    // PlatformInterface
    // -----------------------------------------------------------------------------------------

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        protect(fd)
    }

    override fun openTun(options: TunOptions): Int {
        val builder = Builder().setSession("汇星桥 网络代理").setMtu(options.mtu.coerceIn(1280, 9000))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
        var hasAddress = false
        var hasIpv6 = false
        val v4 = options.inet4Address
        while (v4.hasNext()) {
            val prefix = v4.next()
            builder.addAddress(prefix.address(), prefix.prefix())
            hasAddress = true
        }
        val v6 = options.inet6Address
        while (v6.hasNext()) {
            val prefix = v6.next()
            builder.addAddress(prefix.address(), prefix.prefix())
            hasIpv6 = true
            hasAddress = true
        }
        // 即使内核只给出 IPv4 地址，也补一个 ULA IPv6 地址并加 ::/0 路由：
        // 否则双栈网络下 AAAA 目标会绕过 VPN 直连（或被黑洞），代理表现为偶发超时。
        if (!hasIpv6) {
            builder.addAddress("fdfe:dcba:9876::1", 126)
            hasIpv6 = true
        }
        if (!hasAddress) {
            builder.addAddress("172.19.0.1", 30)
            hasAddress = true
        }
        if (options.autoRoute) {
            val dnsMode = options.dnsMode?.value
            if (dnsMode != null && dnsMode != Libbox.DNSModeDisabled) {
                val dns = options.dnsServerAddress
                while (dns.hasNext()) builder.addDnsServer(dns.next())
            }
            builder.addRoute("0.0.0.0", 0)
            builder.addRoute("::", 0)
        }
        closeTun()
        val descriptor = builder.establish() ?: error("无法建立 VPN 接口，请确认已授予 VPN 权限")
        tun = descriptor
        return descriptor.fd
    }

    override fun findConnectionOwner(
        ipProtocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int,
    ): ConnectionOwner {
        val cm = getSystemService(ConnectivityManager::class.java)
        val uid = cm.getConnectionOwnerUid(
            ipProtocol,
            InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort),
        )
        if (uid == Process.INVALID_UID) error("connection owner not found")
        return ConnectionOwner().apply {
            userId = uid
            val packages = packageManager.getPackagesForUid(uid)?.toList().orEmpty()
            userName = packages.firstOrNull().orEmpty()
            setAndroidPackageNames(StringListIterator(packages))
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val cm = getSystemService(ConnectivityManager::class.java)
        activeListener = listener
        monitorCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        monitorThread?.quitSafely()
        val thread = android.os.HandlerThread("gg-proxy-network").apply { start() }
        monitorThread = thread
        val handler = android.os.Handler(thread.looper)

        // Android P 起 registerDefaultNetworkCallback 会返回 VPN 自身接口（tun0），
        // 导致 sing-box 把出站流量又绑回隧道形成回环。这里只匹配非 VPN 的底层网络。
        val request = android.net.NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                ProxyPlatform.defaultNetwork = network
                notifyDefaultInterface(network, listener)
            }

            override fun onLost(network: Network) {
                if (ProxyPlatform.defaultNetwork == network) ProxyPlatform.defaultNetwork = null
                runCatching { listener.updateDefaultInterface("", -1, false, false) }
            }
        }
        monitorCallback = callback
        try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    cm.registerBestMatchingNetworkCallback(request, callback, handler)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                    cm.requestNetwork(request, callback, handler)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                    cm.registerDefaultNetworkCallback(callback, handler)
                else ->
                    cm.registerDefaultNetworkCallback(callback)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "register default network monitor failed", error)
        }
    }

    private fun notifyDefaultInterface(network: Network, listener: InterfaceUpdateListener) {
        val cm = getSystemService(ConnectivityManager::class.java)
        for (attempt in 0 until 10) {
            val link = cm.getLinkProperties(network)
            val name = link?.interfaceName
            val index = if (name != null) {
                runCatching { java.net.NetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
            } else -1
            if (name != null && index > 0) {
                val expensive = cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
                runCatching { listener.updateDefaultInterface(name, index, expensive, false) }
                return
            }
            runCatching { Thread.sleep(100) }
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        closeMonitor()
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val cm = getSystemService(ConnectivityManager::class.java)
        val result = mutableListOf<BoxNetworkInterface>()
        val javaInterfaces = runCatching { java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
        for (network in cm.allNetworks) {
            val link = cm.getLinkProperties(network) ?: continue
            val capabilities = cm.getNetworkCapabilities(network) ?: continue
            val name = link.interfaceName ?: continue
            val javaInterface = javaInterfaces.firstOrNull { it.name == name } ?: continue
            val box = BoxNetworkInterface()
            box.name = name
            box.index = javaInterface.index
            box.mtu = runCatching { javaInterface.mtu }.getOrDefault(1500)
            box.dnsServer = StringListIterator(link.dnsServers.mapNotNull { it.hostAddress })
            box.gateway = StringListIterator(
                link.routes.filter { it.destination.prefixLength == 0 }.mapNotNull { it.gateway }
                    .filterNot { it.isAnyLocalAddress }.mapNotNull { it.hostAddress },
            )
            box.addresses = StringListIterator(
                javaInterface.interfaceAddresses.mapNotNull { address ->
                    val host = address.address?.hostAddress ?: return@mapNotNull null
                    "${host.substringBefore('%')}/${address.networkPrefixLength}"
                },
            )
            box.type = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            var flags = 0
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (javaInterface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (javaInterface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (javaInterface.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
            box.flags = flags
            box.metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            result += box
        }
        return NetworkInterfaceListIterator(result)
    }

    override fun localDNSTransport(): LocalDNSTransport = ProxyLocalResolver

    override fun readWIFIState(): WIFIState? = null

    override fun clearDNSCache() = Unit

    override fun includeAllNetworks(): Boolean = false

    override fun underNetworkExtension(): Boolean = false

    override fun underAppStore(): Boolean = false

    override fun usePlatformShell(): Boolean = false

    override fun usePlatformBridge(): Boolean = false

    override fun checkPlatformShell() = Unit

    override fun registerMyInterface(name: String) = Unit

    override fun tailscaleHostname(): String = ""

    override fun readSystemSSHHostKey(): String = ""

    override fun lookupSFTPServer(): String = ""

    override fun lookupUser(username: String): PlatformUser? = null

    override fun openShellSession(user: PlatformUser, command: String, environ: StringIterator, term: String, rows: Int, cols: Int): ShellSession? = null

    override fun createBridge(options: BridgeOptions): BridgeSession? = null

    override fun startNeighborMonitor(listener: NeighborUpdateListener) = Unit

    override fun closeNeighborMonitor(listener: NeighborUpdateListener) = Unit

    override fun sendNotification(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = "gg_proxy_core_${notification.typeID}"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(channel, notification.typeName ?: "网络代理", NotificationManager.IMPORTANCE_LOW))
        }
        val built = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(notification.title.orEmpty())
            .setContentText(notification.body.orEmpty())
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(notification.identifier.hashCode(), built) }
    }

    override fun cancelNotification(identifier: String, typeID: Int) {
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(identifier.hashCode()) }
    }

    // -----------------------------------------------------------------------------------------
    // CommandServerHandler
    // -----------------------------------------------------------------------------------------

    override fun serviceStop() {
        if (stopping.get()) return
        scope.launch { shutdown(stopSelf = true) }
    }

    override fun serviceReload() = Unit

    override fun setSystemProxyEnabled(enabled: Boolean) = Unit

    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus().apply {
        available = false
        enabled = false
    }

    override fun connectSSHAgent(): Int = -1

    override fun triggerNativeCrash() = Unit

    override fun writeDebugMessage(message: String) {
        Log.d("sing-box", message)
    }
}
