package com.briannadoubt.scope

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briannadoubt.scope.net.KeystoreIdentityStore
import com.briannadoubt.scope.net.Pairing
import com.briannadoubt.scope.net.discoverHubs
import com.briannadoubt.scope.store.KeyValues
import com.briannadoubt.scope.store.KeystoreSecretStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What only a real Android system can check: the Keystore and network discovery. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun apiKeyIsEncryptedAndComesBack() {
        val saved = mutableMapOf<String, String?>()
        val values = object : KeyValues {
            override fun get(key: String) = saved[key]
            override fun set(key: String, value: String?) { saved[key] = value }
        }
        KeystoreSecretStore(values).token = "sk_example"
        assertFalse(saved.values.any { it.orEmpty().contains("sk_example") })
        assertEquals("sk_example", KeystoreSecretStore(values).token)
        KeystoreSecretStore(values).token = null
        assertNull(KeystoreSecretStore(values).token)
    }

    @Test fun keystoreKeySignsAPairingRequest() {
        val store = KeystoreIdentityStore()
        val keys = store.createKey("test:1")
        try {
            assertNull("The private key must stay in the Keystore", keys.private.encoded)
            assertTrue(Pairing.certificateRequest(keys, "Test").startsWith("-----BEGIN CERTIFICATE REQUEST-----"))
            // A key without a certificate isn't a finished pairing.
            assertFalse(store.isPaired("test:1"))
        } finally {
            store.delete("test:1")
        }
    }

    @Test fun findsAnAnnouncedHub() = runBlocking {
        val nsd = context.getSystemService(NsdManager::class.java)
        val service = NsdServiceInfo().apply {
            serviceName = "Test hub"
            serviceType = "_scope._tcp"
            port = 4999
            mapOf("host" to "192.168.1.50", "port" to "4321", "scheme" to "https", "auth" to "bearer,mtls").forEach(::setAttribute)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
        try {
            val hub = withTimeout(20_000) { discoverHubs(context).first { hubs -> hubs.any { it.port == 4321 } } }.first { it.port == 4321 }
            assertEquals("https://192.168.1.50:4321/", hub.baseUrl.toString())
            assertTrue(hub.canPair)
        } finally {
            nsd.unregisterService(listener)
        }
    }
}
