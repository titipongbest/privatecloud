package com.pocketcloud.server

import android.content.Context
import android.net.wifi.WifiManager
import com.pocketcloud.shared.CloudProtocol
import com.pocketcloud.shared.DiscoveryBeacon
import com.pocketcloud.shared.LanSubnetUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/**
 * Interface-bound UDP LAN discovery responder + periodic broadcaster on port 45678.
 * Binds outgoing sockets to each Wi-Fi / Hotspot interface so 4G/5G or VPN never hijacks LAN packets.
 */
class LanDiscoveryBeacon(
    context: Context,
    private val onLog: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private var scope: CoroutineScope? = null
    private var listenSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start(deviceName: String, httpPort: Int, cloudCode: String = "", tlsCertSha256: String = "") {
        stop()
        val beaconScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = beaconScope

        runCatching {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("PocketCloud::ServerBeaconLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        val payloadBytes = CloudProtocol.json
            .encodeToString(
                DiscoveryBeacon(
                    deviceName = deviceName,
                    port = httpPort,
                    cloudId = cloudCode,
                    tls = true,
                    tlsCertSha256 = tlsCertSha256
                )
            )
            .toByteArray(StandardCharsets.UTF_8)

        // 1. Listener socket: replies to Client UDP probes via matching LAN interface
        beaconScope.launch {
            try {
                val ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(CloudProtocol.DISCOVERY_UDP_PORT))
                }
                listenSocket = ds
                onLog("เปิดระบบค้นหา UDP LAN (พอร์ต ${CloudProtocol.DISCOVERY_UDP_PORT})")

                val buf = ByteArray(1024)
                while (isActive && !ds.isClosed) {
                    val packet = DatagramPacket(buf, buf.size)
                    ds.receive(packet)
                    val msg = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8).trim()
                    if (msg == CloudProtocol.DISCOVERY_PROBE_TEXT) {
                        sendBoundReply(packet.address, packet.port, payloadBytes, ds)
                    }
                }
            } catch (_: Exception) {
                // Closed on stop()
            }
        }

        // 2. Dynamic per-interface broadcast every 2.5s (picks up newly connected Wi-Fi/Hotspot!)
        beaconScope.launch {
            while (isActive) {
                val lanInterfaces = NetworkUtils.getLocalLanInterfaces(appContext)
                for (iface in lanInterfaces) {
                    val bcast = iface.broadcast ?: continue
                    runCatching {
                        DatagramSocket(null).use { sock ->
                            sock.reuseAddress = true
                            sock.broadcast = true
                            runCatching { iface.network?.bindSocket(sock) }
                            runCatching { sock.bind(InetSocketAddress(iface.address, 0)) }
                            sock.send(
                                DatagramPacket(
                                    payloadBytes,
                                    payloadBytes.size,
                                    bcast,
                                    CloudProtocol.DISCOVERY_UDP_PORT
                                )
                            )
                            val globalBcast = InetAddress.getByName("255.255.255.255")
                            if (bcast != globalBcast) {
                                sock.send(
                                    DatagramPacket(
                                        payloadBytes,
                                        payloadBytes.size,
                                        globalBcast,
                                        CloudProtocol.DISCOVERY_UDP_PORT
                                    )
                                )
                            }
                        }
                    }
                }
                delay(2500)
            }
        }
    }

    private fun sendBoundReply(
        peerAddr: InetAddress,
        peerPort: Int,
        payloadBytes: ByteArray,
        fallbackSocket: DatagramSocket
    ) {
        val peer4 = peerAddr as? Inet4Address
        if (peer4 != null && !peer4.isLoopbackAddress) {
            val matching = NetworkUtils.getLocalLanInterfaces(appContext).firstOrNull { iface ->
                LanSubnetUtils.isSameSubnet(iface.address, peer4, iface.prefixLength)
            }
            if (matching != null) {
                val sent = runCatching {
                    DatagramSocket(null).use { replySock ->
                        replySock.reuseAddress = true
                        runCatching { matching.network?.bindSocket(replySock) }
                        runCatching { replySock.bind(InetSocketAddress(matching.address, 0)) }
                        replySock.send(DatagramPacket(payloadBytes, payloadBytes.size, peerAddr, peerPort))
                        if (peerPort != CloudProtocol.DISCOVERY_UDP_PORT) {
                            replySock.send(
                                DatagramPacket(
                                    payloadBytes,
                                    payloadBytes.size,
                                    peerAddr,
                                    CloudProtocol.DISCOVERY_UDP_PORT
                                )
                            )
                        }
                        true
                    }
                }.getOrDefault(false)
                if (sent) return
            }
        }
        runCatching {
            fallbackSocket.send(DatagramPacket(payloadBytes, payloadBytes.size, peerAddr, peerPort))
        }
    }

    fun stop() {
        runCatching { listenSocket?.close() }
        listenSocket = null
        scope?.cancel()
        scope = null
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }
}
