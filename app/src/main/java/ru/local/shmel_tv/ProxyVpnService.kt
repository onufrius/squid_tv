package ru.local.shmel_tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.SystemProxyStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.net.*
import java.net.Inet4Address
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.UUID

data class StatusState(
    val status: String = "Отключено",
    val reason: String = ""
)

data class TrafficStats(
    val uploadedBytes: Long = 0,
    val downloadedBytes: Long = 0
)

object TunnelState {
    val status = MutableStateFlow(StatusState())
    val lastErrorMessage = MutableStateFlow<String?>(null)
    val isRunning = MutableStateFlow(false)
    val traffic = MutableStateFlow(TrafficStats())
    val dnsStatus = MutableStateFlow("Ожидаю DNS-запросы приложений")
    val tunnelConnectionStatus = MutableStateFlow("Ожидаю TCP-соединения приложений")
    val tunRouteStatus = MutableStateFlow("Маршруты TUN не установлены")
    val activeProfileName = MutableStateFlow<String?>(null)
    val isAppVisible = MutableStateFlow(false)
    val stopCompleted = MutableSharedFlow<Unit>()

    fun updateStatus(newStatus: StatusState) {
        status.value = newStatus
        if (newStatus.reason.isNotBlank()) {
            reportError("${newStatus.status}: ${newStatus.reason}")
        }
    }

    fun reportError(message: String) {
        lastErrorMessage.value = message
    }
}

