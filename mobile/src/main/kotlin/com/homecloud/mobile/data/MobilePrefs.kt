package com.homecloud.mobile.data

import android.content.Context
import android.os.Build
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.homecloud.shared.ApiHeaders
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.mobileDataStore by preferencesDataStore(name = "mobile_prefs")

@Serializable
data class CustomFolderSource(
    val treeUri: String,
    val label: String,
    val cleanable: Boolean = false
)

data class BoxConnectionConfig(
    val host: String,
    val port: Int,
    val authToken: String,
    val phoneName: String
) {
    val isPaired: Boolean get() = host.isNotBlank() && authToken.isNotBlank()
    val baseUrl: String get() = "http://$host:$port"
}

class MobilePrefs(private val context: Context) {
    private object Keys {
        val BOX_HOST = stringPreferencesKey("box_host")
        val BOX_PORT = intPreferencesKey("box_port")
        val AUTH_TOKEN = stringPreferencesKey("auth_token")
        val PHONE_NAME = stringPreferencesKey("phone_name")
        val AUTO_SYNC = booleanPreferencesKey("auto_sync")
        val CAMERA_ENABLED = booleanPreferencesKey("camera_enabled")
        val CUSTOM_FOLDERS = stringPreferencesKey("custom_folders")
        val LAST_SYNC_MS = longPreferencesKey("last_sync_ms")
        val LAST_SYNC_STATUS = stringPreferencesKey("last_sync_status")
        val LAST_REMINDER_MS = longPreferencesKey("last_reminder_ms")
    }

    val config: Flow<BoxConnectionConfig> = context.mobileDataStore.data.map { prefs ->
        BoxConnectionConfig(
            host = prefs[Keys.BOX_HOST].orEmpty(),
            port = prefs[Keys.BOX_PORT] ?: ApiHeaders.DEFAULT_PORT,
            authToken = prefs[Keys.AUTH_TOKEN].orEmpty(),
            phoneName = prefs[Keys.PHONE_NAME] ?: Build.MODEL.ifBlank { "Android" }
        )
    }

    val autoSyncEnabled: Flow<Boolean> = context.mobileDataStore.data.map { it[Keys.AUTO_SYNC] ?: true }
    val cameraEnabled: Flow<Boolean> = context.mobileDataStore.data.map { it[Keys.CAMERA_ENABLED] ?: true }
    val lastSyncMs: Flow<Long> = context.mobileDataStore.data.map { it[Keys.LAST_SYNC_MS] ?: 0L }
    val lastSyncStatus: Flow<String> = context.mobileDataStore.data.map { it[Keys.LAST_SYNC_STATUS] ?: "Ещё не запускалась" }

    val customFolders: Flow<List<CustomFolderSource>> = context.mobileDataStore.data.map { prefs ->
        val raw = prefs[Keys.CUSTOM_FOLDERS].orEmpty()
        if (raw.isBlank()) emptyList()
        else runCatching { Json.decodeFromString<List<CustomFolderSource>>(raw) }.getOrDefault(emptyList())
    }

    suspend fun getConfig(): BoxConnectionConfig = config.first()
    suspend fun isAutoSyncEnabled(): Boolean = autoSyncEnabled.first()
    suspend fun isCameraEnabled(): Boolean = cameraEnabled.first()
    suspend fun getCustomFolders(): List<CustomFolderSource> = customFolders.first()

    suspend fun savePairing(host: String, port: Int, authToken: String) {
        context.mobileDataStore.edit {
            it[Keys.BOX_HOST] = host
            it[Keys.BOX_PORT] = port
            it[Keys.AUTH_TOKEN] = authToken
        }
    }

    suspend fun updateBoxAddress(host: String, port: Int) {
        context.mobileDataStore.edit {
            it[Keys.BOX_HOST] = host
            it[Keys.BOX_PORT] = port
        }
    }

    suspend fun setPhoneName(name: String) {
        context.mobileDataStore.edit { it[Keys.PHONE_NAME] = name.trim() }
    }

    suspend fun setAutoSync(enabled: Boolean) {
        context.mobileDataStore.edit { it[Keys.AUTO_SYNC] = enabled }
    }

    suspend fun setCameraEnabled(enabled: Boolean) {
        context.mobileDataStore.edit { it[Keys.CAMERA_ENABLED] = enabled }
    }

    suspend fun addCustomFolder(folder: CustomFolderSource) {
        val current = getCustomFolders().filterNot { it.treeUri == folder.treeUri } + folder
        context.mobileDataStore.edit { it[Keys.CUSTOM_FOLDERS] = Json.encodeToString(current) }
    }

    suspend fun removeCustomFolder(treeUri: String) {
        val current = getCustomFolders().filterNot { it.treeUri == treeUri }
        context.mobileDataStore.edit { it[Keys.CUSTOM_FOLDERS] = Json.encodeToString(current) }
    }

    suspend fun toggleFolderCleanable(treeUri: String) {
        val current = getCustomFolders().map {
            if (it.treeUri == treeUri) it.copy(cleanable = !it.cleanable) else it
        }
        context.mobileDataStore.edit { it[Keys.CUSTOM_FOLDERS] = Json.encodeToString(current) }
    }

    suspend fun updateSyncStatus(status: String) {
        context.mobileDataStore.edit {
            it[Keys.LAST_SYNC_MS] = System.currentTimeMillis()
            it[Keys.LAST_SYNC_STATUS] = status
        }
    }

    suspend fun getLastReminderMs(): Long = context.mobileDataStore.data.first()[Keys.LAST_REMINDER_MS] ?: 0L

    suspend fun setLastReminderMs(ms: Long) {
        context.mobileDataStore.edit { it[Keys.LAST_REMINDER_MS] = ms }
    }
}
