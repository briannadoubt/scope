package com.briannadoubt.scope.local

import com.briannadoubt.scope.sharedExamples
import com.briannadoubt.scope.store.AddingDevice
import com.briannadoubt.scope.store.Owner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingTest {
    @get:Rule val root = TemporaryFolder()
    private val place = TestMailboxes()
    private val address = MailboxPlace.STANDARD
    private val scope = CoroutineScope(Dispatchers.Default)
    private val invitation = DeviceSync.Invitation(LockedBoard.Welcome("b", "k", "s"), MailboxPlace.new())

    @After
    fun stop() = scope.cancel()

    private fun bothMeet(role: MeetingCode.Role = MeetingCode.Role.HasBoards): Pair<Meeting, Meeting> = runBlocking {
        val (shower, code) = Meeting.showing(role, address) { place }
        val scanner = Meeting.scanned(MeetingCode.from(" ${code.link}\n")!!) { place }
        launch { shower.meet() }
        scanner.meet()
        shower to scanner
    }

    private fun fails(work: suspend () -> Unit) = assertThrows(MeetingException::class.java) { runBlocking { work() } }

    @Test
    fun bothSeeTheSameEmojiAndTheGuestIsLetIn() = runBlocking {
        val (shower, scanner) = bothMeet()
        assertEquals(5, shower.emoji.size)
        assertEquals(shower.emoji, scanner.emoji)
        val device = DeviceKeys.make()
        val answer = async { scanner.askToJoin(device, "Ben's tablet") }
        val guest = shower.guest()
        assertEquals("Ben's tablet", guest.name)
        assertEquals(device.id, guest.card.id)
        shower.checkForOthers()
        shower.letIn(invitation)
        assertEquals(invitation, answer.await())
    }

    @Test
    fun theDeviceShowingTheCodeCanBeTheNewOne() = runBlocking {
        val (shower, scanner) = bothMeet(MeetingCode.Role.WantsIn)
        val device = DeviceKeys.make()
        val answer = async { shower.askToJoin(device, "Phone") }
        assertEquals(device.id, scanner.guest().card.id)
        scanner.letIn(invitation)
        assertEquals(invitation, answer.await())
    }

    @Test
    fun sayingNoIsPassedOn() = runBlocking {
        val (shower, scanner) = bothMeet()
        val answer = async(Dispatchers.Default) { runCatching { scanner.askToJoin(DeviceKeys.make(), "Ben") } }
        shower.guest()
        shower.decline()
        assertTrue(answer.await().exceptionOrNull() is MeetingException.Declined)
    }

    @Test
    fun aSecondDeviceWithTheSameCodeStopsEverything() = runBlocking {
        val (shower, code) = Meeting.showing(MeetingCode.Role.HasBoards, address) { place }
        val scanner = Meeting.scanned(code) { place }
        val stranger = Meeting.scanned(code) { place }
        val one = launch { shower.meet() }
        scanner.meet()
        one.join()
        scope.launch { runCatching { scanner.askToJoin(DeviceKeys.make(), "Ben") } }
        shower.guest()
        fails { stranger.meet() }
        fails { shower.checkForOthers() }
        Unit
    }

    /**
     * Someone who photographed the code and controls the mailbox can stand between the two,
     * but then the emoji differ.
     */
    @Test
    fun somebodyInBetweenShows() = runBlocking {
        val left = TestMailboxes()
        val right = TestMailboxes()
        val (shower, code) = Meeting.showing(MeetingCode.Role.HasBoards, address) { left }
        val scanner = Meeting.scanned(code) { right }
        val toShower = Meeting.scanned(code) { left }
        val one = launch { shower.meet() }
        toShower.meet()
        one.join()
        // Towards the scanner, the best they can do is make up the other side's number.
        val (id, notes) = left.meetings.entries.first()
        val two = launch { scanner.meet() }
        right.notes(id, 0)
        right.leave(notes[1], id)
        two.join()
        assertNotEquals(shower.emoji, scanner.emoji)
    }

    private fun adding(letsIn: Boolean, phone: TestPhone, checkOwner: suspend () -> Unit = {}) =
        AddingDevice(letsIn, phone.sync, scope, checkOwner) { place }

    private fun phone() = TestPhone(root.newFolder(), connect = place::mailbox)

    private suspend fun <T : Any> until(ready: () -> T?): T {
        repeat(400) {
            ready()?.let { return it }
            delay(10)
        }
        return ready() ?: throw AssertionError("It never happened")
    }

    private suspend fun code(adding: AddingDevice) = until { (adding.step as? AddingDevice.Step.Showing)?.code }
    private suspend fun asked(host: AddingDevice) = until { (host.step as? AddingDevice.Step.Comparing)?.takeIf { it.asking != null } }

    /** The whole way, as the screens go through it. */
    private fun addThroughTheScreens(theOneWithBoardsShows: Boolean) = runBlocking {
        val ana = phone()
        val ben = phone()
        ana.start("Kitchen")
        var checks = 0
        val host = adding(true, ana) { checks += 1 }
        // Whoever scans learns from the code which side it is on.
        val guest = adding(theOneWithBoardsShows, ben) { checks += 10 }
        val (shower, scanner) = if (theOneWithBoardsShows) host to guest else guest to host
        shower.show()
        scanner.answer(code(shower))
        val shown = asked(host).emoji
        until { (guest.step as? AddingDevice.Step.Comparing) }.let { assertEquals(AddingDevice.Step.Comparing(shown, null), it) }
        assertEquals("nothing is shared before the person agrees", DeviceSync.Status.Off, ben.sync.status)
        host.letIn()
        until { (guest.step as? AddingDevice.Step.Done) }
        assertEquals(AddingDevice.Step.Done(Device.name), until { host.step as? AddingDevice.Step.Done })
        assertEquals(1, checks)
        repeat(2) {
            ana.sync.syncOnce()
            ben.sync.syncOnce()
        }
        assertEquals(listOf("Kitchen"), ben.names)
    }

    @Test
    fun addingWhenTheOneWithBoardsShowsTheCode() = addThroughTheScreens(true)

    @Test
    fun addingWhenTheNewOneShowsTheCode() = addThroughTheScreens(false)

    @Test
    fun closingTheScreenTurnsTheOtherDeviceAway() = runBlocking {
        val ana = phone()
        val ben = phone()
        val host = adding(true, ana)
        val guest = adding(false, ben)
        host.show()
        guest.answer(code(host))
        asked(host)
        host.stop()
        assertEquals("The other device said no.", until { (guest.step as? AddingDevice.Step.Failed)?.problem })
        assertTrue(ana.sync.members.size == 1 && ben.sync.status == DeviceSync.Status.Off)
    }

    @Test
    fun withoutTheOwnerNoCodeIsShown() = runBlocking {
        val ana = phone()
        val owner = Owner()
        val host = adding(true, ana, owner::check)
        host.show()
        until { owner.request }.complete(false)
        until { host.step as? AddingDevice.Step.Failed }
        assertEquals(DeviceSync.Status.Off, ana.sync.status)
        assertNull(owner.request)
    }

    @Test
    fun anUndeliveredInvitationLetsNobodyIn() = runBlocking {
        val ana = phone()
        val ben = phone()
        val host = AddingDevice(true, ana.sync, scope, {}) {
            object : MeetingPlace by place {
                override suspend fun leave(note: ByteArray, meeting: String) {
                    if (ana.sync.members.size > 1) throw OfflineException(java.io.IOException("gone"))
                    place.leave(note, meeting)
                }
            }
        }
        val guest = adding(false, ben)
        host.show()
        guest.answer(code(host))
        asked(host)
        host.letIn()
        until { host.step as? AddingDevice.Step.Failed }
        assertEquals(1, ana.sync.members.size)
    }

    @Serializable
    private class Side(val privateKey: String, val key: String, val nonce: String)

    @Serializable
    private class Example(
        val about: String, val code: String, val secret: String, val a: Side, val b: Side, val meeting: String, val noteKey: String,
        val commit: String, val fromA: String, val fromB: String, val emoji: List<String>,
    )

    /** Worked out by a script that shares no code with the app. */
    @Test
    fun theSharedExampleComesOutTheSame() {
        val example = Json.decodeFromString<Example>(sharedExamples("locked-sync/meeting").single().readText())
        fun bytes(text: String, count: Int) = text.base64Bytes(count)!!
        val code = MeetingCode.from(example.code)!!
        assertArrayEquals(bytes(example.secret, 16), code.secret)
        assertArrayEquals(bytes(example.a.key, 33), code.key)
        assertEquals(MeetingCode.Role.HasBoards, code.role)
        assertEquals(example.code, code.link)
        val (id, key) = Meeting.placeFor(code.secret)
        assertEquals(example.meeting, id)
        assertEquals(example.noteKey, key.base64())
        assertEquals(example.commit, Meeting.promise(bytes(example.b.key, 33), bytes(example.b.nonce, 16)).base64())
        for ((mine, theirs, isShowing) in listOf(Triple(example.a, example.b, true), Triple(example.b, example.a, false))) {
            val made = Meeting.agree(
                bytes(mine.privateKey, 32), bytes(theirs.key, 33), isShowing, bytes(example.a.nonce, 16), bytes(example.b.nonce, 16),
            )!!
            assertEquals(example.fromA, made.shower.base64())
            assertEquals(example.fromB, made.scanner.base64())
            assertEquals(example.emoji, made.emoji)
        }
    }

    @Test
    fun pointsCanBeWrittenShorter() = repeat(50) {
        val point = P256.publicBytes(P256.privateKey(P256.newPrivateKey())!!)
        assertArrayEquals(point, P256.expanded(P256.compressed(point)))
        assertNull(P256.expanded(point))
        assertNull(P256.expanded(ByteArray(33) { 2.toByte() }.also { it[1] = -1; for (i in 1..32) it[i] = -1 }))
    }

    @Test
    fun codesThatAreNotOursAreIgnored() {
        for (text in listOf("", "https://example.com", "scope://add-device", "scope://add-device?r=share&s=AA&k=AA&m=https://a.example", "scope://add-device?r=%")) {
            assertNull(text, MeetingCode.from(text))
        }
        assertEquals(64, Meeting.pictures.toSet().size)
        val own = Meeting.showing(MeetingCode.Role.WantsIn, "https://a.example:8443/50%25+a&b") { place }.second
        assertEquals(own, MeetingCode.from(own.link))
        assertEquals("https://a.example:8443/50%25+a&b", MeetingCode.from(own.link)!!.address)
        assertFalse("&b" in own.link)
    }

    @Test
    fun mailboxAddresses() {
        assertEquals("https://mail.example.com/box", MailboxPlace.address(" mail.example.com/box/ "))
        assertNotNull(MailboxPlace.address("http://localhost:4330"))
        for (text in listOf("", "http://mail.example.com", "ftp://a.example", "https://a.example/?x=1", "https://me:you@a.example")) {
            assertNull(text, MailboxPlace.address(text))
        }
    }
}
