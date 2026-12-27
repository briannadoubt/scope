package com.briannadoubt.scope.local

import com.briannadoubt.scope.MemoryDeviceKeys
import com.briannadoubt.scope.MemoryValues
import com.briannadoubt.scope.boardsIn
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.TicketUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A device with its own files and keys. */
class TestPhone(private val root: File, private val address: String = MailboxPlace.STANDARD, private val connect: (MailboxPlace, DeviceKeys) -> Mailbox) {
    val secrets = MemoryDeviceKeys()
    var sync = newSync()
        private set
    val boards get() = sync.boards

    private fun newSync() = DeviceSync(boardsIn(root), File(root, "devices"), secrets, address, connect = connect)

    suspend fun reopen() {
        sync = newSync()
        withContext(sync.work) { boards.open() }
        sync.open()
    }

    suspend fun start(name: String) = withContext(sync.work) { boards.start(name, name.take(2).uppercase()) }

    suspend fun delete(board: LocalBoard) = withContext(sync.work) {
        sync.deleteElsewhere(board.id)
        boards.delete(board)
    }

    suspend fun add(title: String, to: String) = withContext(sync.work) { board(to)!!.createTicket(CreateTicket(title, status = "todo")) }

    /** What is on the disk, read once more. */
    fun group() = DeviceGroup.open(File(root, "devices"), secrets)!!

    val names get() = boards.all.map { it.workspace.name!! }.sorted()
    fun board(name: String) = boards.all.firstOrNull { it.workspace.name == name }
    fun titles(name: String) = board(name)?.state?.tickets.orEmpty().map { it.title }.sorted()
    fun locked(board: LocalBoard) = boards.folder(board.id).locked
}

class DeviceSyncTest {
    @get:Rule val root = TemporaryFolder()
    private val server = TestMailboxes()
    private val scope = CoroutineScope(Dispatchers.Default)

    @After
    fun stop() {
        Device.settings = null
        scope.cancel()
    }

    private fun phone() = TestPhone(root.newFolder(), connect = server::mailbox)

    private suspend fun pair(host: TestPhone, guest: TestPhone) {
        host.sync.prepareToAdd()
        val device = DeviceKeys.make()
        guest.sync.join(host.sync.add(device.card), device)
    }

    /** One after another, never at the same time. */
    private suspend fun turns(vararg phones: TestPhone, rounds: Int = 3) = repeat(rounds) { phones.forEach { it.sync.syncOnce() } }

    private suspend fun two(vararg boards: String): Pair<TestPhone, TestPhone> {
        val ana = phone()
        val ben = phone()
        boards.forEach { ana.start(it) }
        pair(ana, ben)
        turns(ana, ben)
        return ana to ben
    }

    private fun isUpToDate(vararg phones: TestPhone) = phones.forEach { assertEquals(DeviceSync.Status.UpToDate, it.sync.status) }

    @Test
    fun addingADeviceOnceSharesEveryBoardNowAndLater() = runBlocking {
        val ana = phone()
        val ben = phone()
        ana.start("Kitchen")
        ben.start("Garden")
        ana.add("Paint", "Kitchen")
        pair(ana, ben)
        turns(ana, ben)
        assertEquals(listOf("Garden", "Kitchen"), ana.names)
        assertEquals(ana.names, ben.names)
        assertEquals(listOf("Paint"), ben.titles("Kitchen"))

        ben.start("Attic")
        ben.add("Insulate", "Attic")
        turns(ben, ana)
        assertEquals(listOf("Insulate"), ana.titles("Attic"))
        isUpToDate(ana, ben)
        assertTrue(ana.sync.members.size == 2 && ben.sync.members.first().isThisDevice)
        assertTrue(ana.sync.members.all { it.name == Device.name })
    }

