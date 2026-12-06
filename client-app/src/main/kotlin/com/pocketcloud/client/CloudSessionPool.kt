package com.pocketcloud.client

import android.content.Context
import android.provider.DocumentsContract
import android.util.Base64
import com.pocketcloud.shared.CloudAuthException
import com.pocketcloud.shared.CloudBridgeHandle
import com.pocketcloud.shared.CloudClientConnector
import com.pocketcloud.shared.CloudCrypto
import com.pocketcloud.shared.ServerInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Application-wide session pool shared between ClientViewModel (in-app UI)
 * and PocketCloudDocumentsProvider (Android System Files / SAF).
 *
 * When Android Files accesses a PocketCloud drive in the background, this pool
 * reuses any already-live connection or transparently establishes + auto-heals
 * Direct LAN / Cloud ID Tunnel sessions from SavedServersStore.
 */
object CloudSessionPool {

    data class ActiveSession(
        val rootId: String,
        val server: SavedServer,
        val client: CloudApiClient,
        val serverInfo: ServerInfo,
        val mode: String,
        val bridge: CloudBridgeHandle?,
        val ownedByPool: Boolean
    ) {
        val isAlive: Boolean
            get() = bridge == null || bridge.isAlive
    }

    private const val PREFS_NAME = "pocketcloud_client_prefs"
    private const val KEY_MOUNTED_ROOTS = "mounted_saf_roots_v1"

    private val sessions = ConcurrentHashMap<String, ActiveSession>()
    private val rootMutexes = ConcurrentHashMap<String, Mutex>()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getMountedRootIds(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_MOUNTED_ROOTS, emptySet())?.toSet() ?: emptySet()

    private fun setMountedRootIds(context: Context, ids: Set<String>) {
        prefs(context).edit().putStringSet(KEY_MOUNTED_ROOTS, ids.toSet()).commit()
    }

    fun markRootMounted(context: Context, rootId: String, exclusive: Boolean = false) {
        val next = if (exclusive) setOf(rootId) else (getMountedRootIds(context) + rootId)
        setMountedRootIds(context, next)
        notifyRootsChanged(context)
    }

    fun unmountRoot(context: Context, rootId: String) {
        val prev = sessions.remove(rootId)
        if (prev != null && prev.ownedByPool) {
            runCatching { prev.bridge?.close() }
        }
        val next = getMountedRootIds(context) - rootId
        setMountedRootIds(context, next)
        notifyRootsChanged(context)
    }

    fun rootIdFor(server: SavedServer): String {
        val normalizedCloudId = CloudCrypto.normalizeCloudCode(server.cloudId)
        if (normalizedCloudId.isNotBlank()) {
            return "cid_$normalizedCloudId"
        }
        val cleanAddr = server.address.trim().lowercase()
        val encoded = Base64.encodeToString(
            cleanAddr.toByteArray(StandardCharsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        return "addr_$encoded"
    }

    fun registerUiSession(
        context: Context,
        server: SavedServer,
        client: CloudApiClient,
        serverInfo: ServerInfo,
        mode: String,
        bridge: CloudBridgeHandle?
    ) {
        val rootId = rootIdFor(server)
        // ปิด/ถอดคลาวด์เก่าที่ไม่ได้เชื่อมต่อแล้ว เพื่อให้แอป Files ของระบบแสดงเฉพาะคลาวด์ที่กำลังเชื่อมต่ออยู่
        val iter = sessions.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key != rootId) {
                if (entry.value.ownedByPool) {
                    runCatching { entry.value.bridge?.close() }
                }
                iter.remove()
            }
        }
        val prev = sessions.put(
            rootId,
            ActiveSession(
                rootId = rootId,
                server = server,
                client = client,
                serverInfo = serverInfo,
                mode = mode,
                bridge = bridge,
                ownedByPool = false
            )
        )
        if (prev != null && prev.ownedByPool && prev.bridge !== bridge) {
            runCatching { prev.bridge?.close() }
        }
        setMountedRootIds(context, setOf(rootId))
        notifyRootsChanged(context)
    }

