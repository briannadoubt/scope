package com.briannadoubt.scope.local

import com.briannadoubt.scope.BuildConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Which mailbox a board uses: where the service is, and its box there. */
@Serializable
data class MailboxPlace(val address: String, val id: String) {
    /** Another device wrote this down, so it may be anything. */
    val isValid: Boolean get() = address(address) == address && id.hexBytes(32) != null

    companion object {
        /** Bri's. It can't open anything it holds, and anyone can run their own. */
        const val STANDARD = BuildConfig.MAILBOX

        fun new(address: String = STANDARD) = MailboxPlace(address, randomBytes(32).toHexString())

        /** An address somebody typed, or null. Only https, except on this device itself. */
        fun address(typed: String): String? {
            var text = typed.trim().trimEnd('/')
            if ("://" !in text) text = "https://$text"
            if (text.any { it.isWhitespace() || it == '\\' }) return null
            val url = text.toHttpUrlOrNull() ?: return null
            val isAllowed = text.startsWith("https://") || text.startsWith("http://") && url.host in listOf("localhost", "127.0.0.1")
            return text.takeIf {
                isAllowed && url.encodedQuery == null && url.encodedFragment == null && url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty()
            }
        }
    }
}

/** What a mailbox is known to have. */
@Serializable
data class MailboxProgress(
    /** Which filling of the mailbox this is about. Another one starts from nothing. */
    val made: String? = null,
    /** Where to go on fetching. */
    val next: Int = 0,
    /** Packets it has, by hash. */
    val has: Set<String> = emptySet(),
    val devices: Devices = Devices(),
) {
    /** Signing keys, as base64. */
    @Serializable
    data class Devices(val allowed: Set<String> = emptySet(), val shutOut: Set<String> = emptySet())
}

/** A mailbox that answered, but not with what was asked for. */
class MailboxException(val reason: Reason) : Exception(reason.text) {
    enum class Reason(val code: String?, val text: String) {
        /** It isn't there, so it can be made again. */
        NoMailbox("no_mailbox", "The mailbox isn't there."),

        /** Somebody deleted it on purpose. */
        Deleted("mailbox_deleted", "This board's mailbox was deleted."),
        NotADevice("not_a_device", "Waiting for your other device to let this one in."),
        Removed("device_removed", "This device was removed."),
        Exists("mailbox_exists", "The mailbox is already there."),
        Full("mailbox_full", "This board's mailbox is full."),
        ServerFull("server_full", "The mailbox has no room left."),
        Unavailable(null, "The mailbox isn't answering."),
    }

    constructor(code: String) : this(Reason.entries.firstOrNull { it.code == code } ?: Reason.Unavailable)
}

/** There was no answer at all. The disk has other [IOException]s, which mean something else. */
class OfflineException(cause: Throwable) : IOException("Scope can't reach the mailbox your devices use.", cause)

class MailboxPage(val made: String, val packets: List<ByteArray>, val next: Int, val more: Boolean)

/** One board's mailbox, as `docs/mailbox.md` describes it. Tests use one in memory. */
interface Mailbox {
    /** Returns which filling of the mailbox this is. [devices] are signing keys, as base64. */
    suspend fun create(devices: Set<String>): String
    suspend fun add(packets: List<ByteArray>)
    suspend fun packets(after: Int, wait: Boolean): MailboxPage
    suspend fun setDevices(add: Set<String>, remove: Set<String>)
    suspend fun delete()
}

/** Talks to a mailbox over the web, signing each request with this device's key. */
class WebMailbox(private val place: MailboxPlace, private val device: DeviceKeys, private val http: OkHttpClient = mailboxHttp) : Mailbox {
    /** How far this device's clock is off, once the mailbox said so. */
    @Volatile
    private var clock = 0L

    @Serializable
    private class Created(val made: String)

    @Serializable
    private class Page(val made: String, val packets: List<String>, val next: Int, val more: Boolean)

    @Serializable
    private class Refusal(val error: String, val time: Long? = null)

    override suspend fun create(devices: Set<String>): String =
        read<Created>(ask("PUT", "", mapOf("devices" to devices))).made

    override suspend fun delete() {
        ask("DELETE", "")
    }

    override suspend fun setDevices(add: Set<String>, remove: Set<String>) {
        ask("POST", "/devices", mapOf("add" to add, "remove" to remove))
    }

    override suspend fun add(packets: List<ByteArray>) {
        var start = 0
        while (start < packets.size) {
            var end = start
            var size = 0
            while (end < packets.size && (end == start || size + packets[end].size <= BATCH)) size += packets[end++].size
            ask("POST", "/packets", mapOf("packets" to packets.subList(start, end).map { it.base64() }))
            start = end
        }
    }

    override suspend fun packets(after: Int, wait: Boolean): MailboxPage =
        read<Page>(ask("GET", "/packets?after=$after${if (wait) "&wait=1" else ""}")).run {
            MailboxPage(made, packets.map(::bytes), next, more)
        }

    private suspend fun ask(method: String, path: String, fields: Map<String, Collection<String>>? = null, again: Boolean = true): String {
        val url = "${place.address}/boxes/${place.id}$path".toHttpUrl()
        val body = fields?.let { Json.encodeToString(it.mapValues { (_, values) -> values.toList() }) }.orEmpty().toByteArray()
        val time = System.currentTimeMillis() + clock
        val signature = device.sign(toSign(method, url, time, body))
        val request = Request.Builder().url(url)
            .method(method, if (method == "GET") null else body.toRequestBody())
            .header("Authorization", "Scope-Device ${device.card.sign.base64()} $time ${signature.base64()}")
        val (status, text) = http.newCall(request.build()).answer()
        if (status in 200..299) return text
        val refusal = runCatching { json.decodeFromString<Refusal>(text) }.getOrNull()
        if (again && refusal?.error == "wrong_clock" && refusal.time != null) {
            clock = refusal.time - System.currentTimeMillis()
            return ask(method, path, fields, again = false)
        }
        throw MailboxException(refusal?.error ?: "status $status")
    }

    companion object {
        private const val BATCH = 2 * 1024 * 1024
        private val json = Json { ignoreUnknownKeys = true }

        private inline fun <reified T> read(text: String): T = try {
            json.decodeFromString(text)
        } catch (_: SerializationException) {
            throw MailboxException(MailboxException.Reason.Unavailable)
        }

        internal fun toSign(method: String, url: HttpUrl, time: Long, body: ByteArray): ByteArray {
            val port = if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
            val path = url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty()
            return listOf("scope mailbox v1", url.host + port, "$time", method, path, sha256(body).toHexString()).joinToString("\n").toByteArray()
        }

        internal fun bytes(text: String): ByteArray = try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            throw MailboxException(MailboxException.Reason.Unavailable)
        }
    }
}

/** Keeps nothing on the disk, and doesn't follow a mailbox that points elsewhere. */
internal val mailboxHttp: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES)
        // An answer may take 25 seconds when there is no news.
        .readTimeout(40, TimeUnit.SECONDS)
        .build()
}

/** The status and the text of the answer, whatever it is. */
internal suspend fun Call.answer(): Pair<Int, String> = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(OfflineException(e))

        override fun onResponse(call: Call, response: Response) {
            val answer = try {
                response.use { it.code to it.body.string() }
            } catch (e: IOException) {
                return continuation.resumeWithException(OfflineException(e))
            }
            continuation.resume(answer)
        }
    })
}
