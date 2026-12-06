package com.homecloud.shared

import kotlinx.serialization.Serializable
import java.net.URLDecoder
import java.net.URLEncoder

@Serializable
data class HealthResponse(
    val status: String,
    val usbReady: Boolean,
    val freeBytes: Long,
    val totalBytes: Long,
    val totalFiles: Long,
    val duplicatesSkipped: Long,
    val pinConfigured: Boolean
)

@Serializable
data class PairRequest(
    val phoneName: String,
    val pairingToken: String
)

@Serializable
data class PairResponse(
    val ok: Boolean,
    val authToken: String = "",
    val error: String = ""
)

@Serializable
data class PairingQrPayload(
    val host: String,
    val port: Int,
    val token: String
)

@Serializable
data class CheckHashesRequest(
    val hashes: List<String>
)

@Serializable
data class CheckHashesResponse(
    val existing: Set<String>
)

@Serializable
data class UploadResponse(
    val ok: Boolean,
    val duplicate: Boolean = false,
    val sha256: String = "",
    val relativePath: String = "",
    val error: String = ""
)

@Serializable
data class PinVerifyRequest(
    val pin: String
)

@Serializable
data class PinVerifyResponse(
    val valid: Boolean,
    val message: String = ""
)

@Serializable
data class CloudFileDto(
    val id: Long,
    val sha256: String,
    val phoneName: String,
    val sourceFolder: String,
    val fileName: String,
    val relativePath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateTakenMs: Long
)

@Serializable
data class FileListResponse(
    val files: List<CloudFileDto>,
    val total: Int,
    val phones: List<String> = emptyList()
)

object ApiHeaders {
    const val AUTH_TOKEN = "X-Auth-Token"
    const val PHONE_NAME = "X-Phone-Name"
    const val SOURCE_FOLDER = "X-Source-Folder"
    const val FILE_NAME = "X-Filename"
    const val MIME_TYPE = "X-Mime-Type"
    const val DATE_TAKEN = "X-Date-Taken"
    const val SHA256 = "X-Sha256"
    const val DEFAULT_PORT = 8080
    const val NSD_SERVICE_TYPE = "_homecloud._tcp."
    const val NSD_SERVICE_NAME = "HomeCloudBox"
    const val MIN_FREE_BYTES = 100L * 1024L * 1024L // 100 MB safety margin

    fun encodeHeader(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    fun decodeHeader(value: String?): String? =
        value?.let {
            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        }
}
