package com.pocketcloud.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.pocketcloud.shared.CloudProtocol

class NsdAdvertiser(
    private val context: Context,
    private val onLog: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null

    private fun sanitizeServiceName(raw: String): String {
        val cleaned = raw.replace('.', '-')
            .replace(Regex("[\\p{Cntrl}]"), "")
            .trim()
            .ifBlank { "PocketCloud" }
        var end = cleaned.length
        // Keep UTF-8 byte length <= 60 (RFC 6763 DNS label max is 63 octets; Thai chars are 3 bytes each!)
        while (end > 0 && cleaned.substring(0, end).toByteArray(Charsets.UTF_8).size > 60) {
            end--
        }
        return cleaned.substring(0, end).ifBlank { "PocketCloud" }
    }

    fun start(serviceName: String, port: Int, cloudCode: String = "", tlsCertSha256: String = "") {
        stop()
        val manager = nsdManager ?: return
        val localIps = NetworkUtils.getLocalIpAddresses(appContext).take(4).joinToString(",")
        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = sanitizeServiceName(serviceName)
            this.serviceType = CloudProtocol.NSD_SERVICE_TYPE
            this.port = port
            runCatching { setAttribute("tls", "1") }
            if (localIps.isNotBlank()) {
                runCatching { setAttribute("ips", localIps) }
            }
            if (cloudCode.isNotBlank()) {
                runCatching { setAttribute("cid", cloudCode) }
            }
            if (tlsCertSha256.isNotBlank()) {
                runCatching { setAttribute("fp", tlsCertSha256) }
            }
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                onLog("เปิดโฆษณาบน Wi-Fi (NSD): ${info.serviceName}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                onLog("โฆษณา NSD ไม่สำเร็จ (code=$errorCode)")
            }

            override fun onServiceUnregistered(arg0: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    fun stop() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching {
            nsdManager?.unregisterService(listener)
        }
    }
}
