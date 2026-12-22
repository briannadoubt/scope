package com.briannadoubt.scope.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.briannadoubt.scope.model.HubJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/** Where paired identities live. Behind an interface so pairing can be tested off a device. */
interface IdentityStore {
    fun isPaired(hubId: String): Boolean

    /** Makes a key for a new pairing. An earlier pairing keeps working until [save] replaces it. */
    fun createKey(hubId: String): KeyPair
    fun save(hubId: String, identity: ClientIdentity)

    /** Drops the key from [createKey] after a pairing that didn't finish. */
    fun discardNewKey(hubId: String)
    fun load(hubId: String): ClientIdentity?
    fun delete(hubId: String)
}

/** Keeps the private key in the Android Keystore, where it can be used but never read. */
class KeystoreIdentityStore : IdentityStore {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    // Each pairing has its own number, so a new one never overwrites one that works.
    private fun keyAlias(hubId: String, number: String) = "scope.identity.$hubId#$number"
    private fun authorityAlias(hubId: String, number: String) = "scope.ca.$hubId#$number"
    private val newKeys = mutableMapOf<String, String>()

    private fun aliases(start: String) = store.aliases().toList().filter { it.startsWith(start) }

    /** The newest finished pairing. The authority is saved last, so it marks one. */
    private fun current(hubId: String): String? =
        aliases(authorityAlias(hubId, "")).map { it.substringAfterLast('#') }.maxByOrNull { it.toLongOrNull() ?: 0 }

    // A Keystore that can't answer has no pairing to offer. The user can pair again.
    override fun isPaired(hubId: String) = runCatching { current(hubId) }.getOrNull() != null

    override fun createKey(hubId: String): KeyPair {
        // The hub signs RSA requests only. TLS makes its own padding, which takes a raw private-key operation.
        val number = System.currentTimeMillis().toString()
        newKeys[hubId] = number
        val spec = KeyGenParameterSpec.Builder(
            keyAlias(hubId, number),
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(2048)
            .setDigests(
                KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512,
            )
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(false)
            .build()
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            .apply { initialize(spec) }.generateKeyPair()
    }

    override fun save(hubId: String, identity: ClientIdentity) {
        val number = checkNotNull(newKeys.remove(hubId)) { "There is no new key to save." }
        store.setKeyEntry(keyAlias(hubId, number), identity.key, null, arrayOf(identity.certificate))
        store.setCertificateEntry(authorityAlias(hubId, number), identity.hubAuthority)
        remove(hubId) { it != number }
    }

    override fun discardNewKey(hubId: String) {
        val number = newKeys.remove(hubId) ?: return
        remove(hubId) { it == number }
    }

    /** Null when there is no pairing, or its key can't be used any more. */
    override fun load(hubId: String): ClientIdentity? = runCatching {
        val number = current(hubId) ?: return null
        val key = store.getKey(keyAlias(hubId, number), null) as? PrivateKey ?: return null
        val certificate = store.getCertificate(keyAlias(hubId, number)) as? X509Certificate ?: return null
        val authority = store.getCertificate(authorityAlias(hubId, number)) as? X509Certificate ?: return null
        ClientIdentity(key, certificate, authority)
    }.getOrNull()

    override fun delete(hubId: String) = remove(hubId) { true }

    private fun remove(hubId: String, which: (String) -> Boolean) =
        (aliases(authorityAlias(hubId, "")) + aliases(keyAlias(hubId, "")))
            .filter { which(it.substringAfterLast('#')) }.forEach(store::deleteEntry)
}

/** Trades a 6-digit code from “scope pair” for a certificate that signs this device in. */
class Pairing(private val identities: IdentityStore) {
    /** The hub whose code was just used. A code works once, so only connecting is left to try again. */
    var justPaired by mutableStateOf<String?>(null)

    @Serializable
    private data class CompleteRequest(
        val code: String,
        @SerialName("csr_pem") val csrPem: String,
        @SerialName("device_name") val deviceName: String,
    )

