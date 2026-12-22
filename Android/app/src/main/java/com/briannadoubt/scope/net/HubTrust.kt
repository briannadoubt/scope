package com.briannadoubt.scope.net

import android.annotation.SuppressLint
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/** What pairing leaves on this device: our key and certificate, and the hub's own authority. */
class ClientIdentity(val key: PrivateKey, val certificate: X509Certificate, val hubAuthority: X509Certificate)

/**
 * Which certificates a hub may present.
 *
 * - A paired hub must present one issued by the authority saved when pairing.
 * - A hub found with a fingerprint must present one issued by that authority.
 * - Otherwise a hub on the local network may use any certificate the first time,
 *   because a hub makes its own. The authority it shows then is saved and required
 *   from then on. See [firstSeenAuthority].
 * - A hub on the internet needs a normal valid one: it is sent the user's API key.
 */
object HubTrust {
    fun httpClient(hub: HttpUrl, fingerprint: String? = null, identity: ClientIdentity? = null): OkHttpClient {
        checkAddress(hub)
        val builder = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            // The rules below are for this one hub. Never follow it to another host.
            .followRedirects(false)
            .followSslRedirects(false)
        when {
            identity != null -> builder.trust(trustOnly(identity.hubAuthority), IdentityKeyManager(identity))
            fingerprint != null -> {
                builder.trust(PinnedTrustManager(fingerprint))
                // The hub's own authority vouches for it, whichever local name it was reached by.
                if (isLocalNetwork(hub.host)) builder.hostnameVerifier { host, _ -> host == hub.host }
            }
            hub.isHttps && isLocalNetwork(hub.host) -> {
                builder.trust(FirstContact())
                builder.hostnameVerifier { host, _ -> host == hub.host }
            }
        }
        return builder.build()
    }

    /**
     * The fingerprint of the authority behind a local hub that was just reached without
     * knowing one. Null if the certificate wasn't really signed by an authority it showed.
     */
    fun firstSeenAuthority(client: OkHttpClient): String? =
        (client.x509TrustManager as? FirstContact)?.chain?.let { (chain, authType) ->
            val last = chain.last()
            sha256(last).takeIf {
                chain.size > 1 && last.basicConstraints >= 0 &&
                    runCatching { PinnedTrustManager(it).checkServerTrusted(chain, authType) }.isSuccess
            }
        }

    /** Plain HTTP would send the API key in the open, so it is only for local hubs. */
    fun checkAddress(hub: HttpUrl) {
        if (!hub.isHttps && !isLocalNetwork(hub.host)) throw HubException.InsecureAddress()
    }

    /** Loopback, `.local` names, and private or link-local addresses. Never looks a name up. */
    fun isLocalNetwork(host: String): Boolean {
        val name = host.lowercase().trim('[', ']', '.')
        if (name == "localhost" || name.endsWith(".local")) return true
        val address = when {
            ':' in name -> runCatching { InetAddress.getByName(name.substringBefore('%')) }.getOrNull() ?: return false
            IPV4.matches(name) -> {
                val parts = name.split('.').map { it.toInt() }
                if (parts.any { it > 255 }) return false
                InetAddress.getByAddress(ByteArray(4) { parts[it].toByte() })
            }
            else -> return false
        }
        if (address.isLoopbackAddress || address.isLinkLocalAddress) return true
        return if (address is Inet4Address) address.isSiteLocalAddress else address.address[0].toInt() and 0xfe == 0xfc
    }

    fun sha256(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

    fun matches(certificate: X509Certificate, fingerprint: String): Boolean =
        sha256(certificate) == fingerprint.lowercase().replace(":", "")

    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

    private fun OkHttpClient.Builder.trust(manager: X509TrustManager, key: KeyManager? = null) {
        val context = SSLContext.getInstance("TLS")
        context.init(key?.let { arrayOf(it) }, arrayOf(manager), null)
        sslSocketFactory(context.socketFactory, manager)
    }

    internal fun trustOnly(authority: X509Certificate): X509TrustManager {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("hub", authority)
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}

/**
 * Accepts a chain that is really signed by the pinned authority. Finding the
 * authority's certificate in the chain isn't enough: anyone can send a copy of it.
 */
@SuppressLint("CustomX509TrustManager")
internal class PinnedTrustManager(private val fingerprint: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val pinned = chain.firstOrNull { HubTrust.matches(it, fingerprint) }
            ?: throw CertificateException("The hub's certificate doesn't match the one it announced.")
        if (pinned === chain[0]) pinned.checkValidity()
        else HubTrust.trustOnly(pinned).checkServerTrusted(chain, authType)
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Accepts anything. Only ever used to meet a hub on the local network. See [HubTrust]. */
@SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
private class FirstContact : X509TrustManager {
    @Volatile var chain: Pair<Array<X509Certificate>, String>? = null
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        this.chain = chain to authType
    }
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private class IdentityKeyManager(private val identity: ClientIdentity) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(keyType: Array<String>, issuers: Array<Principal>?, socket: Socket?) = ALIAS
    override fun chooseEngineClientAlias(keyType: Array<String>, issuers: Array<Principal>?, engine: SSLEngine?) = ALIAS
    override fun getClientAliases(keyType: String, issuers: Array<Principal>?) = arrayOf(ALIAS)
    override fun getCertificateChain(alias: String) = arrayOf(identity.certificate)
    override fun getPrivateKey(alias: String): PrivateKey = identity.key
    override fun getServerAliases(keyType: String, issuers: Array<Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String, issuers: Array<Principal>?, socket: Socket?): String? = null

    private companion object { const val ALIAS = "scope" }
}
