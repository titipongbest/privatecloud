package com.pocketcloud.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.CloudRequestHandler
import com.pocketcloud.shared.CloudServerConfig
import com.pocketcloud.shared.CloudSignalingServer
import com.pocketcloud.shared.EmbeddedHttpServer
import com.pocketcloud.shared.PingResponse
import com.pocketcloud.shared.RelayTunnelClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CloudServerService : Service() {

    companion object {
        const val ACTION_START = "com.pocketcloud.server.START"
        private const val ACTION_STOP_BROADCAST = "com.pocketcloud.server.STOP_BROADCAST"
        private const val CHANNEL_ID = "pocketcloud_server_channel"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context.applicationContext, CloudServerService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, CloudServerService::class.java))
            }
            cancelNotification(appCtx)
        }

        fun cancelNotification(context: Context) {
            runCatching {
                context.applicationContext
                    .getSystemService(NotificationManager::class.java)
                    ?.cancel(NOTIFICATION_ID)
            }
        }
    }

    private var httpServer: EmbeddedHttpServer? = null
    private var requestHandler: CloudRequestHandler? = null
    private var nsdAdvertiser: NsdAdvertiser? = null
    private var lanBeacon: LanDiscoveryBeacon? = null
    private var cloudSignaling: CloudSignalingServer? = null
    private var relayTunnel: RelayTunnelClient? = null
    private var serviceScope: CoroutineScope? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var startedAt: Long = 0L
    private var receiverRegistered = false
    private val activeSession = AtomicBoolean(false)
    private val notifLock = Any()

    private val diagClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_STOP_BROADCAST) {
                stopAndRemoveNotification()
                stopSelf()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ServerStateRepository.init(applicationContext)
        createNotificationChannel()
        runCatching {
            ContextCompat.registerReceiver(
                this,
                stopReceiver,
                IntentFilter(ACTION_STOP_BROADCAST),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always call startForeground immediately to satisfy startForegroundService() contract on Android 8–15
        if (!enterForegroundSafe("กำลังเริ่ม PocketCloud Server...")) {
            ServerStateRepository.setRunning(false, error = "ระบบไม่อนุญาตให้รันบริการเบื้องหลัง กรุณาเปิดจากหน้าแอป")
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent == null) {
            stopAndRemoveNotification()
            stopSelf()
            return START_NOT_STICKY
        }

        startServerComponents()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        ServerStateRepository.addLog("หยุดเซิร์ฟเวอร์อัตโนมัติตามข้อจำกัดเวลาของระบบ")
        stopAndRemoveNotification()
        stopSelf(startId)
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(stopReceiver) }
            receiverRegistered = false
        }
        stopAndRemoveNotification()
        super.onDestroy()
    }

    private fun stopAndRemoveNotification() {
        activeSession.set(false)
        stopServerComponents()
        synchronized(notifLock) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            cancelNotification(this)
        }
    }

    private fun enterForegroundSafe(contentText: String): Boolean {
        return try {
            val notification = buildNotification(contentText)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            ServerStateRepository.addLog("เริ่ม Foreground Service ไม่สำเร็จ: ${e.message}")
            false
        }
    }

    private fun startServerComponents() {
        if (!ServerStateRepository.revalidateSharedFolder(applicationContext)) {
            ServerStateRepository.setRunning(false, error = "กรุณาเลือกโฟลเดอร์ที่จะแชร์ก่อนเปิดเซิร์ฟเวอร์")
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return
        }

        stopServerComponents()

        val state = ServerStateRepository.state.value
        val tlsIdentity = ServerSecurityStore.getOrCreateTlsIdentity(applicationContext)
        val sslContext = com.pocketcloud.shared.TlsCertManager.createServerSslContext(tlsIdentity)
        val certFp = tlsIdentity.sha256Fingerprint

        acquireLocks()
        startedAt = System.currentTimeMillis()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serviceScope = scope

        val handler = CloudRequestHandler(
            storageProvider = {
                val uriStr = ServerStateRepository.state.value.folderUri ?: return@CloudRequestHandler null
                SafCloudStorage(applicationContext, Uri.parse(uriStr))
            },
            configProvider = {
                val s = ServerStateRepository.state.value
                CloudServerConfig(
                    deviceName = s.deviceName,
                    accessPin = s.accessPin,
                    allowWrite = s.allowWrite,
                    startedAt = startedAt,
                    tlsCertSha256 = certFp
                )
            },
            onLog = { msg -> ServerStateRepository.addLog(msg) },
            onBytesTransferred = { bytes -> ServerStateRepository.addBytesTransferred(bytes) }
        )
        requestHandler = handler

        try {
            val server = EmbeddedHttpServer(
                port = state.port,
                handler = handler,
                sslContext = sslContext,
                onActiveConnectionsChanged = { count ->
                    ServerStateRepository.updateActiveConnections(count)
                }
            )
            server.start()
            httpServer = server

            val actualPort = server.actualPort
            activeSession.set(true)
            ServerStateRepository.setRunning(true, actualPort = actualPort, error = null)
            ServerStateRepository.addLog(
                "เปิด HTTPS Server (TLS 1.3/1.2) พอร์ต $actualPort • ลายนิ้วมือ: ${
                    com.pocketcloud.shared.TlsCertManager.formatShortFingerprint(certFp)
                }"
            )

            val advertiser = NsdAdvertiser(applicationContext) { msg ->
                ServerStateRepository.addLog(msg)
            }
            advertiser.start(state.deviceName, actualPort, state.cloudCode, certFp)
            nsdAdvertiser = advertiser

            val beacon = LanDiscoveryBeacon(applicationContext) { msg ->
                ServerStateRepository.addLog(msg)
            }
            beacon.start(state.deviceName, actualPort, state.cloudCode, certFp)
            lanBeacon = beacon

            // Zero-Config Cloud ID + Same-WAN Auto-Discovery Server (works on AP-isolated Wi-Fi & 4G/5G!)
            val signaling = CloudSignalingServer(
                cloudCodeProvider = { ServerStateRepository.state.value.cloudCode },
                pinProvider = { ServerStateRepository.state.value.accessPin },
                deviceNameProvider = { ServerStateRepository.state.value.deviceName },
                directUrlsProvider = {
                    val cur = ServerStateRepository.state.value
                    val list = mutableListOf<String>()
                    if (cur.publicRelayUrl.isNotBlank()) list.add(cur.publicRelayUrl)
                    list.addAll(NetworkUtils.getCandidateDirectUrls(applicationContext, actualPort))
                    list.distinct()
                },
                handler = handler,
                tlsCertSha256Provider = { certFp },
                onStatusChanged = { online, statusMsg ->
                    ServerStateRepository.updateCloudStatus(online, statusMsg)
                    ServerStateRepository.addLog(statusMsg)
                    if (activeSession.get()) {
                        updateOngoingNotification(actualPort)
                    }
                }
            )
            cloudSignaling = signaling
            signaling.start()

            if (state.relayEnabled && state.relayUrl.isNotBlank() && state.relayRoomId.isNotBlank()) {
                val client = RelayTunnelClient(
                    relayBaseUrl = state.relayUrl,
                    roomId = state.relayRoomId,
                    handler = handler,
                    onStatusChanged = { status, msg ->
                        ServerStateRepository.updateRelayStatus(
                            status = status,
                            message = msg,
                            publicUrl = relayTunnel?.publicClientUrl().orEmpty()
                        )
                        ServerStateRepository.addLog("Relay: $msg")
                    }
                )
                relayTunnel = client
                client.start()
            }

            updateOngoingNotification(actualPort)
            startSelfDiagnosticsAndNetworkWatcher(scope, actualPort, certFp)
        } catch (e: Exception) {
            ServerStateRepository.addLog("เปิดเซิร์ฟเวอร์ไม่สำเร็จ: ${e.message}")
            ServerStateRepository.setRunning(false, error = "เปิดเซิร์ฟเวอร์ไม่สำเร็จ: ${e.message}")
            stopAndRemoveNotification()
            stopSelf()
        }
    }

    private fun startSelfDiagnosticsAndNetworkWatcher(scope: CoroutineScope, actualPort: Int, certFp: String) {
        scope.launch {
            ServerStateRepository.updateDiagnostics(null, "กำลังทดสอบความพร้อมของเซิร์ฟเวอร์ (HTTPS/TLS)...")
            val pinnedTls = com.pocketcloud.shared.TlsCertManager.createClientTlsConfig(expectedSha256 = certFp)
            val pinnedDiagClient = diagClient.newBuilder()
                .sslSocketFactory(pinnedTls.sslSocketFactory, pinnedTls.trustManager)
                .hostnameVerifier(pinnedTls.hostnameVerifier)
                .build()
            val loopbackOk = runCatching {
                pinnedDiagClient.newCall(
                    Request.Builder().url("https://127.0.0.1:$actualPort/api/ping").get().build()
                ).execute().use { resp ->
                    val body = resp.body?.string() ?: return@use false
                    resp.isSuccessful && CloudProtocol.json.decodeFromString<PingResponse>(body).ok
                }
            }.getOrDefault(false)

            val uriStr = ServerStateRepository.state.value.folderUri
            val itemCount = if (!uriStr.isNullOrBlank()) {
                runCatching {
                    SafCloudStorage(applicationContext, Uri.parse(uriStr)).listFiles("")?.size
                }.getOrNull()
            } else null

            if (loopbackOk && itemCount != null) {
                val msg = "ตรวจสอบตัวเองผ่าน: HTTPS (TLS) พอร์ต $actualPort พร้อม • พบไฟล์/โฟลเดอร์ $itemCount รายการ"
                ServerStateRepository.updateDiagnostics(true, msg)
                ServerStateRepository.addLog(msg)
            } else {
                val msg = "ตรวจพบปัญหาภายใน: loopbackTLS=$loopbackOk, อ่านโฟลเดอร์=${itemCount != null}"
                ServerStateRepository.updateDiagnostics(false, msg)
                ServerStateRepository.addLog(msg)
            }

            // Dynamically watch for Wi-Fi / Hotspot IP changes while server is running
            var previousIps = NetworkUtils.getLocalIpAddresses(applicationContext)
            while (isActive) {
                delay(4000L)
                if (!isActive || !activeSession.get()) break
                val currentIps = NetworkUtils.getLocalIpAddresses(applicationContext)
                if (currentIps != previousIps) {
                    previousIps = currentIps
                    ServerStateRepository.refreshNetworkInfo()
                    val curState = ServerStateRepository.state.value
                    nsdAdvertiser?.start(curState.deviceName, actualPort, curState.cloudCode, certFp)
                    updateOngoingNotification(actualPort)
                }
            }
        }
    }

    private fun updateOngoingNotification(actualPort: Int) {
        synchronized(notifLock) {
            if (!activeSession.get() || !ServerStateRepository.state.value.isRunning) return
            val cur = ServerStateRepository.state.value
            val codeStr = CloudCrypto.formatCloudCodeDisplay(cur.cloudCode)
            val lanPart = cur.localUrls.firstOrNull() ?: "พอร์ต $actualPort"
            val summary = "Cloud ID: $codeStr | $lanPart"
            runCatching {
                getSystemService(NotificationManager::class.java)?.notify(
                    NOTIFICATION_ID,
                    buildNotification(summary)
                )
            }
        }
    }

    private fun stopServerComponents() {
        activeSession.set(false)
        serviceScope?.cancel()
        serviceScope = null
        val sseNotified = runCatching { requestHandler?.notifyShutdown("เซิร์ฟเวอร์ปิดการทำงานแล้ว") ?: 0 }.getOrDefault(0)
        if (sseNotified > 0) {
            ServerStateRepository.addLog("ส่งสัญญาณแจ้ง Client ($sseNotified เครื่อง) ตัดการเชื่อมต่ออัตโนมัติ")
            runCatching { Thread.sleep(150L) }
        }
        cloudSignaling?.stop()
        cloudSignaling = null
        relayTunnel?.stop()
        relayTunnel = null
        lanBeacon?.stop()
        lanBeacon = null
        nsdAdvertiser?.stop()
        nsdAdvertiser = null
        httpServer?.stop()
        httpServer = null
        requestHandler = null
        releaseLocks()
        if (ServerStateRepository.state.value.isRunning) {
            ServerStateRepository.addLog("ปิดเซิร์ฟเวอร์แล้ว")
        }
        ServerStateRepository.setRunning(false)
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCloud::ServerWakeLock").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L)
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            // WIFI_MODE_FULL_HIGH_PERF stays active even when screen turns off or app is in background!
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PocketCloud::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "PocketCloud Server",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "แจ้งเตือนการทำงานเบื้องหลังของ PocketCloud Server"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopBroadcastIntent = Intent(ACTION_STOP_BROADCAST).apply {
            setPackage(packageName)
        }
        val stopPending = PendingIntent.getBroadcast(
            this,
            1,
            stopBroadcastIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PocketCloud Server กำลังทำงาน")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_media_pause, "หยุดเซิร์ฟเวอร์", stopPending)
            .build()
    }
}
