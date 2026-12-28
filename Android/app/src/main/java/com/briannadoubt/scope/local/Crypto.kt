package com.briannadoubt.scope.local

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// The parts `docs/locked-sync-format.md` is made of. The ciphers, hashes, signatures and key
// agreement are the platform's own. Only putting them together as RFC 5869 and RFC 9180 say is done here.

private val random = SecureRandom()

internal fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)

internal fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").apply { parts.forEach(::update) }.digest()

private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
    // HMAC fills a short key up with zeros, and Java doesn't take an empty one.
    init(SecretKeySpec(key.takeIf { it.isNotEmpty() } ?: ByteArray(32), "HmacSHA256"))
    parts.forEach(::update)
    doFinal()
}

private fun expand(key: ByteArray, info: ByteArray, count: Int): ByteArray {
    var block = ByteArray(0)
    var made = ByteArray(0)
    var number = 1
    while (made.size < count) {
        block = hmac(key, block, info, byteArrayOf(number++.toByte()))
        made += block
    }
    return made.copyOf(count)
}

internal fun hkdf(key: ByteArray, salt: ByteArray, info: ByteArray, count: Int) = expand(hmac(salt, key), info, count)

/** AES-256-GCM, with the 16-byte tag at the end. */
internal object AesGcm {
    const val TAG = 16
    private const val NONCE = 12

    /** With a random nonce in front. */
    fun seal(plain: ByteArray, key: ByteArray): ByteArray = randomBytes(NONCE).let { it + seal(plain, key, it, ByteArray(0)) }

    /** Null if this wasn't sealed with [key], or was altered. */
    fun open(sealed: ByteArray, key: ByteArray): ByteArray? = try {
        if (sealed.size < NONCE + TAG) null
        else open(sealed.copyOfRange(NONCE, sealed.size), key, sealed.copyOf(NONCE), ByteArray(0))
    } catch (_: GeneralSecurityException) {
        null
    }

    fun seal(plain: ByteArray, key: ByteArray, nonce: ByteArray, about: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce, about).doFinal(plain)

    /** Throws if anything was altered. */
    fun open(sealed: ByteArray, key: ByteArray, nonce: ByteArray, about: ByteArray): ByteArray =
        cipher(Cipher.DECRYPT_MODE, key, nonce, about).doFinal(sealed)

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, about: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
            updateAAD(about)
        }
}

/**
 * P-256 with the keys as plain bytes: 32 for a private key, and 65 for a public one
 * (X9.63, uncompressed).
 */
internal object P256 {
    /** What goes before those bytes in the forms Java reads. The curve's name is most of it. */
    private val privatePrefix = "3041020100301306072a8648ce3d020106082a8648ce3d030107042730250201010420".hexToByteArray()
    private val publicPrefix = "3059301306072a8648ce3d020106082a8648ce3d030107034200".hexToByteArray()

