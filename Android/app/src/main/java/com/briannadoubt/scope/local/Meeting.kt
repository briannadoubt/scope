package com.briannadoubt.scope.local

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLDecoder
import java.util.Base64

/**
 * What a QR code says: a secret that works once, the public key of the device showing it,
 * and where to meet. It never holds a board's key. `docs/your-devices.md` has the whole exchange.
 */
class MeetingCode private constructor(val role: Role, val secret: ByteArray, /** In 33 bytes. */ val key: ByteArray, val address: String) {
    enum class Role(val text: String) {
        /** The device showing the code has boards to share, or wants to be let in. */
        HasBoards("share"), WantsIn("join")
    }

    /** What the QR code says. */
    val link: String = buildString {
        append("$START?r=${role.text}&s=${secret.urlSafe()}&k=${key.urlSafe()}")
        // Left out when it's the usual one, which makes the code simpler to scan.
        if (address != MailboxPlace.STANDARD) append("&m=" + address.replace("%", "%25").replace("&", "%26").replace("+", "%2B"))
    }

    override fun equals(other: Any?) = other is MeetingCode && other.link == link
    override fun hashCode() = link.hashCode()

    companion object {
        private const val START = "scope://add-device"

        fun new(role: Role, key: ByteArray, address: String) = MeetingCode(role, randomBytes(16), key, address)

        /** Null if this isn't one of Scope's codes. */
        fun from(text: String): MeetingCode? {
            val parts = text.trim().split("?", limit = 2)
            if (parts.size != 2 || parts[0].trimEnd('/') != START) return null
            val fields = mutableMapOf<String, String>()
            for (field in parts[1].substringBefore('#').split("&")) {
                val value = try {
                    URLDecoder.decode(field.substringAfter("=", "").replace("+", "%2B"), "UTF-8")
                } catch (_: IllegalArgumentException) {
                    return null
                }
                fields.putIfAbsent(field.substringBefore("="), value)
            }
            return MeetingCode(
                Role.entries.firstOrNull { it.text == fields["r"] } ?: return null,
                fields["s"]?.urlSafeBytes()?.takeIf { it.size == 16 } ?: return null,
                fields["k"]?.urlSafeBytes()?.takeIf { P256.expanded(it) != null } ?: return null,
                fields["m"].let { if (it == null) MailboxPlace.STANDARD else MailboxPlace.address(it) } ?: return null,
            )
        }

        private fun ByteArray.urlSafe() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
        private fun String.urlSafeBytes() = runCatching { Base64.getUrlDecoder().decode(this) }.getOrNull()
    }
}

/** Where two devices leave each other notes. Tests use one in memory. */
interface MeetingPlace {
    suspend fun leave(note: ByteArray, meeting: String)

    /** All notes so far, once there are more than [count] or some time has passed. */
    suspend fun notes(meeting: String, count: Int): List<ByteArray>
}

sealed class MeetingException(message: String) : Exception(message) {
    class TwoAnswers : MeetingException("More than one device answered this code, so nothing was added. Start again with a new code.")
    class TooLate : MeetingException("This code has expired. Start again with a new one.")
    class Declined : MeetingException("The other device said no.")
    class Unreadable : MeetingException("The other device answered with something this one can't read. Update Scope on both and try again.")
}

/**
 * Two devices getting to know each other: one shows a QR code, the other scans it. Both
 * then show the same five emoji, which nobody in between can bring about.
 */
