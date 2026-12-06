package com.homecloud.tvbox.server

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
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
import com.homecloud.tvbox.data.BoxDatabase
import com.homecloud.tvbox.data.BoxPreferences
import com.homecloud.tvbox.data.PairedDeviceEntity
import com.homecloud.tvbox.data.StoredFileEntity
import com.homecloud.tvbox.data.TransferLogEntity
import com.homecloud.tvbox.storage.UsbStorageManager
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class BoxHttpServer(
    private val context: Context,
    private val db: BoxDatabase,
    private val prefs: BoxPreferences,
    private val usbStorage: UsbStorageManager
) {
    private var engine: ApplicationEngine? = null

    fun start(port: Int = ApiHeaders.DEFAULT_PORT) {
        if (engine != null) return
        engine = embeddedServer(CIO, host = "0.0.0.0", port = port) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    encodeDefaults = true
                })
            }
            routing {
                get("/api/v1/health") {
                    val uri = prefs.getUsbTreeUri()
                    val space = usbStorage.getSpaceInfo(uri)
                    call.respond(
                        HealthResponse(
                            status = "ok",
                            usbReady = space.ready,
                            freeBytes = space.freeBytes,
                            totalBytes = space.totalBytes,
                            totalFiles = db.storedFiles().getCount(),
                            duplicatesSkipped = prefs.getDuplicatesSkipped(),
                            pinConfigured = prefs.isPinConfigured()
                        )
                    )
                }

                post("/api/v1/pair") {
                    val req = call.receive<PairRequest>()
                    val expected = prefs.getOrCreatePairingToken()
                    if (req.pairingToken != expected) {
                        call.respond(
                            HttpStatusCode.Unauthorized,
                            PairResponse(ok = false, error = "Неверный токен сопряжения")
                        )
                        return@post
                    }
                    val authToken = UUID.randomUUID().toString().replace("-", "")
                    val cleanName = req.phoneName.trim().ifBlank { "Android" }
                    db.pairedDevices().upsert(
                        PairedDeviceEntity(
                            authToken = authToken,
                            phoneName = cleanName
                        )
                    )
                    db.transferLogs().insert(
                        TransferLogEntity(
                            phoneName = cleanName,
                            message = "Телефон привязан"
                        )
                    )
                    call.respond(PairResponse(ok = true, authToken = authToken))
                }

                post("/api/v1/files/check") {
                    val device = call.requireAuth() ?: return@post
                    val req = call.receive<CheckHashesRequest>()
                    val existing = if (req.hashes.isEmpty()) {
                        emptySet()
                    } else {
                        req.hashes.chunked(500).flatMap { chunk ->
                            db.storedFiles().findExistingHashes(chunk)
                        }.toSet()
                    }
                    db.pairedDevices().updateLastSync(device.authToken, System.currentTimeMillis())
                    call.respond(CheckHashesResponse(existing = existing))
                }

                post("/api/v1/files/upload") {
                    val device = call.requireAuth() ?: return@post
                    val headers = call.request.headers
                    val phoneName = ApiHeaders.decodeHeader(headers[ApiHeaders.PHONE_NAME])
                        ?.ifBlank { device.phoneName } ?: device.phoneName
                    val sourceFolder = ApiHeaders.decodeHeader(headers[ApiHeaders.SOURCE_FOLDER])
                        ?.ifBlank { "Camera" } ?: "Camera"
                    val fileName = ApiHeaders.decodeHeader(headers[ApiHeaders.FILE_NAME])
                        ?.ifBlank { "file_${System.currentTimeMillis()}" } ?: "file_${System.currentTimeMillis()}"
                    val mimeType = headers[ApiHeaders.MIME_TYPE] ?: "application/octet-stream"
                    val dateTakenMs = headers[ApiHeaders.DATE_TAKEN]?.toLongOrNull() ?: System.currentTimeMillis()
                    val expectedSha = headers[ApiHeaders.SHA256].orEmpty()

                    if (expectedSha.isNotBlank()) {
                        val dup = db.storedFiles().findByHash(expectedSha)
                        if (dup != null) {
                            prefs.incrementDuplicatesSkipped()
                            db.pairedDevices().updateLastSync(device.authToken, System.currentTimeMillis())
                            call.respond(
                                UploadResponse(
                                    ok = true,
                                    duplicate = true,
                                    sha256 = expectedSha,
                                    relativePath = dup.relativePath
                                )
                            )
                            return@post
                        }
                    }

                    val usbUri = prefs.getUsbTreeUri()
                    if (usbUri.isNullOrBlank()) {
                        call.respond(
                            HttpStatusCode.ServiceUnavailable,
                            UploadResponse(ok = false, error = "USB-флешка не выбрана на ТВ-боксе")
                        )
                        return@post
                    }

                    val result = withContext(Dispatchers.IO) {
                        call.receiveChannel().toInputStream().use { input ->
                            usbStorage.saveStream(
                                treeUriString = usbUri,
                                phoneName = phoneName,
                                sourceFolder = sourceFolder,
                                fileName = fileName,
                                mimeType = mimeType,
                                dateTakenMs = dateTakenMs,
                                expectedSha256 = expectedSha,
                                inputStream = input
                            )
                        }
                    }

                    result.fold(
                        onSuccess = { saved ->
                            val existingAfter = db.storedFiles().findByHash(saved.actualSha256)
                            if (existingAfter != null) {
                                runCatching {
                                    val u = Uri.parse(saved.documentUri)
                                    if (u.scheme == "file") {
                                        u.path?.let { File(it).delete() }
                                    } else {
                                        androidx.documentfile.provider.DocumentFile
                                            .fromSingleUri(this@BoxHttpServer.context, u)
                                            ?.delete()
                                    }
                                }
                                prefs.incrementDuplicatesSkipped()
                                call.respond(
                                    UploadResponse(
                                        ok = true,
                                        duplicate = true,
                                        sha256 = saved.actualSha256,
                                        relativePath = existingAfter.relativePath
                                    )
                                )
                            } else {
                                db.storedFiles().insert(
                                    StoredFileEntity(
                                        sha256 = saved.actualSha256,
                                        phoneName = phoneName,
                                        sourceFolder = sourceFolder,
                                        fileName = fileName,
                                        relativePath = saved.relativePath,
                                        documentUri = saved.documentUri,
                                        mimeType = mimeType,
                                        sizeBytes = saved.sizeBytes,
                                        dateTakenMs = dateTakenMs
                                    )
                                )
                                db.pairedDevices().updateLastSync(device.authToken, System.currentTimeMillis())
                                db.transferLogs().insert(
                                    TransferLogEntity(
                                        phoneName = phoneName,
                                        message = "Сохранено: $fileName (${(saved.sizeBytes / 1024).coerceAtLeast(1)} КБ)"
                                    )
                                )
                                call.respond(
                                    UploadResponse(
                                        ok = true,
                                        duplicate = false,
                                        sha256 = saved.actualSha256,
                                        relativePath = saved.relativePath
                                    )
                                )
                            }
                        },
                        onFailure = { err ->
                            val msg = err.message ?: "Ошибка записи на флешку"
                            db.transferLogs().insert(
                                TransferLogEntity(
                                    phoneName = phoneName,
                                    message = "$fileName: $msg",
                                    isError = true
                                )
                            )
                            call.respond(
                                HttpStatusCode.InsufficientStorage,
                                UploadResponse(ok = false, error = msg)
                            )
                        }
                    )
                }

                post("/api/v1/pin/verify") {
                    call.requireAuth() ?: return@post
                    if (!prefs.isPinConfigured()) {
                        call.respond(PinVerifyResponse(valid = false, message = "PIN не задан на ТВ-боксе"))
                        return@post
                    }
                    val req = call.receive<PinVerifyRequest>()
                    val ok = prefs.verifyPin(req.pin)
                    call.respond(
                        PinVerifyResponse(
                            valid = ok,
                            message = if (ok) "OK" else "Неверный PIN"
                        )
                    )
                }

                get("/api/v1/files") {
                    call.requireAuth() ?: return@get
                    val phone = call.request.queryParameters["phone"].orEmpty()
                    val query = call.request.queryParameters["query"].orEmpty()
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 60
                    val offset = call.request.queryParameters["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val items = db.storedFiles().search(phone, query, limit, offset).map { it.toDto() }
                    val total = db.storedFiles().searchCount(phone, query)
                    val phones = db.storedFiles().getDistinctPhones()
                    call.respond(FileListResponse(files = items, total = total, phones = phones))
                }

                get("/api/v1/files/{id}/thumb") {
                    call.requireAuth() ?: return@get
                    val id = call.parameters["id"]?.toLongOrNull()
                    val entity = id?.let { db.storedFiles().findById(it) }
                    if (entity == null) {
                        call.respond(HttpStatusCode.NotFound)
                        return@get
                    }
                    val thumbBytes = withContext(Dispatchers.IO) {
                        getOrCreateThumb(entity)
                    }
                    if (thumbBytes == null) {
                        call.respond(HttpStatusCode.NotFound)
                    } else {
                        call.respondBytes(thumbBytes, ContentType.Image.JPEG)
                    }
                }

                get("/api/v1/files/{id}/download") {
                    call.requireAuth() ?: return@get
                    val id = call.parameters["id"]?.toLongOrNull()
                    val entity = id?.let { db.storedFiles().findById(it) }
                    if (entity == null) {
                        call.respond(HttpStatusCode.NotFound)
                        return@get
                    }
                    val uri = Uri.parse(entity.documentUri)
                    val stream = runCatching {
                        this@BoxHttpServer.context.contentResolver.openInputStream(uri)
                    }.getOrNull()
                    if (stream == null) {
                        call.respond(
                            HttpStatusCode.NotFound,
                            mapOf("error" to "Файл находится на другой (извлечённой) флешке")
                        )
                        return@get
                    }
                    val contentType = runCatching { ContentType.parse(entity.mimeType) }
                        .getOrDefault(ContentType.Application.OctetStream)
                    call.response.header(HttpHeaders.ContentLength, entity.sizeBytes.toString())
                    call.respondOutputStream(contentType = contentType) {
                        stream.use { input ->
                            input.copyTo(this)
                        }
                    }
                }
            }
        }.start(wait = false)
    }

    fun stop() {
        engine?.stop(500, 1000)
        engine = null
    }

    private suspend fun ApplicationCall.requireAuth(): PairedDeviceEntity? {
        val token = request.headers[ApiHeaders.AUTH_TOKEN]
        val device = if (token.isNullOrBlank()) null else db.pairedDevices().findByToken(token)
        if (device == null) {
            respond(HttpStatusCode.Unauthorized, mapOf("error" to "Unauthorized"))
        }
        return device
    }

    private fun getOrCreateThumb(entity: StoredFileEntity): ByteArray? {
        val dir = File(context.cacheDir, "thumbs").apply { mkdirs() }
        val cached = File(dir, "${entity.id}.jpg")
        if (cached.exists()) return cached.readBytes()

        val uri = Uri.parse(entity.documentUri)
        val bitmap = try {
            if (entity.mimeType.startsWith("video/")) {
                MediaMetadataRetriever().use { mmr ->
                    mmr.setDataSource(context, uri)
                    mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            } else {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeStream(stream, null, opts)
                }
            }
        } catch (_: Exception) {
            null
        } ?: return null

        val maxDim = 256
        val scale = minOf(maxDim.toFloat() / bitmap.width, maxDim.toFloat() / bitmap.height, 1f)
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            bitmap
        }

        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 75, baos)
        val bytes = baos.toByteArray()
        cached.writeBytes(bytes)
        if (scaled != bitmap) scaled.recycle()
        bitmap.recycle()
        return bytes
    }
}
