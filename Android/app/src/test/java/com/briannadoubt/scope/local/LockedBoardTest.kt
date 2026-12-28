package com.briannadoubt.scope.local

import com.briannadoubt.scope.sharedExamples
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import kotlin.random.Random

/** What one shared file holds. The iOS app and the command line read and write the same ones. */
@Serializable
private data class Example(val about: String, val packets: List<String>, val forged: List<String>, val viewers: List<Viewer>)

@Serializable
private data class Viewer(val name: String, val device: Map<String, String>, val welcome: LockedBoard.Welcome, val sees: Sees)

@Serializable
private data class Sees(
    val members: List<String>, val removed: List<String>, val conflicting: List<String>, val missing: Map<String, Int>,
    val names: Map<String, String>, val changes: Map<String, String>, val canSend: Boolean, val refused: Int,
) {
    constructor(board: LockedBoard, refused: Int) : this(
        board.members, board.removed, board.conflicting, board.missing, board.names, board.changes.toSortedMap(), board.canSend, refused,
    )
}

private fun String.bytes(): ByteArray = Base64.getDecoder().decode(this)

private fun line(id: String, text: String = "") = """{"id":"$id","kind":"comment.add","text":"$text"}"""

/** A device with its own copy of the board, which only meets others when told to. */
private class Phone(val name: String, by: Phone? = null, val device: DeviceKeys = DeviceKeys.make()) {
    val board: LockedBoard = if (by == null) LockedBoard.start(device) else LockedBoard(device, by.board.add(device.card))
    val log = mutableMapOf<String, String>()
    val id get() = device.id
    val ids get() = board.changes.keys.sorted()

    fun write(vararg lines: String) = lines.forEach { log[LockedJson.changeId(LockedJson.line(it))!!] = it }
    fun send() = board.send(log.values.toList(), name).also { take() }
    fun hear(packets: List<ByteArray>) = board.receive(packets).also { take() }

    private fun take() {
        for ((id, line) in board.changes) if (log[id].let { it == null || hash(line) < hash(it) }) log[id] = line
    }
}

private fun meet(vararg phones: Phone) = repeat(4) {
    phones.forEach { it.send() }
    val all = phones.flatMap { it.board.packets }
    phones.forEach { it.hear(all) }
}

/** A board's first key, which a device that was let in once can always open. */
private fun firstKey(phone: Phone): ByteArray {
    val welcome = phone.board.welcome
    val info = "scope key v1".toByteArray() + 0 + welcome.board.hexToByteArray() + phone.id.hexToByteArray()
    return phone.device.open(welcome.sealed.bytes(), info, welcome.key.hexToByteArray())
}

class LockedBoardTest {
    @Test
    fun theSharedPacketsOpenTheSameWayInAnyOrder() {
        val files = sharedExamples("locked-sync")
        assertTrue("${files.size} files", files.size >= 3)
        for (file in files) {
            val example = Json.decodeFromString<Example>(file.readText())
            for (viewer in example.viewers) {
                val device = DeviceKeys.from(viewer.device.getValue("sign").bytes() + viewer.device.getValue("seal").bytes())!!
                repeat(5) {
                    val board = LockedBoard(device, viewer.welcome)
                    val refused = (example.packets + example.forged).shuffled().sumOf { board.receive(listOf(it.bytes())) }
                    assertEquals("${file.name}: ${viewer.name}", viewer.sees, Sees(board, refused))
                }
            }
        }
    }

