package com.briannadoubt.scope

import com.briannadoubt.scope.local.BoardFolder
import com.briannadoubt.scope.local.DeviceKeyStore
import com.briannadoubt.scope.local.LocalBoards
import com.briannadoubt.scope.net.ClientIdentity
import com.briannadoubt.scope.net.IdentityStore
import com.briannadoubt.scope.store.KeyValues
import com.briannadoubt.scope.store.SecretStore
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator

class MemoryValues : KeyValues {
    val map = mutableMapOf<String, String>()
    override fun get(key: String) = map[key]
    override fun set(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
}

class MemorySecrets : SecretStore {
    override var token: String? = null
}

class MemoryIdentities : IdentityStore {
    val map = mutableMapOf<String, ClientIdentity>()
    override fun isPaired(hubId: String) = hubId in map
    override fun createKey(hubId: String): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    override fun save(hubId: String, identity: ClientIdentity) { map[hubId] = identity }
    override fun discardNewKey(hubId: String) = Unit
    override fun load(hubId: String) = map[hubId]
    override fun delete(hubId: String) { map.remove(hubId) }
}

/** The files in `test/` that every version of Scope is checked by. */
fun sharedExamples(folder: String): List<File> =
    generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "test/$folder") }.first { it.isDirectory }
        .listFiles { file -> file.extension == "json" }!!.sorted()

fun boardsIn(folder: File) = LocalBoards(File(folder, "boards"), File(folder, "locked"))
fun boardFolder(root: File, id: String) = BoardFolder(File(root, "boards/$id"), File(root, "locked/$id"))

class MemoryDeviceKeys : DeviceKeyStore {
    val items = mutableMapOf<String, ByteArray>()
    override fun save(secret: ByteArray, name: String) { items[name] = secret }
    override fun load(name: String) = items[name]
    override fun delete(name: String) { items -= name }
}
