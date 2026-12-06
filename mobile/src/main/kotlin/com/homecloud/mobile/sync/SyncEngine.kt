package com.homecloud.mobile.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import com.homecloud.mobile.data.BoxConnectionConfig
import com.homecloud.mobile.data.MobilePrefs
import com.homecloud.mobile.data.SyncedFileDao
import com.homecloud.mobile.data.SyncedFileDb
import com.homecloud.mobile.data.SyncedFileEntity
import com.homecloud.mobile.net.BoxApiClient
import com.homecloud.shared.ApiHeaders
import com.homecloud.shared.HashUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class SyncProgress(
    val isRunning: Boolean = false,
    val processed: Int = 0,
    val total: Int = 0,
    val uploaded: Int = 0,
    val duplicates: Int = 0,
    val errors: Int = 0,
    val currentFile: String = "",
    val lastError: String = ""
)

object SyncEngine {
    private const val CHANNEL_ID = "homecloud_sync"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var activeJob: Job? = null

    private val _progress = MutableStateFlow(SyncProgress())
    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    fun startManualSync(context: Context) {
        val appCtx = context.applicationContext
        if (_progress.value.isRunning) return
        activeJob = scope.launch {
            runSync(appCtx)
        }
    }

    fun cancelManualSync() {
        activeJob?.cancel()
        activeJob = null
    }

