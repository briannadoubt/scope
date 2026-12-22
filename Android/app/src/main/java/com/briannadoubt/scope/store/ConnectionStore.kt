package com.briannadoubt.scope.store

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import com.briannadoubt.scope.model.HubJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SavedConnection(
    val baseUrl: String,
    val token: String? = null,
    val workspaceId: String? = null,
    /** Set when the hub was paired: the client certificate signs in, and there is no token. */
    val pairedHubId: String? = null,
    /** The authority that must have signed the hub's certificate, for a hub that makes its own. */
    val caFingerprint: String? = null,
)

/** A small string store, so saving can be tested off a device. */
interface KeyValues {
    operator fun get(key: String): String?
    operator fun set(key: String, value: String?)
}

class PreferenceValues(private val preferences: SharedPreferences) : KeyValues {
    override fun get(key: String) = preferences.getString(key, null)
    override fun set(key: String, value: String?) = preferences.edit { if (value == null) remove(key) else putString(key, value) }
}

interface SecretStore {
    var token: String?
}

/** Remembers the last hub. The API key goes to [secrets], never into [values]. */
class ConnectionStore(private val values: KeyValues, private val secrets: SecretStore) {

    @Serializable
    private data class Stored(
        val baseUrl: String,
        val workspaceId: String? = null,
        val pairedHubId: String? = null,
        val caFingerprint: String? = null,
    )

    fun save(connection: SavedConnection) {
        values[KEY] = HubJson.encodeToString(Stored(connection.baseUrl, connection.workspaceId, connection.pairedHubId, connection.caFingerprint))
        secrets.token = connection.token?.takeIf { it.isNotEmpty() }
    }

    fun load(): SavedConnection? {
        val stored = values[KEY]?.let { runCatching { HubJson.decodeFromString<Stored>(it) }.getOrNull() } ?: return null
        return SavedConnection(stored.baseUrl, secrets.token, stored.workspaceId, stored.pairedHubId, stored.caFingerprint)
    }

    fun updateWorkspace(id: String?) {
        val stored = values[KEY]?.let { runCatching { HubJson.decodeFromString<Stored>(it) }.getOrNull() } ?: return
        values[KEY] = HubJson.encodeToString(stored.copy(workspaceId = id))
    }

    fun clear() {
        values[KEY] = null
        secrets.token = null
    }

    private companion object { const val KEY = "connection" }
}

/** Encrypts the API key with a key that never leaves the Android Keystore. */
class KeystoreSecretStore(private val values: KeyValues) : SecretStore {
    override var token: String?
        get() {
            val saved = values[KEY] ?: return null
            return runCatching {
                val bytes = Base64.getDecoder().decode(saved)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_SIZE))
                cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE).decodeToString()
            }.getOrNull() // The key is gone, for example after a restore. The user signs in again.
        }
        set(value) {
            values[KEY] = value?.let {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key())
                Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(it.toByteArray()))
            }
        }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    private companion object {
        const val KEY = "token"
        const val ALIAS = "scope.token"
        const val IV_SIZE = 12
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