class ProxyVpnService : VpnService() {
    companion object {
        const val ACTION_STOP = "ru.local.shmel_tv.ACTION_STOP"
        const val NOTIFICATION_ID = 101
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pfd: ParcelFileDescriptor? = null
    private var singBoxServer: CommandServer? = null
    private var singBoxClient: CommandClient? = null
    private var singBoxClientJob: Job? = null
    private var socksServer: ServerSocket? = null
    private var pool: ExecutorService? = null
    private val activeSocksClients = ConcurrentHashMap.newKeySet<Socket>()
    private var healthJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectStartedAtMs: Long = 0L
    @Volatile private var networkLost = false
    private var notificationJob: Job? = null
    private var trafficJob: Job? = null
    private val healthCheckMutex = Mutex()
    private val uploadedBytes = AtomicLong()
    private val downloadedBytes = AtomicLong()
    @Volatile private var localSocksUsername: String? = null
    @Volatile private var localSocksPassword: String? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var settings = ProxySettings()
    private var terminalFailure: StatusState? = null
    @Volatile private var stopRequested = false
    private var startJob: Job? = null
    private var stopJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            requestStop()
            return START_NOT_STICKY
        }
        if (startJob?.isCompleted == false || stopJob?.isActive == true) {
            Log.w("ProxyVpnService", "Ignoring VPN start during an active lifecycle transition")
            return START_NOT_STICKY
        }
        stopRequested = false
        terminalFailure = null
        TunnelState.lastErrorMessage.value = null
        TunnelState.updateStatus(StatusState("Проверка...", ""))
        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        observeTunnelStatus()
        startJob = scope.launch {
            try {
                val saved = SettingsStore.loadAll(applicationContext)
                val activeProfileName = saved.resolveActiveProfileName()
                val newSettings = saved.resolveActiveProfile()
                TunnelState.activeProfileName.value = activeProfileName
                if (newSettings == null || newSettings.host.isBlank()) {
                    stopTunnelAfterFailure(
                        ProxyHealthCheckResult(
                            "Рабочий профиль не выбран",
                            "Выберите и сохраните прокси-профиль"
                        )
                    )
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                startTunnel(newSettings)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("ProxyVpnService", "Failed to start VPN", exception)
                stopTunnelAfterFailure(
                    ProxyHealthCheckResult(
                        "Ошибка запуска VPN",
                        exception.localizedMessage ?: exception.javaClass.simpleName
                    )
                )
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        requestStop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        stopRequested = true
        startJob?.cancel()
        stopTunnel()
        TunnelState.updateStatus(StatusState("Отключено", ""))
        TunnelState.isRunning.value = false
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        val failure = terminalFailure
        stopTunnel()
        failure?.let {
            TunnelState.updateStatus(it)
            TunnelState.isRunning.value = false
        }
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun startTunnel(newSettings: ProxySettings) {
        TunnelState.updateStatus(StatusState("Проверка...", ""))
        val healthCheck = ProxyBridge.healthCheck(newSettings, ::protect)
        currentCoroutineContext().ensureActive()
        if (stopRequested) {
            stopTunnel()
            return
        }
        if (healthCheck.status != "Подключено" && healthCheck.status != "Нет связи с прокси") {
            stopTunnelAfterFailure(healthCheck)
            return
        }
        if (healthCheck.status != "Подключено") {
            TunnelState.updateStatus(StatusState(healthCheck.status, healthCheck.reason))
        }

        stopTunnelResources(updateState = false)
        settings = newSettings
        TunnelState.dnsStatus.value = "Ожидаю DNS-запросы приложений"
        TunnelState.tunnelConnectionStatus.value = "Ожидаю TCP-соединения приложений"
        TunnelState.tunRouteStatus.value = "Настраиваю маршруты TUN"
        if (healthCheck.status == "Подключено") {
            TunnelState.updateStatus(StatusState("Проверка...", ""))
        }

        val basePath = File(filesDir, "sing-box").apply { mkdirs() }
        val workingPath = File(basePath, "work").apply { mkdirs() }
        val tempPath = File(cacheDir, "sing-box").apply { mkdirs() }
        Libbox.setup(
            SetupOptions().apply {
                setBasePath(basePath.absolutePath)
                setWorkingPath(workingPath.absolutePath)
                setTempPath(tempPath.absolutePath)
                setFixAndroidStack(true)
                setLogMaxLines(300)
                setCrashReportSource("shmel_tv")
                setAppVersion(BuildConfig.VERSION_CODE.toString())
                setAppMarketingVersion(BuildConfig.VERSION_NAME)
                setOomKillerDisabled(true)
                setPlatformMetadata("{}")
            }
        )
        val server = Libbox.newCommandServer(createSingBoxServerHandler(), SingBoxPlatform(this) {
            pfd?.close()
            pfd = it
        })
        singBoxServer = server
        server.start()
        server.startOrReloadService(SingBoxConfig.create(settings), OverrideOptions())
        if (pfd == null) {
            throw IOException("sing-box не создал Android VPN-интерфейс")
        }
        val coroutineContext = currentCoroutineContext()
        if (!coroutineContext.isActive || stopRequested) {
            stopTunnel()
            return
        }

        TunnelState.isRunning.value = true
        coroutineContext.ensureActive()
        if (stopRequested || !TunnelState.isRunning.value) {
            stopTunnel()
            return
        }

        startSingBoxStatsClient()
        registerNetworkCallback()
        runHealthCheck()
        healthJob = scope.launch {
            while (isActive && TunnelState.isRunning.value) {
                delay(30_000)
                runHealthCheck()
            }
        }
        trafficJob = scope.launch {
            while (isActive && TunnelState.isRunning.value) {
                if (TunnelState.isAppVisible.value) {
                    TunnelState.traffic.value = TrafficStats(
                        uploadedBytes = uploadedBytes.get(),
                        downloadedBytes = downloadedBytes.get()
                    )
                    delay(1_000)
                } else {
                    delay(15_000)
                }
            }
        }
    }

    private fun stopTunnel() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopTunnelResources()
    }

    private fun requestStop() {
        if (stopJob?.isActive == true) return
        stopRequested = true
        val pendingStart = startJob
        pendingStart?.cancel()
        stopJob = scope.launch {
            pendingStart?.join()
            stopTunnelResources()
            withContext(Dispatchers.Main.immediate) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            TunnelState.stopCompleted.emit(Unit)
            withContext(Dispatchers.Main.immediate) {
                stopSelf()
            }
        }
    }

    private fun stopTunnelAfterFailure(result: ProxyHealthCheckResult) {
        val failure = StatusState(result.status, result.reason)
        stopRequested = true
        terminalFailure = failure
        stopTunnel()
        TunnelState.updateStatus(failure)
        TunnelState.isRunning.value = false
        stopSelf()
    }

    private fun stopTunnelResources(updateState: Boolean = true) {
        healthJob?.cancel()
        healthJob = null
        trafficJob?.cancel()
        trafficJob = null
        uploadedBytes.set(0)
        downloadedBytes.set(0)
        TunnelState.traffic.value = TrafficStats()
        networkCallback?.let {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it)
        }
        networkCallback = null
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectStartedAtMs = 0L
        singBoxClientJob?.cancel()
        singBoxClientJob = null
        singBoxClient?.let { client ->
            try {
                client.disconnect()
            } catch (exception: Exception) {
                Log.w("ProxyVpnService", "Failed to disconnect sing-box status client", exception)
            }
        }
        singBoxClient = null
        singBoxServer?.let { server ->
            try {
                server.closeService()
            } catch (exception: Exception) {
                Log.w("ProxyVpnService", "Failed to close sing-box service", exception)
            }
            server.close()
        }
        singBoxServer = null
        pfd?.close()
        pfd = null
        if (updateState) {
            TunnelState.updateStatus(StatusState("Отключено", ""))
            TunnelState.isRunning.value = false
        }
    }

    private fun createSingBoxServerHandler(): CommandServerHandler =
        object : CommandServerHandler {
            override fun serviceStop() {
                requestStop()
            }

            override fun serviceReload() {
                singBoxServer?.startOrReloadService(
                    SingBoxConfig.create(settings),
                    OverrideOptions()
                )
            }

            override fun getSystemProxyStatus(): SystemProxyStatus =
                SystemProxyStatus().apply {
                    setAvailable(false)
                    setEnabled(false)
                }

            override fun setSystemProxyEnabled(enabled: Boolean) = Unit

            override fun triggerNativeCrash() = Unit

            override fun writeDebugMessage(message: String) {
                Log.d("ProxyVpnService", message)
            }

            override fun connectSSHAgent(): Int = -1
        }

    private fun startSingBoxStatsClient() {
        val options = CommandClientOptions().apply {
            setStatusInterval(1_000_000_000L)
            addCommand(Libbox.CommandLog)
            addCommand(Libbox.CommandStatus)
            addCommand(Libbox.CommandConnections)
        }
        val client = Libbox.newCommandClient(
            object : CommandClientHandler {
                override fun connected() = Unit

                override fun disconnected(message: String) {
                    if (!stopRequested) {
                        Log.w("ProxyVpnService", "sing-box status connection closed: $message")
                    }
                }

                override fun setDefaultLogLevel(level: Int) = Unit

                override fun clearLogs() = Unit

                override fun writeLogs(messageList: io.nekohasekai.libbox.LogIterator) {
                    while (messageList.hasNext()) {
                        val entry = messageList.next()
                        if (entry.getLevel() <= 2) {
                            reportProxyTrafficError(entry.getMessage())
                        }
                    }
                }

                override fun writeStatus(message: StatusMessage) {
                    uploadedBytes.set(message.getUplinkTotal())
                    downloadedBytes.set(message.getDownlinkTotal())
                }

                override fun writeGroups(
                    message: io.nekohasekai.libbox.OutboundGroupIterator
                ) = Unit

                override fun writeOutbounds(
                    message: io.nekohasekai.libbox.OutboundGroupItemIterator
                ) = Unit

                override fun initializeClashMode(
                    modeList: io.nekohasekai.libbox.StringIterator,
                    currentMode: String
                ) = Unit

                override fun updateClashMode(newMode: String) = Unit

                override fun writeConnectionEvents(
                    events: io.nekohasekai.libbox.ConnectionEvents
                ) {
                    val iterator = events.iterator()
                    while (iterator.hasNext()) {
                        val connection = iterator.next().getConnection() ?: continue
                        if (connection.getInbound() == "tun-in") {
                            val outbound = connection.getOutbound()
                                .takeIf(String::isNotBlank)
                                ?: connection.getOutboundType().ifBlank { "неизвестен" }
                            val destination = connection.getDomain()
                                .ifBlank { connection.displayDestination() }
                            TunnelState.tunnelConnectionStatus.value =
                                "${connection.getNetwork()} $destination через $outbound"
                        }
                    }
                }
            },
            options
        )
        singBoxClient = client
        singBoxClientJob = scope.launch {
            try {
                client.connect()
            } catch (exception: Exception) {
                if (!stopRequested) {
                    Log.w("ProxyVpnService", "Failed to connect to sing-box statistics", exception)
                }
            }
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            "squid_vpn_channel",
            "Shmel_TV",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: StatusState = TunnelState.status.value): Notification {
        val stopIntent = Intent(this, ProxyVpnService::class.java).setAction(ACTION_STOP)
        val pending = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notificationText = if (state.reason.isBlank()) {
            state.status
        } else {
            "${state.status}: ${state.reason}"
        }
        return NotificationCompat.Builder(this, "squid_vpn_channel")
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle("Shmel_TV")
            .setContentText(notificationText)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(R.drawable.ic_vpn, "Отключить", pending)
            .build()
    }

    private fun observeTunnelStatus() {
        notificationJob?.cancel()
        notificationJob = scope.launch {
            TunnelState.status.collect { state ->
                if (stopRequested || !TunnelState.isRunning.value) return@collect
                val manager = getSystemService(NotificationManager::class.java)
                manager.notify(NOTIFICATION_ID, buildNotification(state))
            }
        }
    }

    private fun registerNetworkCallback() {
        val manager = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (networkLost) {
                    TunnelState.updateStatus(StatusState("Проверка...", ""))
                }
                runHealthCheck()
            }

            override fun onLost(network: Network) {
                if (TunnelState.isRunning.value) {
                    networkLost = true
                    TunnelState.updateStatus(StatusState(
                        "Нет связи с прокси",
                        "Сетевое подключение было потеряно"
                    ))
                    scheduleReconnect()
                    runHealthCheck()
                }
            }
        }
        try {
            manager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback
            )
            networkCallback = callback
        } catch (_: Exception) {
        }
    }

    private fun runHealthCheck() {
        scope.launch {
            performHealthCheck()
        }
    }

    private suspend fun performHealthCheck() {
        healthCheckMutex.withLock {
            if (stopRequested || !TunnelState.isRunning.value) return
            val result = ProxyBridge.healthCheck(settings, ::protect)
            if (stopRequested || !TunnelState.isRunning.value) return
            if (result.status != "Подключено") {
                if (result.status == "Нет связи с прокси") {
                    TunnelState.updateStatus(StatusState(result.status, result.reason))
                    scheduleReconnect()
                } else {
                    reconnectJob?.cancel()
                    reconnectJob = null
                    stopTunnelAfterFailure(result)
                }
                return
            }
            reconnectJob?.cancel()
            reconnectJob = null
            reconnectStartedAtMs = 0L
            TunnelState.updateStatus(StatusState(result.status, ""))
            if (networkLost) {
                networkLost = false
                restartTunnelAfterNetworkRecovery()
            }
        }
    }

    private fun restartTunnelAfterNetworkRecovery() {
        if (stopRequested || !TunnelState.isRunning.value) return
        startJob?.cancel()
        startJob = scope.launch {
            try {
                startTunnel(settings)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("ProxyVpnService", "Failed to restore VPN after network recovery", exception)
                stopTunnelAfterFailure(
                    ProxyHealthCheckResult(
                        "Ошибка запуска VPN",
                        exception.localizedMessage ?: exception.javaClass.simpleName
                    )
                )
            }
        }
    }

    private fun scheduleReconnect() {
        if (stopRequested || !TunnelState.isRunning.value) return
        if (reconnectJob?.isActive == true) return
        reconnectStartedAtMs =
            if (reconnectStartedAtMs == 0L) SystemClock.elapsedRealtime() else reconnectStartedAtMs
        reconnectJob = scope.launch {
            while (isActive && !stopRequested && TunnelState.isRunning.value) {
                delay(5_000)
                if (!isActive || stopRequested || !TunnelState.isRunning.value) break
                if (SystemClock.elapsedRealtime() - reconnectStartedAtMs >= 5 * 60_000L) {
                    reconnectStartedAtMs = 0L
                    requestStop()
                    break
                }
                performHealthCheck()
                if (TunnelState.status.value.status == "Подключено") break
            }
            reconnectJob = null
        }
    }

    private fun handleSocksClient(client: Socket) {
        client.soTimeout = 30_000
        try {
            val input = client.getInputStream()
            val output = client.getOutputStream()
            val hello = ByteArray(2)
            if (readExactly(input, hello) != 2 || hello[0].toInt() != 5) return
            val methodCount = hello[1].toInt() and 0xff
            val methods = ByteArray(methodCount)
            if (readExactly(input, methods) != methodCount) return
            val supportsNoAuth = methods.any { (it.toInt() and 0xff) == 0 }
            val supportsAuth = methods.any { (it.toInt() and 0xff) == 2 }
            if (!supportsNoAuth && !supportsAuth) {
                output.write(byteArrayOf(5, 0xff.toByte()))
                output.flush()
                return
            }
            output.write(byteArrayOf(5, if (supportsNoAuth) 0 else 2))
            output.flush()
            val authenticated = if (supportsNoAuth) {
                true
            } else {
                val auth = authenticateLocalSocks(input)
                output.write(byteArrayOf(1, if (auth) 0 else 1))
                output.flush()
                auth
            }
            if (!authenticated) return

            val header = ByteArray(4)
            if (readExactly(input, header) != 4 || header[0].toInt() != 5) return
            val command = header[1].toInt() and 0xff
            val atyp = header[3].toInt() and 0xff
            if (command == 3) {
                if (skipSocksAddress(input, atyp)) {
                    handleSocksUdpAssociate(client, input, output)
                }
                return
            }
            if (command != 1) {
                output.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                return
            }
            val host: String
            val destination: InetAddress?
            when (atyp) {
                0x01 -> {
                    val bytes = ByteArray(4)
                    if (readExactly(input, bytes) != 4) return
                    destination = InetAddress.getByAddress(bytes)
                    if (destination !is Inet4Address) return
                    host = destination.hostAddress ?: return
                }
                0x03 -> {
                    val lengthByte = input.read()
                    if (lengthByte <= 0) return
                    val bytes = ByteArray(lengthByte)
                    if (readExactly(input, bytes) != lengthByte) return
                    host = String(bytes, Charsets.US_ASCII)
                    destination = ProxyBridge.parseLiteralIPv4(host)
                }
                else -> {
                    output.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0))
                    output.flush()
                    return
                }
            }
            val portBytes = ByteArray(2)
            if (readExactly(input, portBytes) != 2) return
            val port = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
            routeTcp(client, input, output, host, destination, port)
        } catch (_: Exception) {
        } finally {
            activeSocksClients.remove(client)
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun skipSocksAddress(input: InputStream, atyp: Int): Boolean {
        val addressLength = when (atyp) {
            1 -> 4
            3 -> {
                val length = input.read()
                if (length !in 1..255) return false
                length
            }
            4 -> 16
            else -> return false
        }
        return readExactly(input, ByteArray(addressLength)) == addressLength &&
            readExactly(input, ByteArray(2)) == 2
    }

    private fun handleSocksUdpAssociate(
        client: Socket,
        input: InputStream,
        output: OutputStream
    ) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val relay = try {
            DatagramSocket(0, loopback).apply {
                soTimeout = 100
            }
        } catch (exception: SocketException) {
            Log.e("ProxyVpnService", "Failed to bind local SOCKS5 UDP relay", exception)
            output.write(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            return
        }
        try {
            val port = relay.localPort
            output.write(
                byteArrayOf(
                    5, 0, 0, 1, 127, 0, 0, 1,
                    (port ushr 8).toByte(),
                    port.toByte()
                )
            )
            output.flush()
            client.soTimeout = 100
            val buffer = ByteArray(65_535)
            while (!client.isClosed) {
                try {
                    if (input.read() < 0) break
                } catch (_: SocketTimeoutException) {
                }

                val request = DatagramPacket(buffer, buffer.size)
                try {
                    relay.receive(request)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val response = QuicTcpFallback.createSocksUdpResponse(
                    request.data,
                    request.length
                ) ?: continue
                relay.send(
                    DatagramPacket(response, response.size, request.socketAddress)
                )
            }
        } catch (exception: IOException) {
            if (!client.isClosed && !stopRequested) {
                Log.e("ProxyVpnService", "Local SOCKS5 UDP relay failed", exception)
            }
        } finally {
            relay.close()
        }
    }

    private fun authenticateLocalSocks(input: InputStream): Boolean {
        val version = input.read()
        val usernameLength = input.read()
        if (version != 1 || usernameLength !in 1..255) return false
        val username = ByteArray(usernameLength)
        if (readExactly(input, username) != usernameLength) return false
        val passwordLength = input.read()
        if (passwordLength !in 1..255) return false
        val password = ByteArray(passwordLength)
        if (readExactly(input, password) != passwordLength) return false

        val expectedUsername = localSocksUsername?.toByteArray(Charsets.UTF_8) ?: return false
        val expectedPassword = localSocksPassword?.toByteArray(Charsets.UTF_8) ?: return false
        return MessageDigest.isEqual(username, expectedUsername) and
            MessageDigest.isEqual(password, expectedPassword)
    }

    private fun routeTcp(
        client: Socket,
        input: InputStream,
        output: OutputStream,
        host: String,
        destination: InetAddress?,
        port: Int
    ) {
        if (settings.protocol == "SOCKS5" && port != 80 && port != 443) {
            openSocks5Tunnel(client, output, destination?.hostAddress ?: host, port)
            return
        }
        if (port != 80 && port != 443) {
            openDirect(client, input, output, host, destination, port)
            return
        }
        if (port == 80) {
            handleHttpProxy(client, input, output, host, destination)
        } else {
            handleHttpsProxy(client, input, output, host, destination)
        }
    }

    private fun openDirect(
        client: Socket,
        input: InputStream,
        output: OutputStream,
        host: String,
        destination: InetAddress?,
        port: Int
    ) {
        val upstream = ProxyBridge.socketFor(destination?.hostAddress ?: host, port, protectSocket = ::protect)
            ?: return
        writeSocksTcpSuccess(output)
        copyTraffic(client, client, upstream)
    }

    private fun writeSocksTcpSuccess(output: OutputStream) {
        output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        output.flush()
    }

    private fun handleHttpProxy(
        client: Socket,
        input: java.io.InputStream,
        output: java.io.OutputStream,
        host: String,
        destination: InetAddress?
    ) {
        val initial = ProxyBridge.readInitialPayload(input) ?: return
        if (!ProxyBridge.isHttpRequestPrefix(initial)) {
            openProxyTunnel(client, output, destination?.hostAddress ?: host, 80, initial)
            return
        }
        val headers = ProxyBridge.readHttpHeaders(SequenceInputStream(ByteArrayInputStream(initial), input))
        val headerHost = ProxyBridge.extractHost(headers) ?: host
        val socks5 = settings.protocol == "SOCKS5"
        val upstream = if (socks5) {
            socks5SocketFor(headerHost, 80)
        } else {
            connectProxySocket(80)
        }
        if (upstream == null) {
            if (!socks5) {
                reportProxyTrafficError("Не удалось подключиться к Squid для HTTP-запроса")
            }
            return
        }
        try {
            upstream.soTimeout = 30_000
            writeSocksTcpSuccess(output)
            val payload = if (socks5) headers else rewriteHttp(headers, headerHost)
            upstream.getOutputStream().write(payload)
            upstream.getOutputStream().flush()
            uploadedBytes.addAndGet(payload.size.toLong())
            copyTraffic(client, upstream, client)
        } finally {
            upstream.close()
        }
    }

    private fun handleHttpsProxy(
        client: Socket,
        input: java.io.InputStream,
        output: java.io.OutputStream,
        host: String,
        destination: InetAddress?
    ) {
        val hello = ProxyBridge.readInitialPayload(input) ?: return
        val sni = ProxyBridge.extractSni(hello)
        val targetHost = sni ?: (destination?.hostAddress ?: host)
        openProxyTunnel(client, output, targetHost, 443, hello)
    }

    private fun openProxyTunnel(
        client: Socket,
        output: OutputStream,
        targetHost: String,
        targetPort: Int,
        initial: ByteArray
    ) {
        val socks5 = settings.protocol == "SOCKS5"
        val upstream = if (socks5) {
            socks5SocketFor(targetHost, targetPort)
        } else {
            connectProxySocket(targetPort)
        }
        if (upstream == null) {
            if (!socks5) reportProxyTrafficError("Не удалось подключиться к Squid для CONNECT")
            return
        }
        try {
            upstream.soTimeout = 30_000
            if (!socks5) {
                val request = buildString {
                    append("CONNECT $targetHost:$targetPort HTTP/1.1\r\n")
                    append("Host: $targetHost:$targetPort\r\n")
                    ProxyBridge.authorizationHeader(settings.username, settings.password)?.let {
                        append("$it\r\n")
                    }
                    append("Proxy-Connection: keep-alive\r\n\r\n")
                }
                upstream.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
                upstream.getOutputStream().flush()
                val responseHeaders = ProxyBridge.readHttpHeaders(upstream.getInputStream())
                val status = String(responseHeaders, Charsets.ISO_8859_1)
                    .lineSequence()
                    .firstOrNull()
                val code = status?.split(' ')?.getOrNull(1)?.toIntOrNull()
                if (code !in 200..299) {
                    reportProxyTrafficError(
                        if (code == null) "Squid вернул некорректный ответ на CONNECT" else
                            "Squid отклонил CONNECT на порт $targetPort: HTTP $code"
                    )
                    return
                }
            }
            writeSocksTcpSuccess(output)
            upstream.getOutputStream().write(initial)
            upstream.getOutputStream().flush()
            uploadedBytes.addAndGet(initial.size.toLong())
            copyTraffic(client, upstream, client)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (exception: Exception) {
            val detail = exception.localizedMessage
                ?.takeIf(String::isNotBlank)
                ?: exception.javaClass.simpleName
            reportProxyTrafficError(
                "Ошибка передачи данных через CONNECT на порт $targetPort: $detail"
            )
        } finally {
            upstream.close()
        }
    }

    private fun connectProxySocket(portHint: Int): java.net.Socket? =
        if (settings.protocol == "HTTPS") {
            ProxyBridge.sslSocketFor(settings.host, settings.port, protectSocket = ::protect)
        } else {
            ProxyBridge.socketFor(settings.host, settings.port, protectSocket = ::protect)
        }

    private fun socks5SocketFor(targetHost: String, targetPort: Int): Socket? =
        try {
            ProxyBridge.socks5SocketFor(
                proxyHost = settings.host,
                proxyPort = settings.port,
                targetHost = targetHost,
                targetPort = targetPort,
                username = settings.username,
                password = settings.password,
                protectSocket = ::protect
            ) ?: run {
                reportProxyTrafficError(
                    "Не удалось подключиться к SOCKS5-серверу ${settings.host}:${settings.port}"
                )
                null
            }
        } catch (exception: IOException) {
            val detail = exception.localizedMessage
                ?.takeIf(String::isNotBlank)
                ?: exception.javaClass.simpleName
            reportProxyTrafficError("Ошибка SOCKS5 для $targetHost:$targetPort: $detail")
            null
        }

    private fun openSocks5Tunnel(
        client: Socket,
        output: OutputStream,
        targetHost: String,
        targetPort: Int
    ) {
        val upstream = socks5SocketFor(targetHost, targetPort)
        if (upstream == null) return
        try {
            writeSocksTcpSuccess(output)
            copyTraffic(client, upstream, client)
        } finally {
            upstream.close()
        }
    }

    private fun copyTraffic(client: Socket, first: Socket, second: Socket) {
        ProxyBridge.copyBidirectional(first, second) { source, count ->
            if (source === client) {
                uploadedBytes.addAndGet(count.toLong())
            } else {
                downloadedBytes.addAndGet(count.toLong())
            }
        }
    }

    private fun reportProxyTrafficError(reason: String) {
        Log.e("ProxyVpnService", reason)
        TunnelState.updateStatus(TunnelState.status.value.copy(reason = reason))
    }

    private fun rewriteHttp(headers: ByteArray, host: String): ByteArray {
        val text = String(headers, Charsets.ISO_8859_1)
        val lines = text.replace("\r\n", "\n").split('\n')
        val result = StringBuilder()
        val start = lines.firstOrNull().orEmpty()
        val parts = start.split(' ')
        val method = parts.firstOrNull() ?: "GET"
        val path = parts.getOrNull(1) ?: "/"
        val finalPath = if (path.startsWith("http://")) {
            val uri = java.net.URI(path)
            uri.rawPath.ifEmpty { "/" } +
                if (uri.rawQuery != null) "?${uri.rawQuery}" else ""
        } else path
        result.append("$method http://$host$finalPath HTTP/1.1\r\n")
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val name = line.substringBefore(':').trim()
            if (!name.equals("Proxy-Authorization", true) &&
                !name.equals("Connection", true) &&
                !name.equals("Proxy-Connection", true)
            ) {
                result.append(line).append("\r\n")
            }
        }
        ProxyBridge.authorizationHeader(settings.username, settings.password)?.let {
            result.append(it).append("\r\n")
        }
        result.append("Connection: close\r\n")
        result.append("Proxy-Connection: close\r\n")
        result.append("\r\n")
        return result.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun readExactly(input: java.io.InputStream, bytes: ByteArray): Int {
        var read = 0
        while (read < bytes.size) {
            val count = input.read(bytes, read, bytes.size - read)
            if (count <= 0) break
            read += count
        }
        return read
    }

}
