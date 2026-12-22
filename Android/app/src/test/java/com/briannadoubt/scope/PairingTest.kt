package com.briannadoubt.scope

import com.briannadoubt.scope.net.HubException
import com.briannadoubt.scope.net.HubInfo
import com.briannadoubt.scope.net.HubTrust
import com.briannadoubt.scope.net.Pairing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair

class PairingTest {
    private val authority = HeldCertificate.Builder().certificateAuthority(0).rsa2048().build()
    private val identities = object : com.briannadoubt.scope.net.IdentityStore by MemoryIdentities() {
        lateinit var keys: KeyPair
        val memory = MemoryIdentities()
        override fun createKey(hubId: String) = memory.createKey(hubId).also { keys = it }
        override fun save(hubId: String, identity: com.briannadoubt.scope.net.ClientIdentity) = memory.save(hubId, identity)
        override fun isPaired(hubId: String) = memory.isPaired(hubId)
        override fun delete(hubId: String) = memory.delete(hubId)
    }

    private fun withHub(reply: (RecordedRequest) -> MockResponse, test: suspend (HubInfo) -> Unit) = MockWebServer().use { server ->
        val leaf = HeldCertificate.Builder().rsa2048().signedBy(authority).addSubjectAlternativeName("127.0.0.1").build()
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, authority.certificate).build().sslSocketFactory())
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = reply(request) }
        server.start()
        runBlocking { test(HubInfo("scope", "127.0.0.1", server.port, "https", HubTrust.sha256(authority.certificate))) }
    }

    private fun signed(keys: KeyPair): String {
        val certificate = HeldCertificate.Builder().keyPair(keys).signedBy(authority).build().certificatePem()
        fun quoted(pem: String) = Json.encodeToString(pem)
        return """{"cert_pem":${quoted(certificate)},"ca_pem":${quoted(authority.certificatePem())},"device":{}}"""
    }

    @Test
    fun aGoodCodeSavesTheIdentity() = withHub({ request ->
        val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertEquals("123456", body.getValue("code").jsonPrimitive.content)
        assertTrue(body.getValue("csr_pem").jsonPrimitive.content.startsWith("-----BEGIN CERTIFICATE REQUEST-----\n"))
        MockResponse(code = 201, body = signed(identities.keys))
    }) { hub ->
        Pairing(identities).pair(hub, "123456", "Pixel")
        assertTrue(identities.isPaired(hub.id))
    }

    @Test
    fun aWrongCodeLeavesNothingBehind() = withHub({ MockResponse(code = 401, body = """{"error":"invalid or expired code"}""") }) { hub ->
        val error = assertThrows(HubException.Pairing::class.java) { runBlocking { Pairing(identities).pair(hub, "000000", "Pixel") } }
        assertTrue(error.message!!.contains("wrong or has expired"))
        assertFalse(identities.isPaired(hub.id))
    }

    @Test
    fun aFailedPairingKeepsTheOneThatWorked() {
        var code = 201
        withHub({ if (code == 201) MockResponse(code = 201, body = signed(identities.keys)) else MockResponse(code = code, body = "{}") }) { hub ->
            val pairing = Pairing(identities)
            pairing.pair(hub, "123456", "Pixel")
            assertEquals("only connecting is left to try again", hub.id, pairing.justPaired)
            code = 401
            assertThrows(HubException.Pairing::class.java) { runBlocking { pairing.pair(hub, "123456", "Pixel") } }
            assertTrue(identities.isPaired(hub.id))
        }
    }

    @Test
    fun aCertificateForAnotherKeyIsRefused() = withHub({ MockResponse(code = 201, body = signed(MemoryIdentities().createKey("x"))) }) { hub ->
        assertThrows(HubException.Pairing::class.java) { runBlocking { Pairing(identities).pair(hub, "123456", "Pixel") } }
        assertFalse(identities.isPaired(hub.id))
    }

    @Test
    fun deviceNamesFitWhatTheHubAccepts() {
        assertEquals("Bris Pixel 10", Pairing.cleanDeviceName("Bri’s Pixel 10 📱"))
        assertEquals(64, Pairing.cleanDeviceName("x".repeat(80)).length)
    }
}