    @Test
    fun aThirdDeviceGetsBoardsEveryoneHas() = runBlocking {
        val (ana, ben) = two("Kitchen")
        val cat = phone()
        ana.start("Attic")
        turns(ana, rounds = 1)
        // Ben lets Cat in without having heard of the attic yet.
        pair(ben, cat)
        turns(ben, cat, ana)
        assertEquals(listOf("Attic", "Kitchen"), cat.names)
        cat.add("From Cat", "Attic")
        turns(cat, ana, ben)
        assertEquals(listOf("From Cat"), ben.titles("Attic"))
    }

    @Test
    fun editsMadeApartMeet() = runBlocking {
        val (ana, ben) = two("Kitchen")
        ana.add("One", "Kitchen")
        ben.add("Two", "Kitchen")
        turns(ana, ben)
        assertEquals(listOf("One", "Two"), ana.titles("Kitchen"))
        assertEquals(ana.board("Kitchen")!!.state.tickets, ben.board("Kitchen")!!.state.tickets)
    }

    @Test
    fun twoDevicesThatShareOneBoardApartEndWithOneWay() = runBlocking {
        val (ana, ben) = two("Kitchen")
        val id = ana.board("Kitchen")!!.id
        // Both were taken out of a group with the board and start again on their own.
        ana.sync.leave()
        ben.sync.leave()
        ana.sync.prepareToAdd()
        turns(ana, rounds = 1)
        ben.add("Mine", "Kitchen")
        pair(ana, ben)
        turns(ana, ben)
        assertEquals(listOf("Mine"), ana.titles("Kitchen"))
        assertEquals(listOf(id), ben.boards.all.map { it.id })
        isUpToDate(ana, ben)
    }

    @Test
    fun aRemovedDeviceKeepsItsBoardsAndHearsNothingNew() = runBlocking {
        val ana = phone()
        val ben = phone()
        val cat = phone()
        ana.start("Kitchen")
        pair(ana, ben)
        pair(ana, cat)
        turns(ana, ben, cat)
        ana.sync.remove(ben.sync.members.first { it.isThisDevice }.id)
        ana.add("Secret", "Kitchen")
        turns(ana, ben, cat)
        assertEquals(listOf("Secret"), cat.titles("Kitchen"))
        assertEquals(DeviceSync.Status.Removed, ben.sync.status)
        assertTrue(ben.titles("Kitchen").isEmpty() && ben.names == listOf("Kitchen"))
        assertEquals(2, ana.sync.members.size)

        // It can be added again, with what it changed meanwhile.
        ben.add("Mine", "Kitchen")
        pair(cat, ben)
        turns(cat, ben, ana)
        assertEquals(listOf("Mine", "Secret"), ben.titles("Kitchen"))
        assertEquals(ben.titles("Kitchen"), ana.titles("Kitchen"))
    }

    /** Removing a device says how many of its packets count, also the one that let Cat in. */
    @Test
    fun whatARemovedDeviceDidBeforeStillCounts() = runBlocking {
        val (ana, ben) = two("Kitchen")
        val cat = phone()
        pair(ben, cat)
        ben.add("From Ben", "Kitchen")
        turns(ben, cat)
        cat.sync.remove(ben.sync.members.first { it.isThisDevice }.id)
        turns(cat)
        turns(ana, cat)
        ana.add("From Ana", "Kitchen")
        turns(ana, cat)
        assertEquals(listOf("From Ana", "From Ben"), ana.titles("Kitchen"))
        assertEquals(ana.titles("Kitchen"), cat.titles("Kitchen"))
    }

    /** Ana removes Ben before she heard of Cat, whom Ben just let in. */
    @Test
    fun whoeverARemovedDeviceLetInStays() = runBlocking {
        val (ana, ben) = two("Kitchen")
        val cat = phone()
        pair(ben, cat)
        turns(ben, cat)
        ana.sync.remove(ben.sync.members.first { it.isThisDevice }.id)
        ana.add("From Ana", "Kitchen")
        turns(ana, cat)
        assertEquals(listOf("From Ana"), cat.titles("Kitchen"))
        assertEquals(2, ana.sync.members.size)
        isUpToDate(ana, cat)
    }

