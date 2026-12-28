package com.briannadoubt.scope

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.briannadoubt.scope.local.MailboxPlace
import com.briannadoubt.scope.local.MeetingCode
import com.briannadoubt.scope.local.P256
import com.briannadoubt.scope.ui.devices.QrCode
import com.briannadoubt.scope.ui.devices.drawCode
import com.google.zxing.RGBLuminanceSource
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.briannadoubt.scope.local.DeviceKeys
import com.briannadoubt.scope.local.KeystoreDeviceKeys
import com.briannadoubt.scope.local.LockedBoard
import com.briannadoubt.scope.net.ClientIdentity
import com.briannadoubt.scope.net.KeystoreIdentityStore
import com.briannadoubt.scope.net.Pairing
import com.briannadoubt.scope.net.discoverHubs
import com.briannadoubt.scope.store.KeyValues
import com.briannadoubt.scope.store.KeystoreSecretStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyPair
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64

/** What only a real Android system can check: the Keystore, its cryptography and network discovery. */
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

    @Test fun aNewPairingReplacesTheOldOneOnlyWhenItIsFinished() {
        val hub = "test:2"
        val store = KeystoreIdentityStore()
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        // The Keystore gives each key a certificate of its own, which is enough here.
        fun identity(keys: KeyPair) = keystore.aliases().toList().filter { "$hub#" in it }
            .map { keystore.getCertificate(it) as X509Certificate }.first { it.publicKey.encoded.contentEquals(keys.public.encoded) }
            .let { ClientIdentity(keys.private, it, it) }
        try {
            val first = store.createKey(hub)
            store.save(hub, identity(first))
            assertArrayEquals(first.public.encoded, store.load(hub)!!.certificate.publicKey.encoded)

            store.createKey(hub)
            store.discardNewKey(hub)
            assertArrayEquals(first.public.encoded, store.load(hub)!!.certificate.publicKey.encoded)

            val second = store.createKey(hub)
            store.save(hub, identity(second))
            assertArrayEquals(second.public.encoded, KeystoreIdentityStore().load(hub)!!.certificate.publicKey.encoded)
        } finally {
            store.delete(hub)
        }
        assertFalse(store.isPaired(hub))
        assertTrue(keystore.aliases().toList().none { hub in it })
    }

    @Test fun deviceKeysAreEncryptedAndComeBack() {
        val folder = context.noBackupFilesDir.resolve("test-keys")
        try {
            val secret = DeviceKeys.make().secret
            KeystoreDeviceKeys(folder).save(secret, "test")
            val file = folder.listFiles()!!.single()
            assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(String(secret, Charsets.ISO_8859_1)))
            assertArrayEquals(secret, KeystoreDeviceKeys(folder).load("test"))
            assertNull(KeystoreDeviceKeys(folder).load("other"))

            val contents = file.readBytes()
            KeystoreDeviceKeys(folder).delete("test")
            // As after restoring a backup: the file is there, but the key for it isn't.
            file.writeBytes(contents)
            assertNull(KeystoreDeviceKeys(folder).load("test"))
        } finally {
            KeystoreDeviceKeys(folder).delete("test")
            folder.deleteRecursively()
        }
    }

    /** Unit tests use the computer's cryptography. This is the phone's own. */
    @Test fun theSharedPacketsOpenOnAndroid() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val files = assets.list("")!!.filter { it.endsWith(".json") }
        assertTrue("$files", files.size >= 4)
        fun bytes(text: String) = Base64.getDecoder().decode(text)
        for (file in files) {
            val example = Json.parseToJsonElement(assets.open(file).reader().readText()).jsonObject
            val packets = listOf("packets", "forged").flatMap { example.getValue(it).jsonArray }.map { bytes(it.jsonPrimitive.content) }
            for (viewer in example.getValue("viewers").jsonArray.map { it.jsonObject }) {
                fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
                val keys = viewer.getValue("device").jsonObject
                val device = DeviceKeys.from(bytes(keys.text("sign")) + bytes(keys.text("seal")))!!
                val board = LockedBoard(device, Json.decodeFromJsonElement(viewer.getValue("welcome")))
                val refused = board.receive(packets.shuffled())
                val sees = viewer.getValue("sees").jsonObject
                assertEquals("$file: ${viewer.text("name")}", sees.getValue("refused").jsonPrimitive.int, refused)
                assertEquals(Json.decodeFromJsonElement<Map<String, String>>(sees.getValue("changes")), board.changes)
            }
        }
    }

    @Test fun lockedChangesReachAnotherDevice() {
        val ana = LockedBoard.start(DeviceKeys.make())
        val line = """{"id":"one","kind":"comment.add"}"""
        ana.send(listOf(line), "Ana")
        val keys = DeviceKeys.make()
        val ben = LockedBoard(DeviceKeys.from(keys.secret)!!, ana.add(keys.card))
        assertEquals(0, ben.receive(ana.packets))
        assertEquals(mapOf("one" to line), ben.changes)
        ana.remove(ben.device.id)
        ana.send(listOf(line.replace("one", "two")), "Ana")
        ben.receive(ana.packets)
        assertEquals(setOf("one"), ben.changes.keys)
        assertFalse(ben.canSend)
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

    /** The code as it is drawn, read the way the scanner reads it. */
    @Test fun theDrawnCodeCanBeRead() {
        val key = P256.compressed(P256.publicBytes(P256.privateKey(P256.newPrivateKey())!!))
        for (address in listOf(MailboxPlace.STANDARD, "https://a-rather-long-name.mailbox.example.com:8443/scope/mailbox")) {
            val code = MeetingCode.new(MeetingCode.Role.HasBoards, key, address)
            for (width in listOf(200, 400, 900)) {
                val margin = 20
                val picture = Bitmap.createBitmap(width + 2 * margin, width + 2 * margin, Bitmap.Config.ARGB_8888)
                picture.eraseColor(android.graphics.Color.WHITE)
                val canvas = Canvas(picture.asImageBitmap()).apply { translate(margin.toFloat(), margin.toFloat()) }
                CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, Size(width.toFloat(), width.toFloat())) { drawCode(QrCode(code.link)) }
                val pixels = IntArray(picture.width * picture.height)
                picture.getPixels(pixels, 0, picture.width, 0, 0, picture.width, picture.height)
                assertEquals("$address $width", code.link, QrCode.read(RGBLuminanceSource(picture.width, picture.height, pixels)))
            }
        }
    }
}
