package com.briannadoubt.scope.local

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Where a device's private keys are kept, by name. */
interface DeviceKeyStore {
    fun save(secret: ByteArray, name: String)

    /** Null if there are none, as after restoring a backup on another device. */
    fun load(name: String): ByteArray?
    fun delete(name: String)
}

/**
 * Encrypts the keys with one that never leaves the Android Keystore. [folder] must stay out
 * of backups, though without that key what is in it is of no use to another device.
 */
class KeystoreDeviceKeys(private val folder: File) : DeviceKeyStore {
    private val keystore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun file(name: String) = File(folder, "$name.keys")
    private fun alias(name: String) = "scope.device-keys.$name"

    override fun save(secret: ByteArray, name: String) {
        folder.mkdirs()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey(name) ?: newWrappingKey(name))
        file(name).writeWhole(cipher.iv + cipher.doFinal(secret))
    }

    override fun load(name: String): ByteArray? {
        val key = wrappingKey(name) ?: return null
        val bytes = file(name).takeIf { it.exists() }?.readBytes() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, IV_SIZE))
        return cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE)
    }

    override fun delete(name: String) {
        keystore.deleteEntry(alias(name))
        file(name).delete()
    }

    private fun wrappingKey(name: String) = keystore.getKey(alias(name), null) as? SecretKey

    private fun newWrappingKey(name: String): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias(name), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    private companion object {
        const val IV_SIZE = 12
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
