package com.briannadoubt.scope

import com.briannadoubt.scope.net.ClientIdentity
import com.briannadoubt.scope.net.IdentityStore
import com.briannadoubt.scope.store.KeyValues
import com.briannadoubt.scope.store.SecretStore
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
