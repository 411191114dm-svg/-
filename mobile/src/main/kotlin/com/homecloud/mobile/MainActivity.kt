package com.homecloud.mobile

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.homecloud.mobile.data.BoxConnectionConfig
import com.homecloud.mobile.data.CustomFolderSource
import com.homecloud.mobile.data.MobilePrefs
import com.homecloud.mobile.data.SyncedFileDb
import com.homecloud.mobile.data.SyncedFileEntity
import com.homecloud.mobile.net.BoxApiClient
import com.homecloud.mobile.sync.MediaScanner
import com.homecloud.mobile.sync.SyncEngine
import com.homecloud.mobile.sync.SyncProgress
import com.homecloud.mobile.sync.SyncWorker
import com.homecloud.mobile.ui.QrScannerScreen
import com.homecloud.shared.ApiHeaders
import com.homecloud.shared.CloudFileDto
import com.homecloud.shared.HealthResponse
import com.homecloud.shared.PairingQrPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = MobilePrefs(this)
        val db = SyncedFileDb.get(this)
        val api = BoxApiClient(this)

        lifecycleScope.launch {
            if (prefs.isAutoSyncEnabled()) {
                SyncWorker.scheduleDaily22(this@MainActivity)
            }
        }

        setContent {
            MaterialTheme {
                HomeCloudMobileApp(prefs = prefs, db = db, api = api)
            }
        }
    }
}