class Meeting private constructor(
    private val code: MeetingCode,
    /** `a` showed the code and `b` scanned it. */
    private val side: String,
    private val mine: ByteArray,
    private val place: MeetingPlace,
) {
    /** The device asking to be let in. */
    class Guest(val name: String, val card: DeviceKeys.Card)

    /** What the two devices worked out by themselves: a key for each direction, and the emoji. */
    class Agreement(val shower: ByteArray, val scanner: ByteArray, val emoji: List<String>)

    /** The emoji to compare, once both devices are here. */
    var emoji = emptyList<String>()
        private set

    private val id: String
    private val noteKey: ByteArray
    private val ends = System.nanoTime() + 5 * 60 * 1_000_000_000L
    private val left = mutableMapOf<String, String>()
    private var sending: ByteArray? = null
    private var receiving: ByteArray? = null

    init {
        val (id, key) = placeFor(code.secret)
        this.id = id
        noteKey = key
    }

    @Serializable
    private data class Note(
        val from: String, val step: Int,
        val commit: String? = null, val nonce: String? = null, val key: String? = null, val sealed: String? = null,
    )

    @Serializable
    private class Request(val name: String, val sign: String, val seal: String)

    @Serializable
    private class Answer(val invitation: DeviceSync.Invitation? = null)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

        /** For the device that shows the code. */
        fun showing(role: MeetingCode.Role, address: String, place: (String) -> MeetingPlace): Pair<Meeting, MeetingCode> {
            val mine = P256.newPrivateKey()
            val code = MeetingCode.new(role, publicKey(mine), address)
            return Meeting(code, "a", mine, place(address)) to code
        }

        /** For the device that scanned it. */
        fun scanned(code: MeetingCode, place: (String) -> MeetingPlace) = Meeting(code, "b", P256.newPrivateKey(), place(code.address))

        private fun publicKey(private: ByteArray) = P256.compressed(P256.publicBytes(P256.privateKey(private)!!))

        private fun label(text: String) = text.toByteArray() + 0

        /** Where to meet, and what locks the notes there. */
        internal fun placeFor(secret: ByteArray): Pair<String, ByteArray> {
            val made = hkdf(secret, ByteArray(0), label("scope meeting v1"), 64)
            return made.copyOf(32).toHexString() to made.copyOfRange(32, 64)
        }

        internal fun promise(key: ByteArray, nonce: ByteArray) = sha256(label("scope meeting promise v1"), key, nonce)

        /** Null if [theirs] isn't a public key. */
        internal fun agree(mine: ByteArray, theirs: ByteArray, isShowing: Boolean, shownNonce: ByteArray, scannedNonce: ByteArray): Agreement? {
            val point = P256.expanded(theirs)?.let(P256::publicKey) ?: return null
            val own = publicKey(mine)
            val (shown, scanned) = if (isShowing) own to theirs else theirs to own
            val soFar = sha256(label("scope meeting so far v1"), shown, scanned, scannedNonce, shownNonce)
            val made = hkdf(P256.agree(P256.privateKey(mine)!!, point), soFar, label("scope meeting keys v1"), 69)
            return Agreement(made.copyOf(32), made.copyOfRange(32, 64), made.drop(64).map { pictures[it.toInt() and 63] })
        }

        /** Easy to tell apart, and to say out loud. The order is part of the exchange. */
        internal val pictures = (
            "🐶 🐱 🦁 🐴 🦄 🐷 🐘 🐰 🐼 🐔 🐧 🐢 🐟 🐙 🦋 🌻 🌵 🍄 🌍 🌙 ⭐️ ⚡️ 🔥 🌈 ☂️ ⛄️ 🍌 🍎 🍓 🌽 🍕 🎂 " +
                "❤️ 😀 🤖 🎩 👓 🔧 🎅 👍 🎁 🕯️ ⏰ 📖 ✏️ 📎 ✂️ 🔒 🔑 🔨 ☎️ 🏁 🚂 🚲 ✈️ 🚀 🏆 ⚽️ 🎸 🎺 🔔 ⚓️ 🎧 📌"
            ).split(" ")
    }

    // The exchange

    /**
     * Agrees on keys only these two devices have, and on the emoji. The device that scanned
     * promises its key before it sees the other's number, so neither it nor anybody in
     * between can try keys until the emoji match.
     */
    suspend fun meet() {
        val nonce = randomBytes(16)
        val own = publicKey(mine)
        val isShowing = side == "a"
        val theirs: ByteArray
        val other: ByteArray
        if (isShowing) {
            val promise = wait(1).commit
            leave(Note(side, 2, nonce = nonce.base64()))
            val kept = wait(3)
            theirs = kept.key?.base64Bytes(33) ?: throw MeetingException.Unreadable()
            other = kept.nonce?.base64Bytes(16) ?: throw MeetingException.Unreadable()
            if (promise != promise(theirs, other).base64()) throw MeetingException.Unreadable()
        } else {
            leave(Note(side, 1, commit = promise(own, nonce).base64()))
            other = wait(2).nonce?.base64Bytes(16) ?: throw MeetingException.Unreadable()
            leave(Note(side, 3, nonce = nonce.base64(), key = own.base64()))
            theirs = code.key
        }
        val made = agree(mine, theirs, isShowing, if (isShowing) nonce else other, if (isShowing) other else nonce)
            ?: throw MeetingException.Unreadable()
        sending = if (isShowing) made.shower else made.scanner
        receiving = if (isShowing) made.scanner else made.shower
        emoji = made.emoji
    }

    /** Asks to be let in, and waits until the person agrees on the other device. */
    suspend fun askToJoin(device: DeviceKeys, name: String): DeviceSync.Invitation {
        leave(sealed(4, json.encodeToString(Request(name, device.card.sign.base64(), device.card.seal.base64()))))
        return open<Answer>(wait(5)).invitation ?: throw MeetingException.Declined()
    }

    /** Who is asking. The person has to compare the emoji before [letIn]. */
    suspend fun guest(): Guest {
        val request = open<Request>(wait(4))
        val card = DeviceKeys.Card.from(
            request.sign.base64Bytes(65) ?: throw MeetingException.Unreadable(),
            request.seal.base64Bytes(65) ?: throw MeetingException.Unreadable(),
        )
        return Guest(request.name.take(60).wellFormed(), card ?: throw MeetingException.Unreadable())
    }

    /** Whether anybody else answered, checked again right before letting a device in. */
    suspend fun checkForOthers() {
        read(place.notes(id, 0))
    }

    suspend fun letIn(invitation: DeviceSync.Invitation) = leave(sealed(5, json.encodeToString(Answer(invitation))))
    suspend fun decline() = leave(sealed(5, json.encodeToString(Answer())))

    // Notes

    private suspend fun leave(note: Note) {
        val sealed = AesGcm.seal(json.encodeToString(note).toByteArray(), noteKey)
        left["${note.from}${note.step}"] = sealed.base64()
        place.leave(sealed, id)
    }

    private suspend fun wait(step: Int): Note {
        val other = if (side == "a") "b" else "a"
        var count = 0
        while (true) {
            val notes = place.notes(id, count)
            read(notes)["$other$step"]?.let { return it }
            currentCoroutineContext().ensureActive()
            if (System.nanoTime() > ends) throw MeetingException.TooLate()
            // A busy meeting place answers at once instead of waiting.
            if (notes.size == count) delay(1_000)
            count = notes.size
        }
    }

    /** Two notes for one step mean a second device knows the code. */
    private fun read(notes: List<ByteArray>): Map<String, Note> {
        val found = mutableMapOf<String, Note>()
        for (data in notes.distinctBy { it.base64() }) {
            val note = decode<Note>(AesGcm.open(data, noteKey) ?: continue) ?: continue
            val name = "${note.from}${note.step}"
            if (name in found || note.from == side && left[name] != data.base64()) throw MeetingException.TwoAnswers()
            found[name] = note
        }
        return found
    }

    private fun sealed(step: Int, text: String) =
        Note(side, step, sealed = AesGcm.seal(text.toByteArray(), sending ?: throw MeetingException.Unreadable()).base64())

    private inline fun <reified T> open(note: Note): T {
        val key = receiving ?: throw MeetingException.Unreadable()
        val sealed = note.sealed?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() } ?: throw MeetingException.Unreadable()
        return AesGcm.open(sealed, key)?.let { decode<T>(it) } ?: throw MeetingException.Unreadable()
    }

    private inline fun <reified T> decode(text: ByteArray): T? = try {
        text.textOrNull()?.let { json.decodeFromString<T>(it) }
    } catch (_: SerializationException) {
        null
    }
}

/** The meeting place every mailbox has. */
class WebMeetingPlace(private val address: String, private val http: OkHttpClient = mailboxHttp) : MeetingPlace {
    @Serializable
    private class Notes(val notes: List<String>)

    override suspend fun leave(note: ByteArray, meeting: String) {
        val body = Json.encodeToString(mapOf("note" to note.base64())).toByteArray().toRequestBody()
        ask(Request.Builder().url(url(meeting)).post(body))
    }

    override suspend fun notes(meeting: String, count: Int): List<ByteArray> = try {
        json.decodeFromString<Notes>(ask(Request.Builder().url(url(meeting, "?after=$count&wait=1")))).notes.map(WebMailbox::bytes)
    } catch (_: SerializationException) {
        throw MailboxException(MailboxException.Reason.Unavailable)
    }

    private fun url(meeting: String, query: String = "") = "$address/meetings/$meeting$query".toHttpUrl()

    private suspend fun ask(request: Request.Builder): String {
        val (status, text) = http.newCall(request.build()).answer()
        return when (status) {
            in 200..299 -> text
            // Two devices leave five notes, and there is room for one more.
            409 -> throw MeetingException.TwoAnswers()
            else -> throw MailboxException(MailboxException.Reason.Unavailable)
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
