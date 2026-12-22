package com.briannadoubt.scope.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import kotlin.coroutines.resume

/** A hub announced on the local network. */
@Serializable
data class HubInfo(
    val name: String,
    val host: String,
    val port: Int,
    val scheme: String,
    /** SHA-256 of the authority that signs the hub's certificate. */
    val caFingerprint: String? = null,
    val authMethods: List<String> = emptyList(),
) {
    val id get() = "$host:$port"
    val isSecure get() = scheme == "https"
    val canPair get() = isSecure && (authMethods.isEmpty() || "mtls" in authMethods)
    val baseUrl: HttpUrl get() = HttpUrl.Builder().scheme(scheme).host(host).port(port).build()

    companion object {
        /** The hub repeats its address in the TXT record; the resolved one is the fallback. */
        fun from(name: String, txt: Map<String, String>, resolvedHost: String?, resolvedPort: Int): HubInfo? {
            val txtHost = txt["host"]?.takeIf { it.isNotBlank() }
            val txtPort = txt["port"]?.toIntOrNull()
            val (host, port) = if (txtHost != null && txtPort != null) txtHost to txtPort else resolvedHost to resolvedPort
            if (host.isNullOrBlank() || port !in 1..65535) return null
            val scheme = if (txt["scheme"].equals("https", ignoreCase = true)) "https" else "http"
            val hub = HubInfo(
                name = name,
                host = host,
                port = port,
                scheme = scheme,
                caFingerprint = txt["ca_fp"]?.takeIf { it.isNotBlank() },
                authMethods = txt["auth"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
            )
            // A malformed announcement must not crash the list.
            return hub.takeIf { runCatching { it.baseUrl }.isSuccess }
        }

        val order = compareByDescending<HubInfo> { it.scheme }.thenBy { it.name }.thenBy { it.id }
    }
}

/** The announced authority for an address someone typed, if that hub is one of these. */
internal fun List<HubInfo>.fingerprintFor(address: HttpUrl): String? =
    firstOrNull { it.isSecure && address.isHttps && it.baseUrl.host == address.host && it.port == address.port }?.caFingerprint

/** Tries now and again after each wait, until it works or the waits run out. */
internal suspend fun retrying(waits: List<Long>, attempt: suspend () -> Boolean): Boolean {
    if (attempt()) return true
    for (wait in waits) {
        delay(wait)
        if (attempt()) return true
    }
    return false
}

/** The hubs announcing `_scope._tcp` right now, for as long as this is collected. */
@Suppress("DEPRECATION") // resolveService and host, for Android 13 and older
fun discoverHubs(context: Context): Flow<List<HubInfo>> = callbackFlow {
    val nsd = context.getSystemService(NsdManager::class.java)
    val executor = context.mainExecutorCompat()
    val found = sortedMapOf<String, HubInfo>()
    val watchers = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
    val lookups = mutableMapOf<String, Job>()
    val oneAtATime = Mutex()

    fun publish() = trySend(found.values.distinctBy { it.id }.sortedWith(HubInfo.order))

    fun add(service: NsdServiceInfo) {
        val txt = service.attributes.mapValues { (_, value) -> value?.decodeToString().orEmpty() }
        val address = if (Build.VERSION.SDK_INT >= 34) service.hostAddresses.firstOrNull() else service.host
        HubInfo.from(service.serviceName, txt, address?.hostAddress, service.port)?.let { found[service.serviceName] = it }
        publish()
    }

    fun remove(name: String) {
        found.remove(name)
        publish()
    }

    suspend fun resolve(service: NsdServiceInfo): Boolean = suspendCancellableCoroutine { continuation ->
        nsd.resolveService(service, object : NsdManager.ResolveListener {
            override fun onServiceResolved(resolved: NsdServiceInfo) = executor.execute {
                if (continuation.isActive) {
                    add(resolved)
                    continuation.resume(true)
                }
            }
            override fun onResolveFailed(failed: NsdServiceInfo, errorCode: Int) = executor.execute {
                if (continuation.isActive) continuation.resume(false)
            }
        })
    }

    val listener = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(service: NsdServiceInfo) = executor.execute {
            if (Build.VERSION.SDK_INT >= 34) {
                if (service.serviceName in watchers) return@execute
                val watcher = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceUpdated(updated: NsdServiceInfo) = add(updated)
                    override fun onServiceLost() = remove(service.serviceName)
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { watchers.remove(service.serviceName) }
                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
                watchers[service.serviceName] = watcher
                nsd.registerServiceInfoCallback(service, executor, watcher)
            } else {
                // Before Android 14 only one service can be looked up at a time, and a busy or weak network fails it.
                lookups.remove(service.serviceName)?.cancel()
                lookups[service.serviceName] = launch {
                    retrying(listOf(1_000, 2_000, 4_000, 8_000, 16_000)) { oneAtATime.withLock { resolve(service) } }
                }
            }
        }

        override fun onServiceLost(service: NsdServiceInfo) = executor.execute {
            if (Build.VERSION.SDK_INT >= 34) {
                watchers.remove(service.serviceName)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
            }
            lookups.remove(service.serviceName)?.cancel()
            remove(service.serviceName)
        }

        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { trySend(emptyList()) }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
    }
    nsd.discoverServices("_scope._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
    awaitClose {
        runCatching { nsd.stopServiceDiscovery(listener) }
        if (Build.VERSION.SDK_INT >= 34) {
            watchers.values.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        }
    }
}

private fun Context.mainExecutorCompat() = androidx.core.content.ContextCompat.getMainExecutor(this)