    fun unregisterUiSession(server: SavedServer?, bridge: CloudBridgeHandle?) {
        if (server != null) {
            val rootId = rootIdFor(server)
            val existing = sessions[rootId]
            if (existing != null && !existing.ownedByPool) {
                sessions.remove(rootId, existing)
            }
        } else if (bridge != null) {
            sessions.entries.removeIf { !it.value.ownedByPool && it.value.bridge === bridge }
        }
    }

    /** เรียกเมื่อผู้ใช้กดตัดการเชื่อมต่อ – ปิด session และนำคลาวด์ออกจากแอป Files ของระบบทันที */
    fun disconnectUiSession(context: Context, server: SavedServer?, bridge: CloudBridgeHandle?) {
        if (server != null) {
            val rootId = rootIdFor(server)
            val existing = sessions.remove(rootId)
            if (existing != null && existing.ownedByPool && existing.bridge !== bridge) {
                runCatching { existing.bridge?.close() }
            }
            setMountedRootIds(context, getMountedRootIds(context) - rootId)
        } else {
            val iter = sessions.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.ownedByPool && entry.value.bridge !== bridge) {
                    runCatching { entry.value.bridge?.close() }
                }
                iter.remove()
            }
            setMountedRootIds(context, emptySet())
        }
        notifyRootsChanged(context)
    }

    fun getCachedSession(rootId: String): ActiveSession? = sessions[rootId]

    fun findServerByRootId(context: Context, rootId: String): SavedServer? {
        sessions[rootId]?.server?.let { return it }
        return SavedServersStore(context).loadAll().firstOrNull { rootIdFor(it) == rootId }
    }

    fun listAllRootServers(context: Context): List<SavedServer> {
        val mounted = getMountedRootIds(context)
        if (mounted.isEmpty()) return emptyList()
        val byRoot = LinkedHashMap<String, SavedServer>()
        for ((rootId, active) in sessions) {
            if (rootId in mounted) {
                byRoot[rootId] = active.server
            }
        }
        val saved = SavedServersStore(context).loadAll()
        for (s in saved) {
            val id = rootIdFor(s)
            if (id in mounted && !byRoot.containsKey(id)) {
                byRoot[id] = s
            }
        }
        return byRoot.values.toList()
    }

    fun notifyRootsChanged(context: Context) {
        runCatching {
            val uri = DocumentsContract.buildRootsUri(PocketCloudDocumentsProvider.authority(context))
            context.applicationContext.contentResolver.notifyChange(uri, null, false)
        }
    }

    private fun mutexFor(rootId: String): Mutex =
        rootMutexes.computeIfAbsent(rootId) { Mutex() }

    suspend fun getOrConnect(
        context: Context,
        rootId: String,
        forceReconnect: Boolean = false
    ): ActiveSession {
        val appContext = context.applicationContext
        if (!forceReconnect) {
            val existing = sessions[rootId]
            if (existing != null && existing.isAlive) {
                return existing
            }
        }

        return mutexFor(rootId).withLock {
            if (!forceReconnect) {
                val existing = sessions[rootId]
                if (existing != null && existing.isAlive) {
                    return@withLock existing
                }
            }

            val server = findServerByRootId(appContext, rootId)
                ?: throw IOException("ไม่พบข้อมูลเซิร์ฟเวอร์ที่บันทึกไว้ กรุณาเปิดแอป PocketCloud Client เพื่อเชื่อมต่อก่อน")

            val previous = sessions[rootId]
            if (previous != null && previous.ownedByPool) {
                runCatching { previous.bridge?.close() }
            }

            val cloudId = CloudCrypto.normalizeCloudCode(server.cloudId)
                .ifBlank {
                    if (CloudCrypto.isLikelyCloudCode(server.address)) {
                        CloudCrypto.normalizeCloudCode(server.address)
                    } else ""
                }

            val directHint = server.address
                .takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                .orEmpty()

            val session = if (cloudId.isNotBlank()) {
                val resolved = CloudClientConnector.connect(
                    cloudCode = cloudId,
                    pin = server.pin,
                    hintUrls = listOfNotNull(directHint.takeIf { it.isNotBlank() }),
                    pinnedTlsCertSha256 = server.tlsCertSha256,
                    directUrlTesterWithPin = { candidateUrl, candidatePin, certFp ->
                        val probe = CloudApiClient(
                            baseUrl = candidateUrl,
                            accessPin = candidatePin,
                            context = appContext,
                            connectTimeoutSec = 2L,
                            expectedTlsCertSha256 = certFp
                        )
                        probe.getServerInfo()
                        true
                    }
                )
                val effectiveFp = resolved.tlsCertSha256.ifBlank { server.tlsCertSha256 }
                val client = CloudApiClient(
                    baseUrl = resolved.httpBaseUrl,
                    accessPin = server.pin,
                    context = appContext,
                    expectedTlsCertSha256 = if (resolved.bridge == null) effectiveFp else ""
                )
                val info = try {
                    client.getServerInfo()
                } catch (e: Exception) {
                    runCatching { resolved.bridge?.close() }
                    throw e
                }
                ActiveSession(
                    rootId = rootId,
                    server = server.copy(
                        deviceName = info.deviceName.ifBlank { server.deviceName },
                        rootFolderName = info.rootFolderName.ifBlank { server.rootFolderName },
                        tlsCertSha256 = effectiveFp.ifBlank { info.tlsCertSha256 }
                    ),
                    client = client,
                    serverInfo = info,
                    mode = resolved.mode,
                    bridge = resolved.bridge,
                    ownedByPool = true
                )
            } else {
                val client = CloudApiClient(
                    baseUrl = server.address,
                    accessPin = server.pin,
                    context = appContext,
                    expectedTlsCertSha256 = server.tlsCertSha256
                )
                val info = client.getServerInfo()
                val mode = if (client.normalizedBaseUrl.startsWith("https://", ignoreCase = true)) {
                    "Direct HTTPS (TLS Pinned)"
                } else {
                    "Direct Wi-Fi/LAN"
                }
                ActiveSession(
                    rootId = rootId,
                    server = server.copy(
                        deviceName = info.deviceName.ifBlank { server.deviceName },
                        rootFolderName = info.rootFolderName.ifBlank { server.rootFolderName },
                        tlsCertSha256 = server.tlsCertSha256.ifBlank { info.tlsCertSha256 }.ifBlank { client.observedCertSha256 }
                    ),
                    client = client,
                    serverInfo = info,
                    mode = mode,
                    bridge = null,
                    ownedByPool = true
                )
            }

            sessions[rootId] = session
            session
        }
    }

    private fun isRecoverable(t: Throwable): Boolean {
        if (t is CancellationException) return false
        if (t is CloudAuthException) return false
        if (t is CloudApiException) {
            return t.code == 0 || t.code in listOf(408, 502, 503, 504)
        }
        return t is IOException
    }

    suspend fun <T> executeWithAutoReconnect(
        context: Context,
        rootId: String,
        action: suspend (ActiveSession) -> T
    ): T {
        val firstSession = getOrConnect(context, rootId, forceReconnect = false)
        return try {
            action(firstSession)
        } catch (e: Exception) {
            if (!isRecoverable(e)) throw e
            val recovered = getOrConnect(context, rootId, forceReconnect = true)
            action(recovered)
        }
    }

    fun closeAllPoolOwned() {
        val iter = sessions.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.ownedByPool) {
                runCatching { entry.value.bridge?.close() }
                iter.remove()
            }
        }
    }
}