    @Test
    fun aRecoveryCodeIsNotShownAsADevice() = runBlocking {
        val (ana, ben) = two("Kitchen")
        val code = DeviceKeys.make().card
        ana.sync.add(code)
        turns(ana, ben)
        assertEquals(3, ben.sync.members.size)
        val line = """{"id":"01KDFX00000000000000000009","kind":"device.recovery","board":"","to":"${code.id}"}"""
        withContext(ana.sync.work) { ana.group().send(listOf(line)) }
        ana.reopen()
        turns(ana, ben)
        assertEquals(2, ana.sync.members.size)
        assertEquals(2, ben.sync.members.size)
    }

    @Test
    fun oneMailboxBeingDownDoesNotHoldUpOthers() = runBlocking {
        val other = "https://other.example"
        val (ana, ben) = two("Kitchen", "Garden")
        val kitchen = ana.board("Kitchen")!!.id
        ana.sync.move(kitchen, other)
        turns(ana, ben)
        assertEquals(other, ben.sync.addresses[kitchen])
        ana.add("Paint", "Kitchen")
        turns(ana, ben)
        assertEquals("the new mailbox works", listOf("Paint"), ben.titles("Kitchen"))

        server.downAddresses += other
        ana.add("Later", "Kitchen")
        ana.add("Weed", "Garden")
        turns(ana, ben)
        assertTrue(ben.titles("Garden") == listOf("Weed") && ben.titles("Kitchen") == listOf("Paint"))
        assertEquals(DeviceSync.Status.Offline, ana.sync.status)
        server.downAddresses -= other
        turns(ana, ben)
        assertEquals(listOf("Later", "Paint"), ben.titles("Kitchen"))
        isUpToDate(ana, ben)
    }

    @Test
    fun aMailboxThatLostEverythingIsFilledAgain() = runBlocking {
        val (ana, ben) = two("Kitchen")
        server.loseEverything()
        ana.add("Still here", "Kitchen")
        turns(ben, ana)
        assertEquals(listOf("Still here"), ben.titles("Kitchen"))
        isUpToDate(ana, ben)
    }

    /** The one that made it again got ahead of a device that still remembers the old one. */
    @Test
    fun aDeviceThatMissedALostMailboxStartsOver() = runBlocking {
        val ana = phone()
        val ben = phone()
        ana.start("Kitchen")
        for (title in listOf("One", "Two", "Three")) {
            ana.add(title, "Kitchen")
            if (title == "One") pair(ana, ben)
            turns(ana, ben)
        }
        server.loseEverything()
        ben.add("Only Ben has it", "Kitchen")
        ana.add("After", "Kitchen")
        turns(ana, rounds = 2)
        turns(ben, ana)
        assertEquals(listOf("After", "One", "Only Ben has it", "Three", "Two"), ben.titles("Kitchen"))
        assertEquals(ben.titles("Kitchen"), ana.titles("Kitchen"))
    }

    @Test
    fun aFullMailboxIsReportedAndNothingIsLost() = runBlocking {
        val (ana, ben) = two("Kitchen")
        server.limit = 0
        ana.add("No room", "Kitchen")
        turns(ana, ben)
        assertEquals(DeviceSync.Status.Problem("This board's mailbox is full."), ana.sync.status)
        server.limit = Int.MAX_VALUE
        turns(ana, ben)
        assertEquals(listOf("No room"), ben.titles("Kitchen"))
    }

    @Test
    fun deletingABoardDeletesItEverywhere() = runBlocking {
        val (ana, ben) = two("Kitchen", "Garden")
        ana.delete(ana.board("Kitchen")!!)
        turns(ben, ana)
        assertTrue(ben.names == listOf("Garden") && ana.names == ben.names)
        isUpToDate(ana, ben)
        assertTrue(server.boxes.values.any { it.isDeleted && it.packets.isEmpty() })
    }