    private val prime = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val order = BigInteger("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)
    private val b = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
    private val generator = (
        "046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
            "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
        ).hexToByteArray()

    fun newPrivateKey(): ByteArray {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        return (pair.private as ECPrivateKey).s.toBytes()
    }

    /** Null if these bytes aren't a private key. */
    fun privateKey(bytes: ByteArray): PrivateKey? {
        if (bytes.size != 32 || BigInteger(1, bytes).let { it.signum() == 0 || it >= order }) return null
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privatePrefix + bytes))
    }

    /** Null if these bytes aren't a point on the curve. */
    fun publicKey(bytes: ByteArray): PublicKey? {
        if (bytes.size != 65 || bytes[0] != 4.toByte()) return null
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        if (x >= prime || y >= prime || y.multiply(y).mod(prime) != ySquared(x)) return null
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicPrefix + bytes))
    }

    /**
     * The public key of a private one, which Java has no call for. Agreeing on a secret with
     * the curve's own starting point gives x. One of the two points with that x is it, and
     * only that one fits a signature.
     */
    fun publicBytes(key: PrivateKey): ByteArray {
        val x = agree(key, publicKey(generator)!!)
        val y = ySquared(BigInteger(1, x)).modPow(prime.add(BigInteger.ONE).shiftRight(2), prime)
        val text = "scope".toByteArray()
        val signature = sign(key, text)
        return listOf(y, prime - y).map { byteArrayOf(4) + x + it.toBytes() }.first { verify(publicKey(it)!!, text, signature) }
    }

    /** The shorter way to write a public key, in 33 bytes: x, and whether y is odd. */
    fun compressed(bytes: ByteArray): ByteArray = byteArrayOf((2 + (bytes[64].toInt() and 1)).toByte()) + bytes.copyOfRange(1, 33)

    /** The 65 bytes for those 33, or null if they aren't a point on the curve. */
    fun expanded(bytes: ByteArray): ByteArray? {
        if (bytes.size != 33 || bytes[0] !in 2..3) return null
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = ySquared(x).modPow(prime.add(BigInteger.ONE).shiftRight(2), prime)
        val isOdd = bytes[0] == 3.toByte()
        val made = byteArrayOf(4) + bytes.copyOfRange(1, 33) + (if (y.testBit(0) == isOdd) y else prime - y).toBytes()
        return made.takeIf { publicKey(it) != null }
    }

    private fun ySquared(x: BigInteger) = x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(b).mod(prime)

    fun agree(key: PrivateKey, other: PublicKey): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(key)
        doPhase(other, true)
        generateSecret()
    }

    /** ECDSA with SHA-256, as r and s in 32 bytes each. */
    fun sign(key: PrivateKey, data: ByteArray): ByteArray {
        val der = Signature.getInstance("SHA256withECDSA").run { initSign(key); update(data); sign() }
        // Java gives a list of two numbers: 30, length, then for each 02, length, number.
        val r = der.copyOfRange(4, 4 + der[3])
        val s = der.copyOfRange(6 + der[3], der.size)
        return BigInteger(r).toBytes() + BigInteger(s).toBytes()
    }

    fun verify(key: PublicKey, data: ByteArray, signature: ByteArray): Boolean {
        if (signature.size != 64) return false
        val numbers = listOf(signature.copyOf(32), signature.copyOfRange(32, 64)).map { BigInteger(1, it).toByteArray() }
            .fold(ByteArray(0)) { made, number -> made + byteArrayOf(2, number.size.toByte()) + number }
        return try {
            Signature.getInstance("SHA256withECDSA")
                .run { initVerify(key); update(data); verify(byteArrayOf(0x30, numbers.size.toByte()) + numbers) }
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    /** In 32 bytes. BigInteger leaves out leading zeros and may add one of its own. */
    private fun BigInteger.toBytes(): ByteArray {
        val bytes = toByteArray()
        return (ByteArray(32) + bytes).copyOfRange(bytes.size, bytes.size + 32)
    }
}

/**
 * HPKE (RFC 9180) in base mode, for one message: DHKEM(P-256, HKDF-SHA256), HKDF-SHA256,
 * AES-256-GCM. Google's Tink has this suite, but its public interface doesn't take additional
 * authenticated data, which the format uses. Android's own is only in the newest versions.
 */
internal object Hpke {
    const val POINT = 65
    private val kem = byteArrayOf(0, 0x10)
    private val kemSuite = "KEM".toByteArray() + kem
    private val suite = "HPKE".toByteArray() + kem + byteArrayOf(0, 1) + byteArrayOf(0, 2)

    /** The encapsulated key, then the sealed text. */
    fun seal(plain: ByteArray, to: ByteArray, info: ByteArray, about: ByteArray): ByteArray {
        val recipient = requireNotNull(P256.publicKey(to))
        val once = P256.privateKey(P256.newPrivateKey())!!
        val encapsulated = P256.publicBytes(once)
        val (key, nonce) = keys(P256.agree(once, recipient), encapsulated + to, info)
        return encapsulated + AesGcm.seal(plain, key, nonce, about)
    }

    /** Throws if this wasn't sealed for [key], whose public half is [publicBytes], with the same [info] and [about]. */
    fun open(sealed: ByteArray, key: PrivateKey, publicBytes: ByteArray, info: ByteArray, about: ByteArray): ByteArray {
        val encapsulated = sealed.copyOf(POINT)
        val sender = P256.publicKey(encapsulated) ?: throw GeneralSecurityException("Not a public key")
        val (aesKey, nonce) = keys(P256.agree(key, sender), encapsulated + publicBytes, info)
        return AesGcm.open(sealed.copyOfRange(POINT, sealed.size), aesKey, nonce, about)
    }

    private fun keys(agreed: ByteArray, context: ByteArray, info: ByteArray): Pair<ByteArray, ByteArray> {
        val none = ByteArray(0)
        val shared = expand(extract(kemSuite, none, "eae_prk", agreed), kemSuite, "shared_secret", context, 32)
        val schedule = byteArrayOf(0) + extract(suite, none, "psk_id_hash", none) + extract(suite, none, "info_hash", info)
        val secret = extract(suite, shared, "secret", none)
        return expand(secret, suite, "key", schedule, 32) to expand(secret, suite, "base_nonce", schedule, 12)
    }

    private val version = "HPKE-v1".toByteArray()

    private fun extract(suite: ByteArray, salt: ByteArray, label: String, key: ByteArray) =
        hmac(salt, version, suite, label.toByteArray(), key)

    private fun expand(key: ByteArray, suite: ByteArray, label: String, info: ByteArray, count: Int) =
        expand(key, byteArrayOf(0, count.toByte()) + version + suite + label.toByteArray() + info, count)
}

// Bytes as text. There is one way to write each, so every version accepts the same packets.

internal fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)

/** Exactly this many bytes, or null. */
internal fun String.base64Bytes(count: Int): ByteArray? =
    runCatching { Base64.getDecoder().decode(this) }.getOrNull()?.takeIf { it.size == count && it.base64() == this }

private val lowerHex = Regex("[0-9a-f]*")

/** Exactly this many bytes, or null. */
internal fun String.hexBytes(count: Int): ByteArray? =
    if (length == count * 2 && lowerHex.matches(this)) hexToByteArray() else null