    /**
     * Writes the file the other versions check this one by. It only runs when asked:
     * `SCOPE_WRITE_PACKETS=1 ./gradlew :app:testDebugUnitTest --tests '*writePacketsForTheOthers' --rerun`
     */
    @Test
    fun writePacketsForTheOthers() {
        assumeTrue(System.getenv("SCOPE_WRITE_PACKETS") != null)
        fun change(id: String, text: String) =
            """{"v":3,"id":"01KE00000000000000000000$id","ts":"2026-12-27T10:00:00.000Z","actor":"Pixel","kind":"workspace.set",""" +
                """"payload":{"name":"$text"},"hlc":"1798365600000-000000"}"""
        val ana = Phone("Ana’s phone")
        val ben = Phone("Ben 🎨", ana)
        val cat = Phone("Cat", ana)
        val dee = Phone("Dee", ana)
        val all = listOf(ana, ben, cat, dee)
        meet(ana, ben, cat, dee)
        ben.write(change("A1", "From Ben 🎨"), change("A2", "x".repeat(1500)))
        cat.write(change("A2", "y".repeat(1500)))
        meet(ana, ben, cat, dee)
        ana.board.remove(ben.id)
        cat.board.remove(dee.id)
        meet(ana, cat)
        ana.write(change("A3", "After"), """{"id":"half","t":"\ud83d"}""")
        ana.send()
        cat.write(change("A4", "Also after"))
        meet(ana, cat)
        ben.write(change("A5", "Too late"))
        ben.send()

        val packets = all.flatMap { it.board.packets }.distinctBy { it.base64() }
        val altered = ana.board.packets.last().clone().also { it[200] = (it[200].toInt() xor 1).toByte() }
        // Signed by Cat, but it says Ana made it.
        val pretend = LockedBoard.lock("""{"device":"${ana.id}","number":1,"previous":null}""".toByteArray(), firstKey(cat), cat.board.id, cat.device)
        val forged = listOf(altered, pretend)
        val viewers = all.map { phone ->
            val board = LockedBoard(phone.device, phone.board.welcome)
            val refused = board.receive(packets + forged)
            val secret = mapOf("sign" to phone.device.secret.copyOf(32).base64(), "seal" to phone.device.secret.copyOfRange(32, 64).base64())
            Viewer(phone.name, secret, phone.board.welcome, Sees(board, refused))
        }
        val example = Example(
            "Written by the Android app: Ana removes Ben while Cat removes Dee, then they carry on",
            packets.map { it.base64() }, forged.map { it.base64() }, viewers,
        )
        val json = Json { prettyPrint = true; prettyPrintIndent = "  " }
        File(sharedExamples("locked-sync").first().parentFile, "made-by-the-android-app.json").writeText(json.encodeToString(example) + "\n")
    }