    @Serializable
    private data class CompleteReply(@SerialName("cert_pem") val certPem: String, @SerialName("ca_pem") val caPem: String)

    suspend fun pair(hub: HubInfo, code: String, deviceName: String): Unit = withContext(Dispatchers.IO) {
        val client = HubClient(hub.baseUrl, null, HubTrust.httpClient(hub.baseUrl, hub.caFingerprint))
        try {
            val keys = identities.createKey(hub.id)
            val body = CompleteRequest(code, certificateRequest(keys, deviceName), deviceName)
            val request = client.request("api/pair/complete")
                .post(HubJson.encodeToString(body).toRequestBody(HubClient.JSON)).build()
            val reply = HubJson.decodeFromString<CompleteReply>(client.http.newCall(request).pairingText())
            val authority = certificate(reply.caPem)
            val certificate = certificate(reply.certPem)
            if (hub.caFingerprint != null && !HubTrust.matches(authority, hub.caFingerprint)) {
                throw HubException.Pairing("The hub's certificate doesn't match the one it announced.")
            }
            certificate.verify(authority.publicKey)
            if (!certificate.publicKey.encoded.contentEquals(keys.public.encoded)) {
                throw HubException.Pairing("The hub signed a different key. Try again with a new code.")
            }
            identities.save(hub.id, ClientIdentity(keys.private, certificate, authority))
            justPaired = hub.id
        } catch (e: Exception) {
            identities.discardNewKey(hub.id)
            if (e is CancellationException || e is HubException || e is java.io.IOException) throw e
            throw HubException.Pairing("Pairing didn't finish. ${e.message.orEmpty()}".trim())
        }
    }

    private suspend fun okhttp3.Call.pairingText(): String = try {
        text()
    } catch (e: HubException.BadStatus) {
        throw HubException.Pairing(
            when (e.code) {
                401 -> "That code is wrong or has expired. Run “scope pair” again for a new one."
                429 -> "Too many attempts. Wait a minute, then try again."
                else -> e.message!!
            },
        )
    }

    companion object {
        /** The hub accepts letters, digits, spaces, dots, dashes and underscores, up to 64. */
        fun cleanDeviceName(name: String): String =
            name.replace(Regex("[^a-zA-Z0-9_\\-. ]"), "").trim().take(64)

        fun certificate(pem: String): X509Certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate

        /** A PKCS#10 certificate request (RFC 2986), signed with SHA-256 and RSA. */
        fun certificateRequest(keys: KeyPair, commonName: String): String {
            val name = sequence(der(0x31, sequence(COMMON_NAME, der(0x0C, commonName.toByteArray()))))
            val version = der(0x02, byteArrayOf(0))
            val attributes = der(0xA0, ByteArray(0))
            val info = sequence(version, name, keys.public.encoded, attributes)
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(keys.private)
                update(info)
                sign()
            }
            val request = sequence(info, sequence(SHA256_WITH_RSA, der(0x05, ByteArray(0))), der(0x03, byteArrayOf(0) + signature))
            val base64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(request)
            return "-----BEGIN CERTIFICATE REQUEST-----\n$base64\n-----END CERTIFICATE REQUEST-----\n"
        }

        private val COMMON_NAME = der(0x06, byteArrayOf(0x55, 0x04, 0x03)) // 2.5.4.3
        private val SHA256_WITH_RSA = // 1.2.840.113549.1.1.11
            der(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B))

        private fun sequence(vararg parts: ByteArray) = der(0x30, parts.fold(ByteArray(0), ByteArray::plus))

        private fun der(tag: Int, contents: ByteArray): ByteArray {
            val size = contents.size
            val length = when {
                size < 0x80 -> byteArrayOf(size.toByte())
                size <= 0xFF -> byteArrayOf(0x81.toByte(), size.toByte())
                else -> byteArrayOf(0x82.toByte(), (size shr 8).toByte(), size.toByte())
            }
            return byteArrayOf(tag.toByte()) + length + contents
        }
    }
}