    @Test
    fun everythingGoesOnAfterClosingTheApp() = runBlocking {
        val (ana, ben) = two("Kitchen")
        ana.add("One", "Kitchen")
        ana.reopen()
        ben.reopen()
        assertTrue(ana.sync.isOn && ana.sync.members.size == 2)
        turns(ana, ben)
        assertEquals(listOf("One"), ben.titles("Kitchen"))
    }

    @Test
    fun aRestoredDeviceHasItsBoardsAndIsAddedAgain() = runBlocking {
        val (ana, ben) = two("Kitchen")
        ben.add("Only here", "Kitchen")
        // Backups leave out the keys and everything locked.
        ben.secrets.items.clear()
        for (board in ben.boards.all) assertTrue(ben.locked(board).deleteRecursively())
        ben.reopen()
        assertEquals(DeviceSync.Status.Off, ben.sync.status)
        assertEquals(listOf("Only here"), ben.titles("Kitchen"))
        pair(ana, ben)
        turns(ana, ben)
        assertTrue(ana.titles("Kitchen") == listOf("Only here") && ana.boards.all.size == 1)
    }

    /** Joining the board again would use packet numbers twice. */
    @Test
    fun aBoardWhosePacketsCantBeReadWaits() = runBlocking {
        val (ana, ben) = two("Kitchen")
        ben.add("One", "Kitchen")
        turns(ben, ana)
        val packet = ben.locked(ben.board("Kitchen")!!).listFiles()!!.first { it.extension == "packet" }
        assertTrue(packet.setReadable(false))
        ben.reopen()
        ben.add("Two", "Kitchen")
        val before = packet.parentFile!!.list()!!.toSet()
        turns(ben, ana)
        assertEquals(DeviceSync.Status.Problem(DeviceSync.SyncException.Unreadable().message!!), ben.sync.status)
        assertEquals(before, packet.parentFile!!.list()!!.toSet())
        assertTrue(packet.setReadable(true))
        ben.reopen()
        turns(ben, ana)
        assertEquals(listOf("One", "Two"), ana.titles("Kitchen"))
        isUpToDate(ben)
    }

    @Test
    fun aBoardThatCantBeOpenedCanStillBeDeletedEverywhere() = runBlocking {
        val (ana, ben) = two("Kitchen", "Garden")
        val kitchen = ben.board("Kitchen")!!
        assertTrue(ben.locked(kitchen).listFiles()!!.first { it.extension == "packet" }.setReadable(false))
        ben.reopen()
        ben.delete(ben.board("Kitchen")!!)
        ben.reopen()
        turns(ben, ana)
        assertTrue(ana.names == listOf("Garden") && ben.names == ana.names)
    }

    @Test
    fun leavingKeepsTheBoardsHere() = runBlocking {
        val (ana, ben) = two("Kitchen")
        assertThrows(DeviceSync.SyncException.HasOtherDevices::class.java) { runBlocking { pair(phone(), ben) } }
        ben.sync.leave()
        assertTrue(ben.sync.status == DeviceSync.Status.Off && ben.names == listOf("Kitchen") && ben.secrets.items.isEmpty())
        assertFalse(ben.locked(ben.boards.all[0]).exists())
        turns(ana)
        assertEquals(1, ana.sync.members.size)
        ben.reopen()
        assertNull(ben.board("Kitchen")!!.problem)
    }

    @Test
    fun aNewNameReachesTheOthers() = runBlocking {
        Device.settings = MemoryValues()
        val (ana, ben) = two("Kitchen")
        ana.sync.renameThisDevice("  Ana's phone ")
        turns(ana, ben)
        assertEquals("Ana's phone", ben.sync.members.first { !it.isThisDevice }.name)
        ana.sync.renameThisDevice(" ")
        assertEquals(Device.kind, Device.name)
    }

    @Test
    fun theMailboxNeverSeesAnythingReadable() = runBlocking {
        val (ana, ben) = two("Surprise party")
        ana.add("Balloons", "Surprise party")
        turns(ana, ben)
        assertEquals(listOf("Balloons"), ben.titles("Surprise party"))
        val words = listOf("Surprise", "Balloons", "device.board", "ws_", Device.name, "mailbox", "kind")
        for (packet in server.everything) for (word in words) assertFalse(word, String(packet, Charsets.ISO_8859_1).contains(word))
    }