    suspend fun runSync(appContext: Context): Boolean {
        if (!mutex.tryLock()) return true
        try {
            _progress.value = SyncProgress(isRunning = true, currentFile = "Подключение к ТВ-боксу...")
            val prefs = MobilePrefs(appContext)
            var cfg = prefs.getConfig()
            if (!cfg.isPaired) {
                prefs.updateSyncStatus("Бокс не привязан")
                return true
            }

            prefs.updateSyncStatus("Подключение к ТВ-боксу...")
            val api = BoxApiClient(appContext)
            var healthResult = api.health(cfg.host, cfg.port)

            // If router reassigned DHCP IP to TV Box, discover via NSD (_homecloud._tcp.)
            if (healthResult.isFailure) {
                val discovered = discoverBoxViaNsd(appContext)
                if (discovered != null && (discovered.first != cfg.host || discovered.second != cfg.port)) {
                    prefs.updateBoxAddress(discovered.first, discovered.second)
                    cfg = BoxConnectionConfig(discovered.first, discovered.second, cfg.authToken, cfg.phoneName)
                    healthResult = api.health(cfg.host, cfg.port)
                }
            }

            val health = healthResult.getOrElse { err ->
                val msg = "ТВ-бокс недоступен (${cfg.host}:${cfg.port}): ${err.message ?: "нет связи"}"
                prefs.updateSyncStatus(msg)
                _progress.value = SyncProgress(isRunning = false, lastError = msg)
                return false
            }

            if (!health.usbReady) {
                val msg = "Флешка на ТВ-боксе отключена или не выбрана"
                prefs.updateSyncStatus(msg)
                notifyUser(appContext, "HomeCloud", msg)
                _progress.value = SyncProgress(isRunning = false, lastError = msg)
                return true
            }
            if (health.totalBytes > 0 && health.freeBytes < ApiHeaders.MIN_FREE_BYTES) {
                val msg = "Флешка заполнена (< 100 МБ)! Вставьте другую флешку."
                prefs.updateSyncStatus(msg)
                notifyUser(appContext, "HomeCloud", msg)
                _progress.value = SyncProgress(isRunning = false, lastError = msg)
                return true
            }

            _progress.value = _progress.value.copy(currentFile = "Сканирование папок телефона...")
            prefs.updateSyncStatus("Сканирование папок...")
            val scanner = MediaScanner(appContext)
            val cameraOn = prefs.isCameraEnabled()
            val customList = prefs.getCustomFolders()

            if (cameraOn && !MediaScanner.hasMediaPermission(appContext) && customList.isEmpty()) {
                val msg = "Нет доступа к фото/видео — выдайте разрешение на Главной"
                prefs.updateSyncStatus(msg)
                _progress.value = SyncProgress(isRunning = false, lastError = msg)
                return true
            }

            val items = buildList {
                if (cameraOn) addAll(scanner.scanCameraMedia())
                addAll(scanner.scanCustomFolders(customList))
            }.distinctBy { it.uri.toString() }

            if (items.isEmpty()) {
                val msg = "В выбранных папках нет фото или видео"
                prefs.updateSyncStatus(msg)
                _progress.value = SyncProgress(isRunning = false)
                return true
            }

            val db = SyncedFileDb.get(appContext).syncedFiles()
            val unsynced = items.filter { db.findByUri(it.uri.toString()) == null }

            if (unsynced.isEmpty()) {
                val msg = "Все файлы (${items.size}) уже сохранены на флешке"
                prefs.updateSyncStatus(msg)
                checkWeeklyReminder(appContext, prefs, db)
                _progress.value = SyncProgress(isRunning = false, processed = items.size, total = items.size)
                return true
            }

            var uploaded = 0
            var duplicates = 0
            var errors = 0
            var processed = 0
            var lastErrorMsg = ""
            val totalToProcess = unsynced.size

            for (batch in unsynced.chunked(10)) {
                currentCoroutineContext().ensureActive()
                val hashedBatch = mutableListOf<Pair<LocalMediaItem, String>>()

                for (item in batch) {
                    currentCoroutineContext().ensureActive()
                    processed++
                    _progress.value = SyncProgress(
                        isRunning = true,
                        processed = processed,
                        total = totalToProcess,
                        uploaded = uploaded,
                        duplicates = duplicates,
                        errors = errors,
                        currentFile = item.fileName,
                        lastError = lastErrorMsg
                    )
                    prefs.updateSyncStatus("Проверка $processed/$totalToProcess: ${item.fileName}")

                    val hash = runCatching {
                        appContext.contentResolver.openInputStream(item.uri)?.use {
                            HashUtils.sha256Stream(it)
                        }
                    }.getOrNull()

                    if (hash != null) {
                        hashedBatch += item to hash
                    } else {
                        errors++
                        lastErrorMsg = "Не удалось прочитать ${item.fileName}"
                    }
                }

                if (hashedBatch.isEmpty()) continue

                val checkResult = api.checkHashes(cfg, hashedBatch.map { it.second })
                if (checkResult.isFailure) {
                    val err = checkResult.exceptionOrNull()?.message ?: "ошибка проверки хэшей"
                    prefs.updateSyncStatus("Ошибка связи с боксом: $err")
                    _progress.value = SyncProgress(isRunning = false, lastError = err)
                    return false
                }
                val existingOnBox = checkResult.getOrDefault(emptySet())

                for ((item, hash) in hashedBatch) {
                    currentCoroutineContext().ensureActive()
                    if (hash in existingOnBox) {
                        db.upsert(
                            SyncedFileEntity(
                                localUri = item.uri.toString(),
                                sha256 = hash,
                                sourceFolder = item.sourceFolder,
                                fileName = item.fileName,
                                sizeBytes = item.sizeBytes,
                                dateTakenMs = item.dateTakenMs,
                                cleanable = item.cleanable
                            )
                        )
                        duplicates++
                        continue
                    }

                    _progress.value = _progress.value.copy(
                        uploaded = uploaded,
                        duplicates = duplicates,
                        errors = errors,
                        currentFile = "Отправка: ${item.fileName}"
                    )

                    val resp = api.uploadFile(
                        cfg = cfg,
                        fileUri = item.uri,
                        sourceFolder = item.sourceFolder,
                        fileName = item.fileName,
                        mimeType = item.mimeType,
                        dateTakenMs = item.dateTakenMs,
                        sizeBytes = item.sizeBytes,
                        sha256 = hash
                    )

                    resp.fold(
                        onSuccess = { body ->
                            if (body.ok) {
                                db.upsert(
                                    SyncedFileEntity(
                                        localUri = item.uri.toString(),
                                        sha256 = hash,
                                        sourceFolder = item.sourceFolder,
                                        fileName = item.fileName,
                                        sizeBytes = item.sizeBytes,
                                        dateTakenMs = item.dateTakenMs,
                                        cleanable = item.cleanable
                                    )
                                )
                                if (body.duplicate) duplicates++ else uploaded++
                            } else {
                                errors++
                                lastErrorMsg = body.error
                                if (body.error.contains("заполнена", ignoreCase = true) ||
                                    body.error.contains("отключена", ignoreCase = true)
                                ) {
                                    val stopMsg = "Стоп: ${body.error}"
                                    prefs.updateSyncStatus(stopMsg)
                                    notifyUser(appContext, "HomeCloud", stopMsg)
                                    _progress.value = SyncProgress(isRunning = false, lastError = stopMsg)
                                    return true
                                }
                            }
                        },
                        onFailure = { err ->
                            errors++
                            lastErrorMsg = err.message ?: "ошибка загрузки"
                        }
                    )
                }
            }

            val summary = buildString {
                append("Готово! Загружено: $uploaded, дублей: $duplicates")
                if (errors > 0) append(", ошибок: $errors ($lastErrorMsg)")
            }
            prefs.updateSyncStatus(summary)
            if (uploaded > 0) {
                notifyUser(appContext, "HomeCloud", "Выгрузка завершена: $uploaded новых, $duplicates дублей.")
            }
            checkWeeklyReminder(appContext, prefs, db)
            _progress.value = SyncProgress(
                isRunning = false,
                processed = totalToProcess,
                total = totalToProcess,
                uploaded = uploaded,
                duplicates = duplicates,
                errors = errors,
                lastError = lastErrorMsg
            )
            return !(errors > 0 && uploaded == 0 && duplicates == 0)
        } catch (ce: CancellationException) {
            MobilePrefs(appContext).updateSyncStatus("Синхронизация остановлена пользователем")
            _progress.value = SyncProgress(isRunning = false)
            throw ce
        } finally {
            if (_progress.value.isRunning) {
                _progress.value = _progress.value.copy(isRunning = false)
            }
            mutex.unlock()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun discoverBoxViaNsd(context: Context): Pair<String, Int>? =
        withTimeoutOrNull(3_500L) {
            suspendCancellableCoroutine { cont ->
                val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
                if (nsd == null) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }
                var discoveryListener: NsdManager.DiscoveryListener? = null
                fun stopSafe() {
                    discoveryListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
                    discoveryListener = null
                }
                discoveryListener = object : NsdManager.DiscoveryListener {
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                        stopSafe()
                        if (cont.isActive) cont.resume(null)
                    }
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    override fun onDiscoveryStarted(serviceType: String) {}
                    override fun onDiscoveryStopped(serviceType: String) {}
                    override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        if (!serviceInfo.serviceName.contains("HomeCloud", ignoreCase = true)) return
                        nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val host = info.host?.hostAddress
                                val port = info.port
                                stopSafe()
                                if (!host.isNullOrBlank() && cont.isActive) {
                                    cont.resume(host to port)
                                }
                            }
                        })
                    }
                }
                cont.invokeOnCancellation { stopSafe() }
                runCatching {
                    nsd.discoverServices(
                        ApiHeaders.NSD_SERVICE_TYPE,
                        NsdManager.PROTOCOL_DNS_SD,
                        discoveryListener
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

    private suspend fun checkWeeklyReminder(context: Context, prefs: MobilePrefs, db: SyncedFileDao) {
        val now = System.currentTimeMillis()
        val weekMs = 7L * 24L * 60L * 60L * 1000L
        if (now - prefs.getLastReminderMs() < weekMs) return

        val cleanable = db.getCleanable()
        if (cleanable.isEmpty()) return

        val gb = cleanable.sumOf { it.sizeBytes } / (1024.0 * 1024.0 * 1024.0)
        notifyUser(
            context,
            "Пора очистить телефон",
            "На флешке подтверждено ${cleanable.size} фото/видео (%.2f ГБ). Откройте приложение и удалите по PIN.".format(gb)
        )
        prefs.setLastReminderMs(now)
    }

    private fun notifyUser(context: Context, title: String, text: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "HomeCloud Sync", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify((System.currentTimeMillis() % 10000).toInt(), n) }
    }
}
