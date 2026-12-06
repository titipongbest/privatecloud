package com.pocketcloud.shared

import kotlinx.serialization.Serializable

@Serializable
data class PingResponse(
    val ok: Boolean = true,
    val app: String = "PocketCloud",
    val version: String = CloudProtocol.PROTOCOL_VERSION,
    val deviceName: String = ""
)

@Serializable
data class DiscoveryBeacon(
    val app: String = "PocketCloud",
    val deviceName: String = "",
    val port: Int = CloudProtocol.DEFAULT_PORT,
    val cloudId: String = "",
    val tls: Boolean = true,
    val tlsCertSha256: String = ""
)

@Serializable
data class ServerInfo(
    val deviceName: String,
    val rootFolderName: String,
    val allowWrite: Boolean,
    val version: String = CloudProtocol.PROTOCOL_VERSION,
    val startedAt: Long = 0L,
    val tlsCertSha256: String = ""
)

@Serializable
data class CloudItem(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val mimeType: String
)

@Serializable
data class FileListResponse(
    val path: String,
    val items: List<CloudItem>,
    val total: Int = -1,
    val offset: Int = 0,
    val hasMore: Boolean = false
)

@Serializable
data class ApiMessage(
    val ok: Boolean,
    val message: String
)

@Serializable
data class ConnectionPayload(
    val url: String = "",
    val pin: String = "",
    val name: String = "PocketCloud",
    val cloudId: String = "",
    val tlsCertSha256: String = ""
)

@Serializable
data class TunnelControlMessage(
    val type: String,
    val id: String = "",
    val method: String = "",
    val path: String = "",
    val query: String = "",
    val headers: Map<String, String> = emptyMap(),
    val status: Int = 200,
    val message: String = ""
)
