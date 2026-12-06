package com.homecloud.tvbox

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.homecloud.shared.ApiHeaders
import com.homecloud.shared.PairingQrPayload
import com.homecloud.tvbox.data.BoxDatabase
import com.homecloud.tvbox.data.BoxPreferences
import com.homecloud.tvbox.service.BoxForegroundService
import com.homecloud.tvbox.storage.UsbSpaceInfo
import com.homecloud.tvbox.storage.UsbStorageManager
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.Q) {
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ),
                1001
            )
        }
        BoxForegroundService.start(this)

        val db = BoxDatabase.get(this)
        val prefs = BoxPreferences(this)
        val usbManager = UsbStorageManager(this)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TvBoxDashboard(
                    db = db,
                    prefs = prefs,
                    usbManager = usbManager,
                    onPersistUri = { uri ->
                        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        contentResolver.takePersistableUriPermission(uri, flags)
                    }
                )
            }
        }
    }
}

@Composable
private fun TvBoxDashboard(
    db: BoxDatabase,
    prefs: BoxPreferences,
    usbManager: UsbStorageManager,
    onPersistUri: (android.net.Uri) -> Unit
) {
    val scope = rememberCoroutineScope()
    val usbUri by prefs.usbTreeUri.collectAsState(initial = null)
    val fileCount by db.storedFiles().observeCount().collectAsState(initial = 0L)
    val dupCount by prefs.duplicatesSkipped.collectAsState(initial = 0L)
    val pinConfigured by prefs.pinConfigured.collectAsState(initial = false)
    val devices by db.pairedDevices().observeAll().collectAsState(initial = emptyList())
    val logs by db.transferLogs().observeRecent().collectAsState(initial = emptyList())

    var pairingToken by remember { mutableStateOf("") }
    var showPinDialog by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        pairingToken = prefs.getOrCreatePairingToken()
        while (true) {
            kotlinx.coroutines.delay(5_000L)
            refreshTick++
        }
    }

    val usbSpace: UsbSpaceInfo = remember(usbUri, fileCount, refreshTick) {
        usbManager.getSpaceInfo(usbUri)
    }

    val localIp = remember(refreshTick) { getLocalIpv4Address() ?: "0.0.0.0" }
    val qrBitmap = remember(localIp, pairingToken) {
        if (pairingToken.isBlank()) null
        else generateQrBitmap(
            Json.encodeToString(
                PairingQrPayload(host = localIp, port = ApiHeaders.DEFAULT_PORT, token = pairingToken)
            )
        )
    }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            onPersistUri(uri)
            scope.launch { prefs.setUsbTreeUri(uri.toString()) }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF101318))
            .padding(24.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // Left column: Status + Controls + QR
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "HomeCloud TV Box",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )

            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2028))) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (usbSpace.ready) "Флешка подключена" else "Флешка НЕ выбрана / отключена",
                        color = if (usbSpace.ready) Color(0xFF4ADE80) else Color(0xFFF87171),
                        fontWeight = FontWeight.SemiBold
                    )
                    if (usbSpace.ready && usbSpace.totalBytes > 0) {
                        val freeGb = usbSpace.freeBytes / (1024.0 * 1024.0 * 1024.0)
                        val totalGb = usbSpace.totalBytes / (1024.0 * 1024.0 * 1024.0)
                        Text(
                            text = "Свободно: %.1f ГБ из %.1f ГБ".format(freeGb, totalGb),
                            color = Color.LightGray
                        )
                    }
                    Text(text = "Сохранено файлов: $fileCount  |  Дублей пропущено: $dupCount", color = Color.LightGray)
                    Text(text = "Адрес в сети: $localIp:${ApiHeaders.DEFAULT_PORT}", color = Color(0xFF93C5FD))
                    Text(
                        text = if (pinConfigured) "PIN на удаление: задан" else "PIN на удаление: НЕ задан",
                        color = if (pinConfigured) Color(0xFF4ADE80) else Color(0xFFFBBF24)
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { folderPicker.launch(null) }) {
                    Text(if (usbSpace.ready) "Сменить флешку" else "Выбрать флешку")
                }
                OutlinedButton(onClick = { showPinDialog = true }) {
                    Text(if (pinConfigured) "Сменить PIN" else "Задать PIN")
                }
            }

            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2028))) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    if (qrBitmap != null) {
                        Box(
                            modifier = Modifier
                                .size(150.dp)
                                .background(Color.White, RoundedCornerShape(8.dp))
                                .padding(6.dp)
                        ) {
                            Image(
                                bitmap = qrBitmap.asImageBitmap(),
                                contentDescription = "QR для привязки телефона",
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Привязка телефона", fontWeight = FontWeight.SemiBold, color = Color.White)
                        Text(
                            "Откройте приложение на телефоне и отсканируйте QR-код в домашнем Wi-Fi.",
                            color = Color.LightGray,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "Токен: $pairingToken",
                            color = Color(0xFF93C5FD),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        // Right column: Paired devices + Transfer logs
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2028))) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Телефоны (${devices.size})", fontWeight = FontWeight.SemiBold, color = Color.White)
                    Spacer(Modifier.height(8.dp))
                    if (devices.isEmpty()) {
                        Text("Пока нет привязанных телефонов", color = Color.Gray)
                    } else {
                        devices.forEach { d ->
                            val syncText = if (d.lastSyncMs > 0) formatTime(d.lastSyncMs) else "ещё не было"
                            Text("${d.phoneName} — последняя выгрузка: $syncText", color = Color.LightGray)
                        }
                    }
                }
            }

            Card(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2028))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Журнал операций", fontWeight = FontWeight.SemiBold, color = Color.White)
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(logs) { log ->
                            Text(
                                text = "[${formatTime(log.timestampMs)}] ${log.phoneName}: ${log.message}",
                                color = if (log.isError) Color(0xFFF87171) else Color.LightGray,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }

    if (showPinDialog) {
        PinSetupDialog(
            onDismiss = { showPinDialog = false },
            onSave = { newPin ->
                scope.launch {
                    prefs.setPin(newPin)
                    showPinDialog = false
                }
            }
        )
    }
}

@Composable
private fun PinSetupDialog(onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Единый PIN на удаление") },
        text = {
            OutlinedTextField(
                value = pin,
                onValueChange = { if (it.length <= 8) pin = it },
                label = { Text("Введите PIN (4–8 символов)") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true
            )
        },
        confirmButton = {
            Button(enabled = pin.length >= 4, onClick = { onSave(pin) }) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

private fun generateQrBitmap(content: String, size: Int = 360): Bitmap? = try {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
    Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565).apply {
        for (x in 0 until size) {
            for (y in 0 until size) {
                setPixel(x, y, if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE)
            }
        }
    }
} catch (_: Exception) {
    null
}

private fun getLocalIpv4Address(): String? = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
        ?.hostAddress
} catch (_: Exception) {
    null
}

private fun formatTime(ms: Long): String =
    SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(ms))
