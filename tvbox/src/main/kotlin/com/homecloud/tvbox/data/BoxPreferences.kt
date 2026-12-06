package com.homecloud.tvbox.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.homecloud.shared.HashUtils
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.boxDataStore by preferencesDataStore(name = "box_prefs")

class BoxPreferences(private val context: Context) {
    private object Keys {
        val USB_TREE_URI = stringPreferencesKey("usb_tree_uri")
        val PIN_HASH = stringPreferencesKey("pin_hash")
        val PIN_SALT = stringPreferencesKey("pin_salt")
        val PAIRING_TOKEN = stringPreferencesKey("pairing_token")
        val DUPLICATES_SKIPPED = longPreferencesKey("duplicates_skipped")
    }

    val usbTreeUri: Flow<String?> = context.boxDataStore.data.map { it[Keys.USB_TREE_URI] }
    val duplicatesSkipped: Flow<Long> = context.boxDataStore.data.map { it[Keys.DUPLICATES_SKIPPED] ?: 0L }
    val pinConfigured: Flow<Boolean> = context.boxDataStore.data.map { !it[Keys.PIN_HASH].isNullOrEmpty() }

    suspend fun getUsbTreeUri(): String? = usbTreeUri.first()

    suspend fun setUsbTreeUri(uri: String) {
        context.boxDataStore.edit { it[Keys.USB_TREE_URI] = uri }
    }

    suspend fun getOrCreatePairingToken(): String {
        val existing = context.boxDataStore.data.first()[Keys.PAIRING_TOKEN]
        if (!existing.isNullOrEmpty()) return existing
        val created = UUID.randomUUID().toString().replace("-", "").take(16)
        context.boxDataStore.edit { it[Keys.PAIRING_TOKEN] = created }
        return created
    }

    suspend fun rotatePairingToken(): String {
        val created = UUID.randomUUID().toString().replace("-", "").take(16)
        context.boxDataStore.edit { it[Keys.PAIRING_TOKEN] = created }
        return created
    }

    suspend fun setPin(pin: String) {
        val salt = UUID.randomUUID().toString().take(12)
        val hash = HashUtils.hashPin(pin, salt)
        context.boxDataStore.edit {
            it[Keys.PIN_SALT] = salt
            it[Keys.PIN_HASH] = hash
        }
    }

    suspend fun verifyPin(pin: String): Boolean {
        val prefs = context.boxDataStore.data.first()
        val salt = prefs[Keys.PIN_SALT] ?: return false
        val expected = prefs[Keys.PIN_HASH] ?: return false
        return HashUtils.hashPin(pin, salt) == expected
    }

    suspend fun isPinConfigured(): Boolean = pinConfigured.first()

    suspend fun incrementDuplicatesSkipped() {
        context.boxDataStore.edit {
            it[Keys.DUPLICATES_SKIPPED] = (it[Keys.DUPLICATES_SKIPPED] ?: 0L) + 1L
        }
    }

    suspend fun getDuplicatesSkipped(): Long = duplicatesSkipped.first()
}
