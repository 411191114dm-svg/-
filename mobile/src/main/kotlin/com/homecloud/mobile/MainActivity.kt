package com.homecloud.mobile

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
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
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.homecloud.mobile.data.BoxConnectionConfig
import com.homecloud.mobile.data.CustomFolderSource
import com.homecloud.mobile.data.MobilePrefs
import com.homecloud.mobile.data.SyncedFileDb
import com.homecloud.mobile.data.SyncedFileEntity
import com.homecloud.mobile.net.BoxApiClient
import com.homecloud.mobile.sync.SyncWorker
import com.homecloud.mobile.ui.QrScannerScreen
import com.homecloud.shared.ApiHeaders
import com.homecloud.shared.CloudFileDto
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

        SyncWorker.scheduleDaily22(this)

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

    var selectedTab by remember { mutableIntStateOf(0) }
    var showQrScanner by remember { mutableStateOf(false) }
    var showPinDeleteDialog by remember { mutableStateOf(false) }
    var pendingDeleteUris by remember { mutableStateOf<List<String>>(emptyList()) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    LaunchedEffect(Unit) {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_VIDEO)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (perms.isNotEmpty()) {
            permissionLauncher.launch(perms.toTypedArray())
        }
    }

    val deleteRequestLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            scope.launch {
                db.syncedFiles().deleteByUris(pendingDeleteUris)
                pendingDeleteUris = emptyList()
                Toast.makeText(context, "Файлы удалены с телефона", Toast.LENGTH_SHORT).show()
            }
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
                    lastSyncMs = lastSyncMs,
                    lastStatus = lastStatus,
                    totalSynced = totalSynced,
                    cleanableFiles = cleanableFiles,
                    onSyncNow = {
                        scope.launch { prefs.updateSyncStatus("Запуск синхронизации...") }
                        SyncWorker.runNow(context)
                        Toast.makeText(context, "Синхронизация запущена", Toast.LENGTH_SHORT).show()
                    },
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
                    onToggleAutoSync = {
                        scope.launch {
                            prefs.setAutoSync(it)
                            if (it) SyncWorker.scheduleDaily22(context)
                        }
                    },
                    onSavePhoneName = { scope.launch { prefs.setPhoneName(it) } },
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
                            val uris = cleanableFiles.map { Uri.parse(it.localUri) }
                            val rawUris = cleanableFiles.map { it.localUri }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                pendingDeleteUris = rawUris
                                val pi = MediaStore.createDeleteRequest(context.contentResolver, uris)
                                deleteRequestLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                            } else {
                                withContext(Dispatchers.IO) {
                                    uris.forEach { u -> runCatching { context.contentResolver.delete(u, null, null) } }
                                }
                                db.syncedFiles().deleteByUris(rawUris)
                                Toast.makeText(context, "Удалено: ${uris.size}", Toast.LENGTH_SHORT).show()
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
    lastSyncMs: Long,
    lastStatus: String,
    totalSynced: Int,
    cleanableFiles: List<SyncedFileEntity>,
    onSyncNow: () -> Unit,
    onOpenQr: () -> Unit,
    onDeleteClick: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("HomeCloud Photo", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (config.isPaired) "ТВ-бокс: ${config.host}:${config.port}" else "ТВ-бокс не привязан",
                    fontWeight = FontWeight.SemiBold
                )
                Text("Статус: $lastStatus")
                if (lastSyncMs > 0) {
                    val fmt = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(lastSyncMs))
                    Text("Последняя проверка: $fmt")
                }
                Text("Всего подтверждено на флешке: $totalSynced")
            }
        }

        if (!config.isPaired) {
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
                Button(
                    onClick = onDeleteClick,
                    enabled = cleanableFiles.isNotEmpty() && config.isPaired,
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
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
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
                Column {
                    Text("Камера (DCIM/Camera)", fontWeight = FontWeight.SemiBold)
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
    var files by remember { mutableStateOf<List<CloudFileDto>>(emptyList()) }
    var statusText by remember { mutableStateOf("") }

    fun load() {
        if (!config.isPaired) return
        scope.launch {
            statusText = "Загрузка..."
            api.listFiles(config, query = query).fold(
                onSuccess = {
                    files = it.files
                    statusText = "Найдено: ${it.total}"
                },
                onFailure = { statusText = "ТВ-бокс недоступен (нужен домашний Wi-Fi)" }
            )
        }
    }

    LaunchedEffect(config, query) { load() }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Поиск по имени или пути") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = { load() }) { Text("Обновить") }
        }
        if (statusText.isNotBlank()) Text(statusText, style = MaterialTheme.typography.bodySmall)

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(files, key = { it.id }) { file ->
                Card(
                    onClick = {
                        scope.launch {
                            val ok = downloadFileToDownloads(context, api, config, file)
                            Toast.makeText(
                                context,
                                if (ok) "Скачано: ${file.fileName}" else "Ошибка скачивания",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                ) {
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
    var phoneName by remember(config.phoneName) { mutableStateOf(config.phoneName) }
    var host by remember(config.host) { mutableStateOf(config.host) }
    var token by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Настройки", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Авто-выгрузка каждый день в 22:00 (Wi-Fi)")
            Switch(checked = autoSync, onCheckedChange = onToggleAutoSync)
        }

        OutlinedTextField(
            value = phoneName,
            onValueChange = { phoneName = it },
            label = { Text("Имя этого телефона (папка на флешке)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Button(onClick = { onSavePhoneName(phoneName) }) { Text("Сохранить имя") }

        Spacer(Modifier.height(8.dp))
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
            enabled = host.isNotBlank() && token.isNotBlank()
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

private suspend fun downloadFileToDownloads(
    context: android.content.Context,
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
