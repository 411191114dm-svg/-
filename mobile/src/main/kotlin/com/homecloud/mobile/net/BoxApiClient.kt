package com.homecloud.mobile.net

import android.content.Context
import android.net.Uri
import com.homecloud.mobile.data.BoxConnectionConfig
import com.homecloud.shared.ApiHeaders
import com.homecloud.shared.CheckHashesRequest
import com.homecloud.shared.CheckHashesResponse
import com.homecloud.shared.FileListResponse
import com.homecloud.shared.HealthResponse
import com.homecloud.shared.PairRequest
import com.homecloud.shared.PairResponse
import com.homecloud.shared.PinVerifyRequest
import com.homecloud.shared.PinVerifyResponse
import com.homecloud.shared.UploadResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.jvm.javaio.copyTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.util.concurrent.TimeUnit

class BoxApiClient(private val context: Context) {

    private val client = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(8, TimeUnit.SECONDS)
                readTimeout(60, TimeUnit.SECONDS)
                writeTimeout(120, TimeUnit.SECONDS)
            }
        }
        install(ContentNegotiation) {
            json()
        }
    }

    suspend fun health(host: String, port: Int): Result<HealthResponse> = runCatching {
        client.get("http://$host:$port/api/v1/health").body()
    }

    suspend fun pair(host: String, port: Int, phoneName: String, pairingToken: String): Result<PairResponse> =
        runCatching {
            client.post("http://$host:$port/api/v1/pair") {
                contentType(ContentType.Application.Json)
                setBody(PairRequest(phoneName = phoneName, pairingToken = pairingToken))
            }.body()
        }

    suspend fun checkHashes(cfg: BoxConnectionConfig, hashes: List<String>): Result<Set<String>> =
        runCatching {
            val resp: CheckHashesResponse = client.post("${cfg.baseUrl}/api/v1/files/check") {
                header(ApiHeaders.AUTH_TOKEN, cfg.authToken)
                contentType(ContentType.Application.Json)
                setBody(CheckHashesRequest(hashes))
            }.body()
            resp.existing
        }

    suspend fun uploadFile(
        cfg: BoxConnectionConfig,
        fileUri: Uri,
        sourceFolder: String,
        fileName: String,
        mimeType: String,
        dateTakenMs: Long,
        sha256: String
    ): Result<UploadResponse> = runCatching {
        client.post("${cfg.baseUrl}/api/v1/files/upload") {
            header(ApiHeaders.AUTH_TOKEN, cfg.authToken)
            header(ApiHeaders.PHONE_NAME, cfg.phoneName)
            header(ApiHeaders.SOURCE_FOLDER, sourceFolder)
            header(ApiHeaders.FILE_NAME, fileName)
            header(ApiHeaders.MIME_TYPE, mimeType)
            header(ApiHeaders.DATE_TAKEN, dateTakenMs.toString())
            header(ApiHeaders.SHA256, sha256)
            setBody(object : OutgoingContent.WriteChannelContent() {
                override val contentType: ContentType = ContentType.Application.OctetStream
                override suspend fun writeTo(channel: ByteWriteChannel) {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(fileUri)?.use { input ->
                            input.copyTo(channel)
                        } ?: error("Не удалось открыть файл на телефоне")
                    }
                }
            })
        }.body()
    }

    suspend fun verifyPin(cfg: BoxConnectionConfig, pin: String): Result<PinVerifyResponse> =
        runCatching {
            client.post("${cfg.baseUrl}/api/v1/pin/verify") {
                header(ApiHeaders.AUTH_TOKEN, cfg.authToken)
                contentType(ContentType.Application.Json)
                setBody(PinVerifyRequest(pin))
            }.body()
        }

    suspend fun listFiles(
        cfg: BoxConnectionConfig,
        phone: String = "",
        query: String = "",
        limit: Int = 60,
        offset: Int = 0
    ): Result<FileListResponse> = runCatching {
        client.get("${cfg.baseUrl}/api/v1/files") {
            header(ApiHeaders.AUTH_TOKEN, cfg.authToken)
            parameter("phone", phone)
            parameter("query", query)
            parameter("limit", limit)
            parameter("offset", offset)
        }.body()
    }

    suspend fun downloadToStream(cfg: BoxConnectionConfig, fileId: Long, out: OutputStream): Result<Unit> =
        runCatching {
            val channel = client.get("${cfg.baseUrl}/api/v1/files/$fileId/download") {
                header(ApiHeaders.AUTH_TOKEN, cfg.authToken)
            }.bodyAsChannel()
            withContext(Dispatchers.IO) {
                channel.copyTo(out)
            }
        }
}
