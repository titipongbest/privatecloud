package com.pocketcloud.client

import android.content.Context
import com.pocketcloud.shared.CloudProtocol
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class SavedServer(
    val address: String,
    val pin: String,
    val deviceName: String,
    val rootFolderName: String = "",
    val cloudId: String = "",
    val tlsCertSha256: String = "",
    val lastConnectedAt: Long = System.currentTimeMillis()
)

class SavedServersStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("pocketcloud_client_prefs", Context.MODE_PRIVATE)
    private val key = "saved_servers_v2_json"
    private val autoConnectKey = "auto_connect_server_v1_json"

    fun loadAll(): List<SavedServer> {
        val raw = ClientSecurityStore.decryptString(prefs.getString(key, null)) ?: return emptyList()
        return runCatching {
            CloudProtocol.json.decodeFromString<List<SavedServer>>(raw)
                .sortedByDescending { it.lastConnectedAt }
        }.getOrDefault(emptyList())
    }

    fun getAutoConnectServer(): SavedServer? {
        val raw = ClientSecurityStore.decryptString(prefs.getString(autoConnectKey, null)) ?: return null
        return runCatching {
            CloudProtocol.json.decodeFromString<SavedServer>(raw)
        }.getOrNull()
    }

    fun setAutoConnectServer(server: SavedServer?) {
        if (server == null) {
            prefs.edit().remove(autoConnectKey).apply()
        } else {
            val jsonText = CloudProtocol.json.encodeToString(server)
            prefs.edit().putString(autoConnectKey, ClientSecurityStore.encryptString(jsonText)).apply()
        }
    }

    fun save(server: SavedServer): List<SavedServer> {
        val updated = (loadAll().filterNot { existing ->
            existing.address.equals(server.address, ignoreCase = true) ||
                (server.cloudId.isNotBlank() && existing.cloudId.equals(server.cloudId, ignoreCase = true))
        } + server)
            .sortedByDescending { it.lastConnectedAt }
            .take(12)
        val jsonText = CloudProtocol.json.encodeToString(updated)
        prefs.edit().putString(key, ClientSecurityStore.encryptString(jsonText)).apply()
        CloudSessionPool.notifyRootsChanged(appContext)
        return updated
    }

    fun remove(address: String): List<SavedServer> {
        val current = loadAll()
        val removed = current.filter { it.address.equals(address, ignoreCase = true) }
        val updated = current.filterNot { it.address.equals(address, ignoreCase = true) }
        val jsonText = CloudProtocol.json.encodeToString(updated)
        prefs.edit().putString(key, ClientSecurityStore.encryptString(jsonText)).apply()
        val auto = getAutoConnectServer()
        if (auto != null && removed.any {
                it.address.equals(auto.address, ignoreCase = true) ||
                    (auto.cloudId.isNotBlank() && it.cloudId.equals(auto.cloudId, ignoreCase = true))
            }
        ) {
            setAutoConnectServer(null)
        }
        for (s in removed) {
            CloudSessionPool.unmountRoot(appContext, CloudSessionPool.rootIdFor(s))
        }
        if (removed.isEmpty()) CloudSessionPool.notifyRootsChanged(appContext)
        return updated
    }
}
