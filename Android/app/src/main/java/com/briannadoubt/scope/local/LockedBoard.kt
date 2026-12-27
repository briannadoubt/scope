package com.briannadoubt.scope.local

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.PrivateKey
import java.security.PublicKey

/**
 * Locks a board's changes so only its own devices can open them, and works out
 * which packets from which devices count. `docs/locked-sync-format.md` is the
 * format, shared with the iOS app and the command line's `src/locked-board.js`.
 *
 * Nothing here stores or sends anything: see [LockedStore].
 */
class LockedBoard private constructor(
    val device: DeviceKeys,
    val welcome: Welcome,
    private val held: LinkedHashMap<String, Held>,
    private val keys: MutableMap<String, ByteArray>,
) {
    val id: String get() = welcome.board
    var members: List<String> = emptyList()
        private set
    var removed: List<String> = emptyList()
        private set

    /** Devices that used one packet number twice. Nothing from them counts after that. */
    var conflicting: List<String> = emptyList()
        private set

    /** Members with packets that exist but aren't here, and how many of theirs are. */
    var missing: Map<String, Int> = emptyMap()
        private set
    var names: Map<String, String> = emptyMap()
        private set

    /** Every change that counts, by id, exactly as it was written. */
    var changes: Map<String, String> = emptyMap()
        private set

    /** Whether a newer version of Scope made some of the packets. */
    var needsUpdate = false
        private set

    private var known = mapOf<String, Known>()
    private var chains = mapOf<String, Chain>()
    private var used = mapOf<String, List<Content>>()
    private var genuine = listOf<Content>()

    /** Every version of every change that counts. */
    private var sent = setOf<String>()

    /**
     * What a new device needs to open its first packets: the board's first key,
     * sealed for that device alone.
     */
    @Serializable
    data class Welcome(val board: String, val key: String, val sealed: String)

    companion object {
        private const val VERSION: Byte = 1
        private const val HEADER = 1 + 16 + 32
        private const val SIGNATURE = 64
        private const val SMALLEST = 1024

        /** Roughly how much one packet holds, so a big board is sent in pieces. */
        private const val PACKET_BYTES = 256 * 1024

        /**
         * In bytes. A bigger change stays on this device, so that it can't hold up the
         * others in a mailbox that has no room for its packet.
         */
        const val LONGEST_CHANGE = 1024 * 1024

        /** Kinds that say what a device is doing right now, not what changed. */
        private val staysHere = setOf("agent.heartbeat")

        /** A board only [device] can open so far. */
        fun start(device: DeviceKeys): LockedBoard {
            val random = randomBytes(16)
            val id = boardId(device.card, random)
            val board = LockedBoard(device, seal(randomBytes(32), id, device.card))
            board.add(mapOf("start" to JsonObject(device.card.json + ("random" to JsonPrimitive(random.base64())))))
            return board
        }

        private fun label(text: String) = text.toByteArray() + 0

        private fun boardId(card: DeviceKeys.Card, random: ByteArray) =
            sha256(label("scope board v1"), card.sign, card.seal, random).toHexString()

        private fun keyId(key: ByteArray) = sha256(label("scope key id v1"), key).copyOf(16).toHexString()

        /** Padmé: rounded up so that a length says little about what was locked. */
        internal fun paddedLength(length: Int): Int {
            val size = maxOf(length, SMALLEST)
            val exponent = 31 - size.countLeadingZeroBits()
            val step = 1 shl (exponent - (31 - exponent.countLeadingZeroBits()) - 1)
            return (size + step - 1) / step * step
        }

        private fun cipher(key: ByteArray, board: String, header: ByteArray): Pair<ByteArray, ByteArray> {
            val made = hkdf(key, header.copyOfRange(17, HEADER), label("scope packet v1") + board.hexToByteArray(), 44)
            return made.copyOf(32) to made.copyOfRange(32, 44)
        }

        private fun signedBytes(board: String, header: ByteArray, body: ByteArray) =
            label("scope signature v1") + board.hexToByteArray() + header + body

        internal fun lock(body: ByteArray, key: ByteArray, board: String, device: DeviceKeys): ByteArray {
            val header = byteArrayOf(VERSION) + keyId(key).hexToByteArray() + randomBytes(32)
            val inside = ByteBuffer.allocate(paddedLength(SIGNATURE + 4 + body.size))
                .put(device.sign(signedBytes(board, header, body))).putInt(body.size).put(body).array()
            val (lock, nonce) = cipher(key, board, header)
            return header + AesGcm.seal(inside, lock, nonce, header)
        }

        /** What a packet holds, before its signature is checked. Null if it was altered. */
        private fun unlock(packet: ByteArray, key: ByteArray, board: String): Content? {
            if (packet.size < HEADER + AesGcm.TAG + SIGNATURE + 4) return null
            val header = packet.copyOf(HEADER)
            val (lock, nonce) = cipher(key, board, header)
            val inside = try {
                AesGcm.open(packet.copyOfRange(HEADER, packet.size), lock, nonce, header)
            } catch (_: GeneralSecurityException) {
                return null
            }
            val length = ByteBuffer.wrap(inside).getInt(SIGNATURE)
            if (length !in 0..inside.size - SIGNATURE - 4) return null
            val body = inside.copyOfRange(SIGNATURE + 4, SIGNATURE + 4 + length)
            return Content.read(body, signedBytes(board, header, body), inside.copyOf(SIGNATURE))
        }

        // Handing over keys

        private fun info(board: String, device: String) =
            label("scope key v1") + board.hexToByteArray() + device.hexToByteArray()

        private fun seal(key: ByteArray, board: String, card: DeviceKeys.Card): Welcome {
            val id = keyId(key)
            return Welcome(board, id, Hpke.seal(key, card.seal, info(board, card.id), id.hexToByteArray()).base64())
        }

        private fun open(sealed: String, key: String, board: String, device: DeviceKeys): ByteArray? {
            val id = key.hexBytes(16) ?: return null
            val data = sealed.base64Bytes(Hpke.POINT + 32 + AesGcm.TAG) ?: return null
            return try {
                device.open(data, info(board, device.id), id).takeIf { keyId(it) == key }
            } catch (_: GeneralSecurityException) {
                null
            }
        }
    }

    /** A board from what was saved, or from the welcome another device made. */
    constructor(device: DeviceKeys, welcome: Welcome, packets: List<ByteArray> = emptyList()) :
        this(device, welcome, LinkedHashMap(), mutableMapOf()) {
        if (welcome.board.hexBytes(32) == null) throw BoardException.WrongDevice()
        keys[welcome.key] = open(welcome.sealed, welcome.key, welcome.board, device) ?: throw BoardException.WrongDevice()
        receive(packets)
    }

    /** One that can change without changing this one. */
    fun copy() = LockedBoard(device, welcome, LinkedHashMap(held), keys.toMutableMap()).also {
        it.workOut()
    }

    /** The public keys of a device that was ever added. */
    fun card(device: String): DeviceKeys.Card? = known[device]?.card

    /** Each device's own packets are in the order it made them. */
    val packets: List<ByteArray> get() = held.values.sortedBy { it.content?.number ?: 0 }.map { it.bytes }

    /** Takes in packets in any order. Returns how many were refused as altered or forged. */
    fun receive(packets: List<ByteArray>): Int {
        for (packet in packets) if (packet.isNotEmpty()) held.getOrPut(sha256(packet).toHexString()) { Held(packet) }
        return packets.count { it.isEmpty() } + workOut()
    }

    // What counts

    private fun workOut(): Int {
        var refused = 0
        var starter: String? = null
        val known = mutableMapOf<String, Known>()
        needsUpdate = false
        fun learn(card: DeviceKeys.Card, by: Pair<String, Int>?) {
            val device = known.getOrPut(card.id) { Known(card) }
            if (by != null) device.addedBy += by
        }

        // Opening a packet can bring a key or a device that opens another one.
        val unread = held.keys.toMutableSet()
        var changed = true
        while (changed) {
            changed = false
            for (hash in unread.toList()) {
                val packet = held.getValue(hash)
                fun refuse() {
                    held.remove(hash)
                    unread.remove(hash)
                    refused++
                }
                if (packet.bytes[0] != VERSION) {
                    needsUpdate = true
                    unread.remove(hash)
                    continue
                }
                if (packet.content == null) {
                    val key = packet.bytes.takeIf { it.size >= HEADER + AesGcm.TAG }
                        ?.let { keys[it.copyOfRange(1, 17).toHexString()] ?: continue }
                    packet.content = key?.let { unlock(packet.bytes, it, id) }
                }
                val content = packet.content
                if (content == null) {
                    refuse()
                    continue
                }
                val start = startingCard(content)
                start?.let { learn(it, null) }
                val author = known[content.device] ?: continue
                if (!packet.isGenuine) {
                    if (!author.card.signed(content.signed, content.signature)) {
                        refuse()
                        continue
                    }
                    packet.isGenuine = true
                }
                unread.remove(hash)
                changed = true
                if (start != null) starter = content.device
                for (item in content.list("add")) DeviceKeys.Card.from(item)?.let { learn(it, content.device to content.number) }
                for (item in content.list("keys")) {
                    val key = item["key"].string ?: continue
                    if (item["to"].string != device.id || key in keys) continue
                    open(item["sealed"].string ?: continue, key, id, device)?.let { keys[key] = it }
                }
            }
        }

        genuine = held.values.filter { it.isGenuine }.mapNotNull { it.content }
        val last = mutableMapOf<String, Int>()
        for (content in genuine) for (item in content.list("remove")) {
            val device = item["device"].string?.takeIf { it in known } ?: continue
            val number = item["last"].count ?: continue
            last[device] = minOf(number, last[device] ?: number)
        }
        chains = genuine.groupBy { it.device }.mapValues { Chain(it.value) }
        fun usable(device: String) = minOf(chains[device]?.packets?.size ?: 0, last[device] ?: Int.MAX_VALUE)
        val added = LinkedHashSet<String>()
        val next = ArrayDeque(listOfNotNull(starter))
        while (next.isNotEmpty()) {
            val by = next.removeFirst()
            if (!added.add(by)) continue
            for ((device, facts) in known) {
                if (device !in added && facts.addedBy.any { (adder, number) -> adder == by && number <= usable(by) }) next += device
            }
        }
        this.known = known
        used = added.sorted().associateWith { chains[it]?.packets.orEmpty().take(usable(it)) }
        removed = last.keys.sorted()
        members = used.keys.filter { it !in last }
        conflicting = chains.filterValues { it.hasConflict }.keys.sorted()

        val names = mutableMapOf<String, String>()
        val sent = mutableSetOf<String>()
        val kept = mutableMapOf<String, Change>()
        for ((device, contents) in used) for (content in contents) {
            content.about["name"].string?.let { names[device] = it }
            for (change in content.changes) {
                sent += change.hash
                if (kept[change.id].let { it == null || change.hash < it.hash }) kept[change.id] = change
            }
        }
        this.names = names
        this.sent = sent
        changes = kept.mapValues { it.value.line }

        val mentioned = mutableMapOf<String, Int>()
        for (content in members.flatMap(used::getValue)) {
            for ((device, number) in content.about["seen"] as? JsonObject ?: continue) {
                mentioned[device] = maxOf(number.count ?: continue, mentioned[device] ?: 0)
            }
        }
        missing = members.mapNotNull { member ->
            val chain = chains[member] ?: Chain(emptyList())
            val exist = maxOf(chain.newest, mentioned[member] ?: 0)
            if (!chain.hasConflict && exist > chain.packets.size) member to chain.packets.size else null
        }.toMap()
        return refused
    }

    /** The device that started this board, if this is the packet it started it with. */
    private fun startingCard(content: Content): DeviceKeys.Card? {
        val start = content.about["start"] as? JsonObject ?: return null
        if (content.number != 1) return null
        val card = DeviceKeys.Card.from(start)?.takeIf { it.id == content.device } ?: return null
        val random = start["random"].string?.base64Bytes(16) ?: return null
        return card.takeIf { boardId(it, random) == id }
    }

    // Sending

    /** Not while some of its own packets are missing here, since it could use a number twice. */
    val canSend: Boolean
        get() = device.id in members && chains[device.id].let { it == null || !it.hasConflict && it.newest <= it.packets.size }

    /**
     * Locks every change in [lines] that the other devices can't have yet.
     * Returns the new packets, which are also in [packets].
     */
    fun send(lines: List<String>, name: String): List<ByteArray> {
        if (!canSend) return emptyList()
        val unsent = lines.filter { line ->
            // Half an emoji can't be written down, so it would come out as another change.
            val change = line.takeIf { it.toByteArray().size <= LONGEST_CHANGE && it.wellFormed() == it }?.let(Change::read)
            change != null && change.hash !in sent && change.kind !in staysHere
        }
        var handOver = gaps()
        val news = mutableMapOf<String, JsonElement>()
        var key = if (unsent.isEmpty()) null else cleanKey()
        if (unsent.isNotEmpty() && key == null) {
            key = makeKey()
            news["make"] = JsonArray(listOf(JsonPrimitive(key)))
            handOver = handOver + members.map { key to it }
        }
        val made = mutableListOf<ByteArray>()
        if (handOver.isNotEmpty()) made += add(news + ("keys" to sealed(handOver)))
        var start = 0
        while (start < unsent.size) {
            var end = start
            var size = 0
            while (end < unsent.size && (end == start || size < PACKET_BYTES)) size += unsent[end++].toByteArray().size + 1
            made += add(mapOf("name" to JsonPrimitive(name)), unsent.subList(start, end), key!!)
            start = end
        }
        return made
    }

    /**
     * Lets another device in. The welcome is for that device; a packet tells the others.
     * For a member it only makes a new welcome, in case the first one got lost.
     */
    fun add(card: DeviceKeys.Card): Welcome {
        if (!canSend) throw BoardException.NotAMember()
        val welcome = seal(keys.getValue(welcome.key), id, card)
        if (card.id in members) return welcome
        if (card.id in known) throw BoardException.AddedBefore()
        val others = keys.keys.sorted().filter { it != welcome.key }.map { handedTo(card, it) }
        add(mapOf("add" to JsonArray(listOf(JsonObject(card.json))), "keys" to JsonArray(others)))
        return welcome
    }

    /** Shuts a device out and gives the others a new key. */
    fun remove(device: String) {
        if (!canSend) throw BoardException.NotAMember()
        if (device in removed) return
        if (device !in members) throw BoardException.NotOnThisBoard()
        val isThisDevice = device == this.device.id
        val last = used.getValue(device).size + if (isThisDevice) 1 else 0
        val news = mutableMapOf<String, JsonElement>(
            "remove" to JsonArray(listOf(JsonObject(mapOf("device" to JsonPrimitive(device), "last" to JsonPrimitive(last))))),
        )
        if (!isThisDevice) {
            val key = makeKey()
            news["make"] = JsonArray(listOf(JsonPrimitive(key)))
            news["keys"] = sealed(members.filter { it != device }.map { key to it })
        }
        add(news)
    }

    /** Who each key was given to, by these packets. A device that gives a key also has it. */
    private fun given(contents: List<Content>): Map<String, Set<String>> {
        val given = mutableMapOf(welcome.key to known.keys.toMutableSet())
        for (content in contents) for (item in content.list("keys")) {
            val key = item["key"].string ?: continue
            given.getOrPut(key) { mutableSetOf() } += listOf(content.device, item["to"].string ?: continue)
        }
        return given
    }

    /**
     * A key only members can have: one of them made it, and none of them gave it to anyone
     * who is out by now. What a removed device says about keys is never relied on, or it
     * could have changes locked with a key it knows.
     */
    private fun cleanKey(): String? {
        val made = members.flatMap(used::getValue).flatMap { it.about["make"].strings.orEmpty() } + welcome.key
        return given(genuine.filter { it.device in members })
            .filter { (key, who) -> key in made && key in keys && members.containsAll(who) }.keys.minOrNull()
    }

    /** Keys that some member hasn't been given by another member. */
    private fun gaps(): List<Pair<String, String>> {
        val given = given(members.flatMap(used::getValue))
        return keys.keys.sorted().flatMap { key -> members.filter { it !in given[key].orEmpty() }.map { key to it } }
    }

    private fun makeKey(): String {
        val key = randomBytes(32)
        return keyId(key).also { keys[it] = key }
    }

    private fun handedTo(card: DeviceKeys.Card, key: String): JsonObject {
        val sealed = seal(keys.getValue(key), id, card).sealed
        return JsonObject(mapOf("key" to key, "to" to card.id, "sealed" to sealed).mapValues { JsonPrimitive(it.value) })
    }

    private fun sealed(list: List<Pair<String, String>>) = JsonArray(list.map { (key, to) -> handedTo(known.getValue(to).card, key) })

    private fun add(news: Map<String, JsonElement>, lines: List<String> = emptyList(), key: String = welcome.key): ByteArray {
        val mine = chains[device.id]?.packets.orEmpty()
        val seen = used.filter { it.key != device.id && it.value.isNotEmpty() }.mapValues { JsonPrimitive(it.value.size) }
        val about = JsonObject(
            news + mapOf(
                "device" to JsonPrimitive(device.id),
                "number" to JsonPrimitive(mine.size + 1),
                "previous" to JsonPrimitive(mine.lastOrNull()?.fingerprint),
                "seen" to JsonObject(seen),
            ),
        )
        val body = (listOf(about.toString().wellFormed()) + lines).joinToString("\n").toByteArray()
        val packet = lock(body, keys.getValue(key), id, device)
        val count = held.size
        receive(listOf(packet))
        if (held.size == count) throw BoardException.NotReadable()
        return packet
    }

    // Packets

    private class Held(val bytes: ByteArray) {
        var content: Content? = null

        /** Whether its signature is by the device it says made it. */
        var isGenuine = false
    }

    private class Known(val card: DeviceKeys.Card) {
        val addedBy = mutableListOf<Pair<String, Int>>()
    }

    /** [hash] tells two versions of one change apart. Every device keeps the lowest. */
    private class Change(val id: String, val kind: String?, val line: String, val hash: String) {
        companion object {
            fun read(line: String): Change? {
                val fields = LockedJson.line(line)
                return Change(LockedJson.changeId(fields) ?: return null, fields?.get("kind").string, line, hash(line))
            }
        }
    }

    private class Content(
        val about: JsonObject,
        val device: String,
        val number: Int,
        val changes: List<Change>,
        val signed: ByteArray,
        val signature: ByteArray,
    ) {
        val fingerprint = sha256(signed).toHexString()

        fun list(field: String) = (about[field] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

        companion object {
            fun read(body: ByteArray, signed: ByteArray, signature: ByteArray): Content? {
                val lines = body.textOrNull()?.split('\n') ?: return null
                val about = LockedJson.header(lines[0]) ?: return null
                val device = about["device"].string?.takeIf { it.hexBytes(16) != null } ?: return null
                val number = about["number"].count?.takeIf { it >= 1 } ?: return null
                return Content(about, device, number, lines.drop(1).mapNotNull(Change::read), signed, signature)
            }
        }
    }

    /** One device's packets in order, up to the first that is missing or conflicting. */
    private class Chain(contents: List<Content>) {
        val packets: List<Content>
        val hasConflict: Boolean
        val newest: Int

        init {
            val byNumber = contents.groupBy { it.number }.mapValues { (_, versions) -> versions.distinctBy { it.fingerprint } }
            val packets = mutableListOf<Content>()
            var breaks = false
            while (!breaks) {
                val packet = byNumber[packets.size + 1]?.singleOrNull() ?: break
                breaks = packet.about["previous"] != JsonPrimitive(packets.lastOrNull()?.fingerprint)
                if (!breaks) packets += packet
            }
            this.packets = packets
            // Two packets with one number are a conflict even while an earlier one is missing.
            hasConflict = breaks || byNumber.values.any { it.size > 1 }
            newest = byNumber.keys.maxOrNull() ?: 0
        }
    }
}

/** A packet's numbers are never negative, and small enough for an `Int`. */
private val JsonElement?.count: Int? get() = whole?.toInt()

/** What two versions of a change are compared by. */
internal fun hash(line: String) = sha256(line.toByteArray()).toHexString()

/** A device's private keys: one to sign packets, one to be handed board keys. */
class DeviceKeys private constructor(
    /** Both private keys, for a [DeviceKeyStore] and nowhere else. */
    val secret: ByteArray,
    private val signing: PrivateKey,
    private val sealing: PrivateKey,
) {
    val card = Card.from(P256.publicBytes(signing), P256.publicBytes(sealing))!!
    val id: String get() = card.id

    fun sign(data: ByteArray): ByteArray = P256.sign(signing, data)

    internal fun open(sealed: ByteArray, info: ByteArray, about: ByteArray) = Hpke.open(sealed, sealing, card.seal, info, about)

    companion object {
        fun make(): DeviceKeys = from(P256.newPrivateKey() + P256.newPrivateKey())!!

        /** Null if these aren't two private keys. */
        fun from(secret: ByteArray): DeviceKeys? {
            if (secret.size != 64) return null
            return DeviceKeys(
                secret,
                P256.privateKey(secret.copyOf(32)) ?: return null,
                P256.privateKey(secret.copyOfRange(32, 64)) ?: return null,
            )
        }
    }

    /** The public half, which other devices need to add this one. */
    class Card private constructor(val sign: ByteArray, val seal: ByteArray, private val verifying: PublicKey) {
        val id: String = sha256("scope device v1".toByteArray() + 0, sign, seal).copyOf(16).toHexString()

        val json: Map<String, JsonElement> get() = mapOf("sign" to JsonPrimitive(sign.base64()), "seal" to JsonPrimitive(seal.base64()))

        fun signed(data: ByteArray, signature: ByteArray): Boolean = P256.verify(verifying, data, signature)

        companion object {
            /** Null if these aren't two public keys. */
            fun from(sign: ByteArray, seal: ByteArray): Card? {
                P256.publicKey(seal) ?: return null
                return Card(sign, seal, P256.publicKey(sign) ?: return null)
            }

            fun from(json: JsonObject): Card? =
                from(json["sign"].string?.base64Bytes(65) ?: return null, json["seal"].string?.base64Bytes(65) ?: return null)
        }
    }
}
