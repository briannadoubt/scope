package com.briannadoubt.scope

import com.briannadoubt.scope.net.ClientIdentity
import com.briannadoubt.scope.net.HubException
import com.briannadoubt.scope.net.HubTrust
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.security.cert.X509Certificate
import javax.net.ssl.SSLException

class HubTrustTest {
    private val authority = HeldCertificate.Builder().certificateAuthority(0).rsa2048().commonName("Scope Local CA").build()
    private val server = MockWebServer()

    @After
    fun close() = server.close()

    private fun leaf(signer: HeldCertificate?, vararg names: String) = HeldCertificate.Builder().rsa2048()
        .apply { signer?.let { signedBy(it) } }
        .apply { names.forEach { addSubjectAlternativeName(it) } }
        .build()

    private fun serve(leaf: HeldCertificate, vararg chain: X509Certificate) {
        val certificates = HandshakeCertificates.Builder().heldCertificate(leaf, *chain)
            .addTrustedCertificate(authority.certificate).build()
        server.useHttps(certificates.sslSocketFactory())
        server.requestClientAuth()
        server.enqueue(MockResponse(code = 200, body = "ok"))
        server.start()
    }

    /** Sends every name to the test server, so an internet hub can be played by it. */
    private fun OkHttpClient.get(url: HttpUrl): String = newBuilder()
        .dns(object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) })
        .build().newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }

    @Test
    fun onlyLocalHubsMayUseAnUnverifiedCertificate() {
        for (host in listOf("localhost", "127.0.0.1", "10.0.0.83", "192.168.1.4", "172.20.1.1", "169.254.1.1", "studio.local", "Studio.Local.", "::1", "[::1]", "fe80::1", "fd00::1")) {
            assertTrue(host, HubTrust.isLocalNetwork(host))
        }
        for (host in listOf("scope-hub.fly.dev", "8.8.8.8", "172.32.0.1", "10.0.0.83.example.com", "10.0.0", "10.0.0.999", "local", "notlocal", "localhost.example.com", "2606:4700::1", "::ffff:8.8.8.8", "")) {
            assertFalse(host, HubTrust.isLocalNetwork(host))
        }
    }

    @Test
    fun aLocalHubMayMakeItsOwnCertificate() {
        serve(leaf(null, "somewhere-else"))
        val url = server.url("/").newBuilder().host("127.0.0.1").build()
        assertEquals("ok", HubTrust.httpClient(url).get(url))
    }

    @Test
    fun anInternetHubMayNot() {
        serve(leaf(null, "hub.example.com"))
        val url = server.url("/").newBuilder().host("hub.example.com").build()
        assertThrows(SSLException::class.java) { HubTrust.httpClient(url).get(url) }
    }

    @Test
    fun plainHttpIsOnlyForLocalHubs() {
        assertThrows(HubException.InsecureAddress::class.java) { HubTrust.httpClient("http://scope-hub.fly.dev/".toHttpUrl()) }
        HubTrust.httpClient("http://192.168.1.4:4321/".toHttpUrl())
    }

    @Test
    fun anAnnouncedAuthorityMustHaveSignedTheCertificate() {
        serve(leaf(authority, "127.0.0.1"), authority.certificate)
        val url = server.url("/").newBuilder().host("127.0.0.1").build()
        val fingerprint = HubTrust.sha256(authority.certificate)
        assertEquals("ok", HubTrust.httpClient(url, fingerprint.uppercase().chunked(2).joinToString(":")).get(url))
        assertThrows(SSLException::class.java) { HubTrust.httpClient(url, "00".repeat(32)).get(url) }
    }

    @Test
    fun sendingACopyOfTheAuthorityIsNotEnough() {
        val impostor = HeldCertificate.Builder().certificateAuthority(0).rsa2048().commonName("Scope Local CA").build()
        serve(leaf(impostor, "127.0.0.1"), authority.certificate)
        val url = server.url("/").newBuilder().host("127.0.0.1").build()
        assertThrows(SSLException::class.java) { HubTrust.httpClient(url, HubTrust.sha256(authority.certificate)).get(url) }
    }

    @Test
    fun aPairedHubGetsOurCertificateAndMustShowItsOwn() {
        val device = leaf(authority)
        serve(leaf(authority, "127.0.0.1"), authority.certificate)
        val url = server.url("/").newBuilder().host("127.0.0.1").build()
        val identity = ClientIdentity(device.keyPair.private, device.certificate, authority.certificate)
        assertEquals("ok", HubTrust.httpClient(url, identity = identity).get(url))
        assertEquals(device.certificate, server.takeRequest().handshake!!.peerCertificates.first())

        val other = HeldCertificate.Builder().certificateAuthority(0).rsa2048().build()
        val wrongHub = ClientIdentity(device.keyPair.private, device.certificate, other.certificate)
        assertThrows(SSLException::class.java) { HubTrust.httpClient(url, identity = wrongHub).get(url) }
    }
}
