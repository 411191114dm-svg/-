package com.homecloud.mobile.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.homecloud.mobile.data.MobilePrefs
import com.homecloud.mobile.data.SyncedFileDb
import com.homecloud.mobile.data.SyncedFileEntity
import com.homecloud.mobile.net.BoxApiClient
import com.homecloud.shared.ApiHeaders
import com.homecloud.shared.HashUtils
import java.util.Calendar
import java.util.concurrent.TimeUnit

class SyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = MobilePrefs(applicationContext)
        val cfg = prefs.getConfig()
        if (!cfg.isPaired) {
            prefs.updateSyncStatus("Бокс не привязан")
            return Result.success()
        }

        prefs.updateSyncStatus("Подключение к ТВ-боксу...")
        val api = BoxApiClient(applicationContext)
        val health = api.health(cfg.host, cfg.port).getOrElse { err ->
            prefs.updateSyncStatus("ТВ-бокс недоступен (${cfg.host}:${cfg.port}): ${err.message ?: "нет связи"}")
            return Result.retry()
        }

        if (!health.usbReady) {
            prefs.updateSyncStatus("Флешка на ТВ-боксе не подключена")
            notifyUser("HomeCloud", "Флешка на ТВ-боксе отключена. Выгрузка остановлена.")
            return Result.success()
        }
        if (health.totalBytes > 0 && health.freeBytes < ApiHeaders.MIN_FREE_BYTES) {
            prefs.updateSyncStatus("Флешка заполнена!")
            notifyUser("HomeCloud", "Флешка на ТВ-боксе заполнена! Вставьте другую флешку.")
            return Result.success()
        }

        prefs.updateSyncStatus("Сканирование папок...")
        val scanner = MediaScanner(applicationContext)
        val items = buildList {
            if (prefs.isCameraEnabled()) addAll(scanner.scanCameraMedia())
            addAll(scanner.scanCustomFolders(prefs.getCustomFolders()))
        }

        if (items.isEmpty()) {
            prefs.updateSyncStatus("В выбранных папках нет фото/видео")
            return Result.success()
        }

        val db = SyncedFileDb.get(applicationContext).syncedFiles()
        val unsynced = items.filter { db.findByUri(it.uri.toString()) == null }

        if (unsynced.isEmpty()) {
            prefs.updateSyncStatus("Все файлы (${items.size}) уже на флешке")
            checkWeeklyReminder(prefs, db)
            return Result.success()
        }

        var uploaded = 0
        var duplicates = 0
        var errors = 0
        var processed = 0
        val totalToProcess = unsynced.size

        for (batch in unsynced.chunked(15)) {
            val hashedBatch = mutableListOf<Pair<LocalMediaItem, String>>()
            for (item in batch) {
                processed++
                prefs.updateSyncStatus("Выгрузка $processed/$totalToProcess: ${item.fileName}")
                val hash = runCatching {
                    applicationContext.contentResolver.openInputStream(item.uri)?.use {
                        HashUtils.sha256Stream(it)
                    }
                }.getOrNull()
                if (hash != null) {
                    hashedBatch += item to hash
                } else {
                    errors++
                }
            }

            if (hashedBatch.isEmpty()) continue

            val existingOnBox = api.checkHashes(cfg, hashedBatch.map { it.second })
                .getOrDefault(emptySet())

            for ((item, hash) in hashedBatch) {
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

                val resp = api.uploadFile(
                    cfg = cfg,
                    fileUri = item.uri,
                    sourceFolder = item.sourceFolder,
                    fileName = item.fileName,
                    mimeType = item.mimeType,
                    dateTakenMs = item.dateTakenMs,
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
                            if (body.error.contains("заполнена", ignoreCase = true)) {
                                prefs.updateSyncStatus("Стоп: флешка заполнена")
                                notifyUser("HomeCloud", body.error)
                                return Result.success()
                            }
                        }
                    },
                    onFailure = {
                        errors++
                    }
                )
            }
        }

        val summary = "Готово! Загружено: $uploaded, дублей: $duplicates" +
            if (errors > 0) ", ошибок: $errors" else ""
        prefs.updateSyncStatus(summary)
        checkWeeklyReminder(prefs, db)

        return if (errors > 0 && uploaded == 0) Result.retry() else Result.success()
    }

    private suspend fun checkWeeklyReminder(prefs: MobilePrefs, db: com.homecloud.mobile.data.SyncedFileDao) {
        val now = System.currentTimeMillis()
        val weekMs = 7L * 24L * 60L * 60L * 1000L
        if (now - prefs.getLastReminderMs() < weekMs) return

        val cleanable = db.getCleanable()
        if (cleanable.isEmpty()) return

        val gb = cleanable.sumOf { it.sizeBytes } / (1024.0 * 1024.0 * 1024.0)
        notifyUser(
            "Пора очистить телефон",
            "На флешке подтверждено ${cleanable.size} фото/видео (%.2f ГБ). Откройте приложение и удалите по PIN.".format(gb)
        )
        prefs.setLastReminderMs(now)
    }

    private fun notifyUser(title: String, text: String) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "HomeCloud Sync", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() % 10000).toInt(), n)
    }

    companion object {
        private const val CHANNEL_ID = "homecloud_sync"
        private const val PERIODIC_WORK = "homecloud_daily_22"
        private const val IMMEDIATE_WORK = "homecloud_sync_now"

        fun scheduleDaily22(context: Context) {
            val now = Calendar.getInstance()
            val target = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 22)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                if (before(now)) add(Calendar.DAY_OF_MONTH, 1)
            }
            val delayMs = (target.timeInMillis - now.timeInMillis).coerceAtLeast(60_000L)

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()

            val req = PeriodicWorkRequestBuilder<SyncWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }

        fun runNow(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