    @Test
    fun hkdfFollowsItsStandard() {
        // RFC 5869, test case 1.
        val made = hkdf(ByteArray(22) { 0x0b }, "000102030405060708090a0b0c".hexToByteArray(), "f0f1f2f3f4f5f6f7f8f9".hexToByteArray(), 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", made.toHexString())
    }

    @Test
    fun publicKeysComeFromPrivateOnes() {
        // RFC 6979, A.2.5.
        val key = P256.privateKey("c9afa9d845ba75166b5c215767b1d6934e50c3db36e89b127b8a622b120f6721".hexToByteArray())!!
        val public = "0460fed4ba255a9d31c961eb74c6356d68c049b8923b61fa6ce669622e60f29fb6" +
            "7903fe1008b8bc99a41ae9e95628bc64f2f1b20c2d7e9f5177a3c294d4462299"
        assertEquals(public, P256.publicBytes(key).toHexString())
        assertNull(P256.privateKey(ByteArray(32)))
        assertNull("a point beside the curve", P256.publicKey(public.hexToByteArray().also { it[64]++ }))
        assertNull(P256.publicKey(ByteArray(65).also { it[0] = 4 }))
    }

    @Test
    fun everyDevicesKeysAreSavedWhole() = repeat(600) {
        val device = DeviceKeys.make()
        assertEquals(64, device.secret.size)
        assertEquals(device.id, DeviceKeys.from(device.secret)!!.id)
    }

    @Test
    fun lengthsAreRoundedUp() {
        val lengths = mapOf(1 to 1024, 1024 to 1024, 1025 to 1088, 2047 to 2048, 5000 to 5120, 100_000 to 100_352, 262_145 to 270_336)
        for ((length, rounded) in lengths) assertEquals(rounded, LockedBoard.paddedLength(length))
    }

    @Test
    fun jsonIsReadByTheStrictRules() {
        fun header(text: String) = LockedJson.header(text) != null
        assertTrue(header("""{"a":[0,2147483647,true,null,"\u00e9\ud83d\ude00"],"b":{}}"""))
        val broken = listOf(
            """{"a":1,"a":2}""", """{"a":1,"\u0061":2}""", """{"a": 1}""", """{"a":1} """, "\uFEFF{}", """{"a":-1}""", """{"a":1.0}""", """{"a":1e2}""",
            """{"a":01}""", """{"a":2147483648}""", """{"a":"\ud83d"}""", """{"a":"\x"}""", "{\"a\":\"\t\"}", """{"a":tru}""", "[]", "", "{", """{"a":1,}""",
        )
        for (text in broken) assertFalse(text, header(text))
        fun nested(depth: Int) = """{"a":${"[".repeat(depth - 1)}${"]".repeat(depth - 1)}}"""
        assertTrue(header(nested(64)))
        assertFalse(header(nested(65)))
        val loose = LockedJson.line(""" { "id" : "a", "n": -1.5e+3, "whole": 3.0, "t": "x\ud83dy" }""" + "\r")!!
        assertEquals(listOf(-1500.0, 3L, "x\uFFFDy"), listOf(loose["n"].number, loose["whole"].whole, loose["t"].string))
        assertNull(LockedJson.changeId(LockedJson.line("""{"id":"a b"}""")))
    }

    @Test
    fun anAlteredPacketIsRefused() {
        val ana = Phone("Ana")
        val ben = Phone("Ben", ana)
        ben.hear(ana.board.packets)
        ana.write(line("a"))
        val packet = ana.send().single()
        for (at in listOf(17, 48, 49, 120, 700, packet.size - 1)) {
            assertEquals("byte $at", 1, ben.hear(listOf(packet.clone().also { it[at] = (it[at].toInt() xor 1).toByte() })))
        }
        for (length in listOf(0, 1, 16, 48, 64)) assertEquals("$length bytes", 1, ben.hear(listOf(packet.copyOf(length))))
        assertTrue(ben.ids.isEmpty())
        assertEquals(0, ben.hear(listOf(packet, packet)))
        assertEquals(listOf("a"), ben.ids)
        assertThrows(BoardException.WrongDevice::class.java) { LockedBoard(DeviceKeys.make(), ana.board.welcome) }
    }

    @Test
    fun aPacketForOneBoardIsRefusedOnAnother() {
        val ana = Phone("Ana")
        val body = """{"device":"${ana.id}","number":2,"previous":null}""".toByteArray()
        assertEquals(1, ana.hear(listOf(LockedBoard.lock(body, firstKey(ana), Phone("Other").board.id, ana.device))))
        assertEquals(0, ana.hear(listOf(LockedBoard.lock(body, firstKey(ana), ana.board.id, ana.device))))
    }

    @Test
    fun someoneNeverAddedIsNotListenedToEvenWithTheKey() {
        val ana = Phone("Ana")
        ana.write(line("a"))
        ana.send()
        val eve = DeviceKeys.make()
        val about = JsonObject(
            mapOf(
                "device" to JsonPrimitive(eve.id), "number" to JsonPrimitive(1), "previous" to JsonPrimitive(null as String?),
                "add" to JsonArray(listOf(JsonObject(eve.card.json))),
                "remove" to JsonArray(listOf(JsonObject(mapOf("device" to JsonPrimitive(ana.id), "last" to JsonPrimitive(0))))),
            ),
        )
        ana.hear(listOf(LockedBoard.lock("$about\n${line("evil")}".toByteArray(), firstKey(ana), ana.board.id, eve)))
        assertEquals(listOf(listOf(ana.id), emptyList(), listOf("a")), listOf(ana.board.members, ana.board.removed, ana.ids))
    }

    @Test
    fun aRemovedDeviceCantReadOrChangeAnythingNew() {
        val ana = Phone("Ana")
        val ben = Phone("Ben", ana)
        val cat = Phone("Cat", ana)
        ana.write(line("before"))
        meet(ana, ben, cat)
        ben.write(line("known"))
        meet(ben, cat)
        ana.board.remove(ben.id)
        ana.write(line("after"))
        meet(ana, cat)
        ben.write(line("late"))
        assertEquals("Ben doesn't know yet", 1, ben.send().size)
        meet(ana, ben, cat)
        assertFalse("after" in ben.ids || ben.board.canSend)
        for (phone in listOf(ana, cat)) {
            assertEquals("what Cat had from Ben reaches everyone", listOf("after", "before", "known"), phone.ids)
            assertEquals(listOf(ben.id), phone.board.removed)
        }
        assertThrows(BoardException.AddedBefore::class.java) { ana.board.add(ben.device.card) }
    }

    @Test
    fun twoRemovalsAtOnceLeaveOneKeyThatNeitherRemovedDeviceHas() {
        val ana = Phone("Ana")
        val (ben, cat, dee) = listOf("Ben", "Cat", "Dee").map { Phone(it, ana) }
        meet(ana, ben, cat, dee)
        ana.board.remove(ben.id)
        cat.board.remove(dee.id)
        meet(ana, cat)
        ana.write(line("new"))
        meet(ana, cat, ben, dee)
        assertEquals(listOf(listOf("new"), listOf("new"), emptyList(), emptyList()), listOf(ana, cat, ben, dee).map { it.ids })
    }

    @Test
    fun nobodyLocksWithAKeyARemovedDeviceCouldHave() {
        // Ben, not knowing he is out, removes Cat and makes a key. Cat still gets Ana's.
        val ana = Phone("Ana")
        val (ben, cat, dee) = listOf("Ben", "Cat", "Dee").map { Phone(it, ana) }
        meet(ana, ben, cat, dee)
        ana.board.remove(ben.id)
        ben.board.remove(cat.id)
        meet(ana, ben, cat, dee)
        for (phone in listOf(ana, dee)) {
            phone.write(line("new-${phone.name}"))
            meet(ana, ben, cat, dee)
        }
        val both = listOf("new-Ana", "new-Dee")
        assertEquals(listOf(both, both, emptyList(), emptyList()), listOf(ana, dee, ben, cat).map { it.ids })
    }

    @Test
    fun twoDevicesThatRemoveEachOtherAreBothOut() {
        val ana = Phone("Ana")
        val (ben, cat) = listOf("Ben", "Cat").map { Phone(it, ana) }
        meet(ana, ben, cat)
        ana.board.remove(ben.id)
        ben.board.remove(ana.id)
        meet(ana, ben, cat)
        for (phone in listOf(ana, ben, cat)) assertEquals(listOf(cat.id), phone.board.members)
    }

    @Test
    fun aRemovedDeviceCantLetAnotherOneIn() {
        val ana = Phone("Ana")
        val ben = Phone("Ben", ana)
        meet(ana, ben)
        ana.board.remove(ben.id)
        val eve = Phone("Eve", ben)
        eve.hear(ben.board.packets)
        eve.write(line("from-eve"))
        ana.write(line("secret"))
        meet(ana, eve)
        assertEquals(listOf(listOf("secret"), emptyList()), listOf(ana.ids, eve.ids))
        assertEquals(listOf(ana.id), ana.board.members)
    }

    @Test
    fun missingPacketsAreNoticedAndWaitedFor() {
        val ana = Phone("Ana")
        val ben = Phone("Ben", ana)
        meet(ana, ben)
        ana.write(line("1"))
        val first = ana.send()
        ana.write(line("2"))
        val second = ana.send()
        val have = ana.board.packets.size - 2
        ben.hear(second)
        assertEquals(mapOf(ana.id to have), ben.board.missing)
        assertTrue(ben.ids.isEmpty())
        // A device that lost one of its own packets doesn't reuse its number.
        val rest = ana.board.packets.filter { it !== first.single() }
        val again = LockedBoard(ana.device, ana.board.welcome, rest)
        assertFalse(again.canSend)
        assertTrue(again.send(listOf(line("3")), "Ana").isEmpty())
        again.receive(first)
        assertTrue(again.canSend)
        ben.hear(first)
        assertEquals(emptyMap<String, Int>(), ben.board.missing)
        assertEquals(listOf("1", "2"), ben.ids)
    }

    @Test
    fun aDeviceThatUsesOneNumberTwiceIsStopped() {
        val ana = Phone("Ana")
        val ben = Phone("Ben", ana)
        meet(ana, ben)
        val twin = ben.board.copy()
        ben.write(line("one"))
        ana.hear(ben.send())
        ana.hear(twin.send(listOf(line("two")), "Ben"))
        assertEquals(listOf(ben.id), ana.board.conflicting)
        assertTrue(ana.ids.isEmpty())
        ana.send()
        assertEquals("what was used already isn't lost", listOf("one"), ana.ids)
        ben.hear(ana.board.packets + twin.packets)
        assertFalse(ben.board.canSend)
    }

    @Test
    fun aPacketFromANewerVersionIsKeptAndCheckInsAreNeverSent() {
        val ana = Phone("Ana")
        val newer = ByteArray(1200) { 7 }.also { it[0] = 2 }
        assertEquals(0, ana.hear(listOf(newer)))
        assertTrue(ana.board.needsUpdate && ana.board.packets.any { it.contentEquals(newer) })
        ana.write("""{"id":"here","kind":"agent.heartbeat"}""", line("gone"))
        ana.send()
        assertEquals(listOf("gone"), ana.ids)
        assertTrue(ana.send().isEmpty())
    }

    @Test
    fun aBigBoardIsSentInPiecesEachChangeExactlyAsWritten() {
        val ana = Phone("Ana")
        val odd = "{\"id\":\"odd\", \"kind\":\"x\",  \"n\":1.0, \"t\":\"\\u00e9 \u2028 é\"}"
        ana.write(odd, *Array(3000) { line("c$it", "x".repeat(300)) })
        assertTrue(ana.send().size >= 4)
        val ben = Phone("Ben", ana)
        ben.hear(ana.board.packets)
        assertEquals(3001, ben.board.changes.size)
        assertEquals(odd, ben.board.changes["odd"])
    }

    @Test
    fun aWelcomeThatGotLostCanBeMadeAgain() {
        val ana = Phone("Ana")
        val ben = DeviceKeys.make()
        ana.board.add(ben.card)
        val before = ana.board.packets.size
        val board = LockedBoard(ben, ana.board.add(ben.card), ana.board.packets)
        assertEquals(before, ana.board.packets.size)
        assertTrue(board.canSend)
    }

    @Test
    fun keysAreSealedDifferentlyEachTimeAndOnlyForTheirDevice() {
        val (ana, ben) = List(2) { DeviceKeys.make() }
        val (info, about) = listOf("info", "about").map { it.toByteArray() }
        val sealed = Hpke.seal(ByteArray(32) { 1 }, ana.card.seal, info, about)
        assertEquals(65 + 32 + 16, sealed.size)
        assertFalse(sealed.contentEquals(Hpke.seal(ByteArray(32) { 1 }, ana.card.seal, info, about)))
        assertArrayEquals(ByteArray(32) { 1 }, ana.open(sealed, info, about))
        for (wrong in listOf<() -> ByteArray>({ ben.open(sealed, info, about) }, { ana.open(sealed, about, about) }, { ana.open(sealed, info, info) })) {
            assertThrows(java.security.GeneralSecurityException::class.java) { wrong() }
        }
    }

    @Test
    fun devicesThatComeGoAndMissEachOtherEndUpTheSame() {
        for (seed in 1..12) {
            val random = Random(seed)
            val phones = mutableListOf(Phone("p0"))
            repeat(40) { step ->
                val one = phones.random(random)
                val luck = random.nextDouble()
                when {
                    luck < 0.45 -> {
                        one.write(line("s$seed-$step"))
                        if (random.nextDouble() < 0.7) one.send()
                    }
                    luck < 0.85 -> phones.random(random).hear(one.board.packets.shuffled(random).filter { random.nextDouble() < 0.8 })
                    luck < 0.95 && phones.size < 6 && one.board.canSend -> phones += Phone("p${phones.size}", one)
                    one.board.canSend && one.board.members.size > 2 -> one.board.remove(one.board.members.filter { it != one.id }.random(random))
                }
            }
            repeat(2) { meet(*phones.toTypedArray()) }
            val here = phones.filter { it.board.canSend }
            val facts = here.map { listOf(it.board.members, it.board.removed, it.board.conflicting, it.ids, it.board.missing) }
            assertTrue("seed $seed: devices disagree", facts.distinct().size <= 1)
            for (phone in here) assertEquals("seed $seed: log and packets differ", phone.log.keys.sorted(), phone.ids)
            if (here.isNotEmpty()) assertEquals("seed $seed", here.map { it.id }.sorted(), here[0].board.members)
        }
    }
}