    /** The loop itself, with edits arriving while both devices are awake. */
    @Test
    fun devicesThatAreAwakeKeepUp() = runBlocking {
        val ana = phone()
        val ben = phone()
        ana.start("Kitchen")
        pair(ana, ben)
        ana.sync.start(scope)
        ben.sync.start(scope)
        for (title in listOf("One", "Two")) {
            ana.add(title, "Kitchen")
            ana.sync.wake()
            eventually {
                ben.sync.wake()
                title in ben.titles("Kitchen")
            }
        }
        // What was changed last still leaves when the app does.
        ana.add("Three", "Kitchen")
        ana.sync.pause(scope)
        eventually {
            ben.sync.wake()
            "Three" in ben.titles("Kitchen")
        }
        ben.sync.pause(scope)
    }

    private suspend fun eventually(isTrue: suspend () -> Boolean) {
        repeat(300) {
            if (isTrue()) return
            delay(20)
        }
        assertTrue(isTrue())
    }

    @Test
    fun aRemovedDeviceThatIsAwakeFindsOutSoon() = runBlocking {
        val (ana, ben) = two("Kitchen")
        ben.sync.start(scope)
        delay(500)
        assertEquals(DeviceSync.Status.UpToDate, ben.sync.status)
        ana.sync.remove(ana.sync.members.first { !it.isThisDevice }.id)
        turns(ana)
        eventually { ben.sync.status == DeviceSync.Status.Removed }
        assertEquals(listOf(true), ben.sync.members.map { it.isThisDevice })
        assertTrue(ben.sync.canJoin && ben.sync.addresses.isEmpty())
        ben.sync.pause(scope)
    }

    /** Against a real mailbox: `scope mailbox`, with `SCOPE_MAILBOX` set to its address. */
    @Test
    fun theRealMailboxWorks() = runBlocking {
        val address = System.getenv("SCOPE_MAILBOX")?.let(MailboxPlace::address)
        assumeTrue(address != null)
        val ana = TestPhone(root.newFolder(), address!!) { place, device -> WebMailbox(place, device) }
        val ben = TestPhone(root.newFolder(), address) { place, device -> WebMailbox(place, device) }
        ana.start("Kitchen")
        ana.add("Paint", "Kitchen")
        ana.sync.prepareToAdd()
        val (shower, code) = Meeting.showing(MeetingCode.Role.HasBoards, address, ::WebMeetingPlace)
        val scanner = Meeting.scanned(MeetingCode.from(code.link)!!, ::WebMeetingPlace)
        val device = DeviceKeys.make()
        val asking = async(Dispatchers.IO) {
            scanner.meet()
            scanner.askToJoin(device, "Ben")
        }
        shower.meet()
        val guest = shower.guest()
        assertEquals("Ben", guest.name)
        assertEquals(shower.emoji, scanner.emoji)
        shower.letIn(ana.sync.add(guest.card))
        ben.sync.join(asking.await(), device)
        turns(ana, ben)
        assertEquals(listOf("Paint"), ben.titles("Kitchen"))
        // Waiting for news works, too.
        ben.sync.openBoard = { ben.boards.all[0].id }
        ben.sync.start(scope)
        delay(500)
        withContext(ana.sync.work) { ana.board("Kitchen")!!.run { updateTicket(state.tickets[0].id, TicketUpdate("Paint the wall")) } }
        turns(ana, rounds = 1)
        eventually { ben.titles("Kitchen") == listOf("Paint the wall") }
        ben.sync.pause(scope)
        delay(500)
        ana.sync.remove(ana.sync.members.first { !it.isThisDevice }.id)
        turns(ana, ben)
        assertEquals(DeviceSync.Status.Removed, ben.sync.status)
    }
}