@Composable
private fun HomeCloudMobileApp(
    prefs: MobilePrefs,
    db: SyncedFileDb,
    api: BoxApiClient
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val config by prefs.config.collectAsState(initial = BoxConnectionConfig("", 8080, "", "Android"))
    val autoSync by prefs.autoSyncEnabled.collectAsState(initial = true)
    val cameraEnabled by prefs.cameraEnabled.collectAsState(initial = true)
    val customFolders by prefs.customFolders.collectAsState(initial = emptyList())
    val lastSyncMs by prefs.lastSyncMs.collectAsState(initial = 0L)
    val lastStatus by prefs.lastSyncStatus.collectAsState(initial = "")
    val cleanableFiles by db.syncedFiles().observeCleanable().collectAsState(initial = emptyList())
    val totalSynced by db.syncedFiles().observeTotalCount().collectAsState(initial = 0)
    val syncProgress by SyncEngine.progress.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var showQrScanner by remember { mutableStateOf(false) }
    var showPinDeleteDialog by remember { mutableStateOf(false) }
    var pendingDeleteBatch by remember { mutableStateOf<List<String>>(emptyList()) }
    var hasMediaPerm by remember { mutableStateOf(MediaScanner.hasMediaPermission(context)) }
    var boxHealth by remember { mutableStateOf<HealthResponse?>(null) }

    fun requiredMediaPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }.toTypedArray()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasMediaPerm = MediaScanner.hasMediaPermission(context)
    }

    LaunchedEffect(Unit) {
        val missing = requiredMediaPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    LaunchedEffect(config.host, config.port, selectedTab, syncProgress.isRunning) {
        if (config.isPaired && selectedTab == 0) {
            boxHealth = api.health(config.host, config.port).getOrNull()
        }
    }

    val deleteRequestLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            scope.launch {
                val deletedCount = pendingDeleteBatch.size
                db.syncedFiles().deleteByUris(pendingDeleteBatch)
                pendingDeleteBatch = emptyList()
                Toast.makeText(context, "Удалено файлов: $deletedCount", Toast.LENGTH_SHORT).show()
            }
        } else {
            pendingDeleteBatch = emptyList()
        }
    }

    if (showQrScanner) {
        QrScannerScreen(
            onScanned = { raw ->
                showQrScanner = false
                scope.launch {
                    val payload = runCatching { Json.decodeFromString<PairingQrPayload>(raw) }.getOrNull()
                    if (payload == null) {
                        Toast.makeText(context, "Неверный QR-код", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    api.pair(payload.host, payload.port, config.phoneName, payload.token).fold(
                        onSuccess = { resp ->
                            if (resp.ok) {
                                prefs.savePairing(payload.host, payload.port, resp.authToken)
                                Toast.makeText(context, "Привязано к ТВ-боксу!", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, resp.error, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onFailure = {
                            Toast.makeText(context, "Бокс недоступен: ${it.message}", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            },
            onCancel = { showQrScanner = false }
        )
        return
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Home, contentDescription = null) },
                    label = { Text("Главная") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Folder, contentDescription = null) },
                    label = { Text("Папки") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Cloud, contentDescription = null) },
                    label = { Text("Облако") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    label = { Text("Настройки") }
                )
            }
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                0 -> HomeTab(
                    config = config,
                    boxHealth = boxHealth,
                    hasMediaPerm = hasMediaPerm,
                    cameraEnabled = cameraEnabled,
                    syncProgress = syncProgress,
                    lastSyncMs = lastSyncMs,
                    lastStatus = lastStatus,
                    totalSynced = totalSynced,
                    cleanableFiles = cleanableFiles,
                    onRequestMediaPerm = { permissionLauncher.launch(requiredMediaPermissions()) },
                    onSyncNow = { SyncEngine.startManualSync(context) },
                    onCancelSync = { SyncEngine.cancelManualSync() },
                    onOpenQr = { showQrScanner = true },
                    onDeleteClick = { showPinDeleteDialog = true }
                )
                1 -> FoldersTab(
                    cameraEnabled = cameraEnabled,
                    customFolders = customFolders,
                    onToggleCamera = { scope.launch { prefs.setCameraEnabled(it) } },
                    onAddFolder = { uri, label ->
                        scope.launch {
                            prefs.addCustomFolder(CustomFolderSource(uri.toString(), label, cleanable = false))
                        }
                    },
                    onToggleCleanable = { uri -> scope.launch { prefs.toggleFolderCleanable(uri) } },
                    onRemoveFolder = { uri -> scope.launch { prefs.removeCustomFolder(uri) } }
                )
                2 -> CloudBrowserTab(config = config, api = api)
                3 -> SettingsTab(
                    config = config,
                    autoSync = autoSync,
                    onToggleAutoSync = { enabled ->
                        scope.launch {
                            prefs.setAutoSync(enabled)
                            if (enabled) SyncWorker.scheduleDaily22(context)
                            else SyncWorker.cancelDaily22(context)
                        }
                    },
                    onSavePhoneName = {
                        scope.launch {
                            prefs.setPhoneName(it)
                            Toast.makeText(context, "Имя сохранено", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onOpenQr = { showQrScanner = true },
                    onManualPair = { host, port, token ->
                        scope.launch {
                            api.pair(host, port, config.phoneName, token).fold(
                                onSuccess = { resp ->
                                    if (resp.ok) {
                                        prefs.savePairing(host, port, resp.authToken)
                                        Toast.makeText(context, "Привязано!", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, resp.error, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                onFailure = { Toast.makeText(context, "Ошибка: ${it.message}", Toast.LENGTH_SHORT).show() }
                            )
                        }
                    }
                )
            }
        }
    }

    if (showPinDeleteDialog) {
        PinDeleteDialog(
            fileCount = cleanableFiles.size,
            totalBytes = cleanableFiles.sumOf { it.sizeBytes },
            onDismiss = { showPinDeleteDialog = false },
            onConfirmPin = { pin ->
                scope.launch {
                    val verify = api.verifyPin(config, pin)
                    verify.fold(
                        onSuccess = { resp ->
                            if (!resp.valid) {
                                Toast.makeText(context, resp.message, Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                            showPinDeleteDialog = false

                            // Partition SAF vs MediaStore URIs and prune already-deleted Gallery items
                            val (staleUris, safItems, mediaStoreItems) = withContext(Dispatchers.IO) {
                                val stale = mutableListOf<String>()
                                val saf = mutableListOf<SyncedFileEntity>()
                                val media = mutableListOf<SyncedFileEntity>()
                                for (entity in cleanableFiles) {
                                    val u = Uri.parse(entity.localUri)
                                    if (u.authority == MediaStore.AUTHORITY) {
                                        if (uriExists(context, u)) media += entity else stale += entity.localUri
                                    } else {
                                        saf += entity
                                    }
                                }
                                Triple(stale, saf, media)
                            }

                            if (staleUris.isNotEmpty()) {
                                db.syncedFiles().deleteByUris(staleUris)
                            }

                            // Delete SAF files directly via DocumentFile
                            if (safItems.isNotEmpty()) {
                                val deletedSaf = withContext(Dispatchers.IO) {
                                    safItems.filter { item ->
                                        val doc = DocumentFile.fromSingleUri(context, Uri.parse(item.localUri))
                                        doc == null || !doc.exists() || doc.delete()
                                    }.map { it.localUri }
                                }
                                if (deletedSaf.isNotEmpty()) {
                                    db.syncedFiles().deleteByUris(deletedSaf)
                                }
                            }

                            // Delete MediaStore files in safe batches (max 200 per Binder call)
                            if (mediaStoreItems.isNotEmpty()) {
                                val batch = mediaStoreItems.take(200)
                                val uris = batch.map { Uri.parse(it.localUri) }
                                val rawUris = batch.map { it.localUri }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    pendingDeleteBatch = rawUris
                                    val pi = MediaStore.createDeleteRequest(context.contentResolver, uris)
                                    deleteRequestLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                                } else {
                                    withContext(Dispatchers.IO) {
                                        uris.forEach { u -> runCatching { context.contentResolver.delete(u, null, null) } }
                                    }
                                    db.syncedFiles().deleteByUris(rawUris)
                                    Toast.makeText(context, "Удалено: ${uris.size}", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                Toast.makeText(context, "Очистка завершена", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onFailure = {
                            Toast.makeText(context, "ТВ-бокс недоступен для проверки PIN", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        )
    }
}

@Composable
private fun HomeTab(
    config: BoxConnectionConfig,
    boxHealth: HealthResponse?,
    hasMediaPerm: Boolean,
    cameraEnabled: Boolean,
    syncProgress: SyncProgress,
    lastSyncMs: Long,
    lastStatus: String,
    totalSynced: Int,
    cleanableFiles: List<SyncedFileEntity>,
    onRequestMediaPerm: () -> Unit,
    onSyncNow: () -> Unit,
    onCancelSync: () -> Unit,
    onOpenQr: () -> Unit,
    onDeleteClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("HomeCloud Photo", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        if (cameraEnabled && !hasMediaPerm) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF3C7))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Нет доступа к фото и видео камеры",
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF92400E)
                    )
                    Button(onClick = onRequestMediaPerm, modifier = Modifier.fillMaxWidth()) {
                        Text("Разрешить доступ к фото и видео")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (config.isPaired) "ТВ-бокс: ${config.host}:${config.port}" else "ТВ-бокс не привязан",
                    fontWeight = FontWeight.SemiBold
                )
                if (config.isPaired) {
                    val boxLine = when {
                        boxHealth == null -> "Проверка связи с боксом..."
                        !boxHealth.usbReady -> "Бокс онлайн, но флешка отключена!"
                        else -> {
                            val freeGb = boxHealth.freeBytes / (1024.0 * 1024.0 * 1024.0)
                            "Бокс онлайн • Свободно на флешке: %.1f ГБ (файлов: ${boxHealth.totalFiles})".format(freeGb)
                        }
                    }
                    Text(
                        text = boxLine,
                        color = if (boxHealth?.usbReady == true) Color(0xFF15803D) else Color(0xFFB45309),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text("Статус: $lastStatus")
                if (lastSyncMs > 0) {
                    val fmt = SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()).format(Date(lastSyncMs))
                    Text("Обновлено: $fmt", style = MaterialTheme.typography.bodySmall)
                }
                Text("Подтверждено с этого телефона: $totalSynced")
            }
        }

        if (syncProgress.isRunning) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Идёт выгрузка на флешку...", fontWeight = FontWeight.SemiBold)
                    if (syncProgress.total > 0) {
                        LinearProgressIndicator(
                            progress = { (syncProgress.processed.toFloat() / syncProgress.total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            "Файл ${syncProgress.processed} из ${syncProgress.total} • Новых: ${syncProgress.uploaded} • Дублей: ${syncProgress.duplicates}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (syncProgress.currentFile.isNotBlank()) {
                        Text(syncProgress.currentFile, maxLines = 1, style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(onClick = onCancelSync, modifier = Modifier.fillMaxWidth()) {
                        Text("Остановить")
                    }
                }
            }
        } else if (!config.isPaired) {
            Button(onClick = onOpenQr, modifier = Modifier.fillMaxWidth()) {
                Text("Сканировать QR на экране ТВ")
            }
        } else {
            Button(onClick = onSyncNow, modifier = Modifier.fillMaxWidth()) {
                Text("Синхронизировать сейчас")
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val gb = cleanableFiles.sumOf { it.sizeBytes } / (1024.0 * 1024.0 * 1024.0)
                Text("Очистка телефона (раз в неделю)", fontWeight = FontWeight.SemiBold)
                Text("Готово к удалению: ${cleanableFiles.size} файлов (%.2f ГБ)".format(gb))
                if (cleanableFiles.size > 200) {
                    Text(
                        "Удаление выполняется безопасными пачками по 200 файлов",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Button(
                    onClick = onDeleteClick,
                    enabled = cleanableFiles.isNotEmpty() && config.isPaired && !syncProgress.isRunning,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Удалить проверенные по PIN")
                }
            }
        }
    }
}

@Composable
private fun FoldersTab(
    cameraEnabled: Boolean,
    customFolders: List<CustomFolderSource>,
    onToggleCamera: (Boolean) -> Unit,
    onAddFolder: (Uri, String) -> Unit,
    onToggleCleanable: (String) -> Unit,
    onRemoveFolder: (String) -> Unit
) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, flags)
            }.onFailure {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }
            val label = DocumentFile.fromTreeUri(context, uri)?.name ?: "Folder"
            onAddFolder(uri, label)
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Источники фото и видео", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Камера (DCIM)", fontWeight = FontWeight.SemiBold)
                    Text("Очищается при удалении по PIN", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = cameraEnabled, onCheckedChange = onToggleCamera)
            }
        }

        Button(onClick = { picker.launch(null) }, modifier = Modifier.fillMaxWidth()) {
            Text("Добавить папку (WhatsApp, Telegram и др.)")
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(customFolders) { folder ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(folder.label, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (folder.cleanable) "Очищается по PIN" else "Не удалять с телефона",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        TextButton(onClick = { onToggleCleanable(folder.treeUri) }) {
                            Text(if (folder.cleanable) "Очищать" else "Оставлять")
                        }
                        TextButton(onClick = { onRemoveFolder(folder.treeUri) }) {
                            Text("Убрать")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudBrowserTab(config: BoxConnectionConfig, api: BoxApiClient) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var selectedPhone by remember { mutableStateOf("") }
    var phones by remember { mutableStateOf<List<String>>(emptyList()) }
    var files by remember { mutableStateOf<List<CloudFileDto>>(emptyList()) }
    var statusText by remember { mutableStateOf("") }
    var previewFile by remember { mutableStateOf<CloudFileDto?>(null) }

    fun load() {
        if (!config.isPaired) {
            statusText = "Сначала привяжите ТВ-бокс"
            return
        }
        scope.launch {
            statusText = "Загрузка списка..."
            api.listFiles(config, phone = selectedPhone, query = query).fold(
                onSuccess = {
                    files = it.files
                    phones = it.phones
                    statusText = "Файлов на флешке: ${it.total}"
                },
                onFailure = { statusText = "ТВ-бокс недоступен: ${it.message ?: "проверьте Wi-Fi"}" }
            )
        }
    }

    LaunchedEffect(config, query, selectedPhone) { load() }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Поиск (имя или 2026/12)") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { load() }) { Text("Обн.") }
        }

        if (phones.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedPhone.isEmpty(),
                    onClick = { selectedPhone = "" },
                    label = { Text("Все") }
                )
                phones.forEach { p ->
                    FilterChip(
                        selected = selectedPhone == p,
                        onClick = { selectedPhone = p },
                        label = { Text(p) }
                    )
                }
            }
        }

        if (statusText.isNotBlank()) Text(statusText, style = MaterialTheme.typography.bodySmall)

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(files, key = { it.id }) { file ->
                Card(onClick = { previewFile = file }) {
                    Column {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data("${config.baseUrl}/api/v1/files/${file.id}/thumb")
                                .addHeader(ApiHeaders.AUTH_TOKEN, config.authToken)
                                .crossfade(true)
                                .build(),
                            contentDescription = file.fileName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().aspectRatio(1f)
                        )
                        Text(
                            text = file.fileName,
                            maxLines = 1,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(4.dp)
                        )
                    }
                }
            }
        }
    }

    previewFile?.let { file ->
        val dateStr = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(file.dateTakenMs))
        val mb = file.sizeBytes / (1024.0 * 1024.0)
        AlertDialog(
            onDismissRequest = { previewFile = null },
            title = { Text(file.fileName, maxLines = 2) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data("${config.baseUrl}/api/v1/files/${file.id}/thumb")
                            .addHeader(ApiHeaders.AUTH_TOKEN, config.authToken)
                            .build(),
                        contentDescription = file.fileName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth().height(200.dp)
                    )
                    Text("Телефон: ${file.phoneName}")
                    Text("Папка: ${file.sourceFolder}")
                    Text("Дата: $dateStr")
                    Text("Размер: %.2f МБ".format(mb))
                    Text("Путь: ${file.relativePath}", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(onClick = {
                    val target = file
                    previewFile = null
                    scope.launch {
                        Toast.makeText(context, "Скачивание ${target.fileName}...", Toast.LENGTH_SHORT).show()
                        val ok = downloadFileToDownloads(context, api, config, target)
                        Toast.makeText(
                            context,
                            if (ok) "Сохранено в Загрузки/HomeCloud: ${target.fileName}" else "Ошибка скачивания",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }) {
                    Text("Скачать на телефон")
                }
            },
            dismissButton = {
                TextButton(onClick = { previewFile = null }) { Text("Закрыть") }
            }
        )
    }
}

@Composable
private fun SettingsTab(
    config: BoxConnectionConfig,
    autoSync: Boolean,
    onToggleAutoSync: (Boolean) -> Unit,
    onSavePhoneName: (String) -> Unit,
    onOpenQr: () -> Unit,
    onManualPair: (String, Int, String) -> Unit
) {
    val context = LocalContext.current
    var phoneName by remember(config.phoneName) { mutableStateOf(config.phoneName) }
    var host by remember(config.host) { mutableStateOf(config.host) }
    var token by remember { mutableStateOf("") }

    val pm = remember { context.getSystemService(Context.POWER_SERVICE) as PowerManager }
    var ignoringBattery by remember {
        mutableStateOf(pm.isIgnoringBatteryOptimizations(context.packageName))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Настройки", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Авто-выгрузка каждый день в 22:00 (Wi-Fi)", modifier = Modifier.weight(1f))
            Switch(checked = autoSync, onCheckedChange = onToggleAutoSync)
        }

        if (!ignoringBattery) {
            OutlinedButton(
                onClick = {
                    runCatching {
                        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        context.startActivity(i)
                        ignoringBattery = pm.isIgnoringBatteryOptimizations(context.packageName)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Разрешить работу в фоне без экономии заряда")
            }
        }

        OutlinedTextField(
            value = phoneName,
            onValueChange = { phoneName = it },
            label = { Text("Имя этого телефона (папка на флешке)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Button(onClick = { onSavePhoneName(phoneName) }) { Text("Сохранить имя") }

        Spacer(Modifier.height(4.dp))
        Button(onClick = onOpenQr, modifier = Modifier.fillMaxWidth()) {
            Text("Привязать по QR-коду")
        }

        OutlinedTextField(
            value = host,
            onValueChange = { host = it },
            label = { Text("IP ТВ-бокса вручную") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("Токен с экрана ТВ") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedButton(
            onClick = { onManualPair(host.trim(), ApiHeaders.DEFAULT_PORT, token.trim()) },
            enabled = host.isNotBlank() && token.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Подключить вручную")
        }
    }
}

@Composable
private fun PinDeleteDialog(
    fileCount: Int,
    totalBytes: Long,
    onDismiss: () -> Unit,
    onConfirmPin: (String) -> Unit
) {
    var pin by remember { mutableStateOf("") }
    val gb = totalBytes / (1024.0 * 1024.0 * 1024.0)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Удаление проверенных файлов") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Будет удалено $fileCount файлов (%.2f ГБ), подтверждённых на флешке.".format(gb))
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it },
                    label = { Text("Введите единый PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(enabled = pin.length >= 4, onClick = { onConfirmPin(pin) }) {
                Text("Удалить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

private fun uriExists(context: Context, uri: Uri): Boolean = try {
    context.contentResolver.query(
        uri,
        arrayOf(MediaStore.MediaColumns._ID),
        null,
        null,
        null
    )?.use { it.moveToFirst() } == true
} catch (_: Exception) {
    false
}

private suspend fun downloadFileToDownloads(
    context: Context,
    api: BoxApiClient,
    config: BoxConnectionConfig,
    file: CloudFileDto
): Boolean = withContext(Dispatchers.IO) {
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, file.fileName)
        put(MediaStore.Downloads.MIME_TYPE, file.mimeType)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/HomeCloud")
        }
    }
    val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: return@withContext false

    val res = context.contentResolver.openOutputStream(uri)?.use { out ->
        api.downloadToStream(config, file.id, out)
    }
    if (res?.isSuccess == true) true else {
        runCatching { context.contentResolver.delete(uri, null, null) }
        false
    }
}
