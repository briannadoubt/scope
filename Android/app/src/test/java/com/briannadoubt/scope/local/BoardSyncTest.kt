package com.briannadoubt.scope.local

import com.briannadoubt.scope.boardFolder
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.TicketUpdate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class BoardSyncTest {
    @get:Rule val root = TemporaryFolder()
    private val mailbox = MailboxPlace.new()
    private val devices = mutableMapOf<String, DeviceKeys>()

    private fun folder(name: String) = boardFolder(File(root.root, name), "ws_board")
    private fun device(name: String) = devices.getOrPut(name) { DeviceKeys.make() }

    private fun start(name: String = "Ana") = BoardSync.start(LocalBoard.start("Kitchen", "KR", folder(name)), device(name), mailbox)
    private fun join(name: String, by: BoardSync) = BoardSync.join(folder(name), device(name), by.add(device(name).card), mailbox)
    private fun reopen(name: String) = BoardSync.open(LocalBoard.open(folder(name))!!, device(name))

    private fun meet(vararg syncs: BoardSync) = repeat(4) {
        syncs.forEach { it.packetsToSend() }
        val all = syncs.flatMap { it.locked.packets }
        syncs.forEach { assertEquals(0, it.receive(all)) }
    }

    private fun ticket(title: String) = CreateTicket(title, status = "todo")
    private val BoardSync.titles get() = board.state.tickets.map { it.title }
    private fun packets(sync: BoardSync) = sync.locked.packets.map { it.base64() }.toSet()

    @Test
    fun twoDevicesThatWereApartEndUpWithOneBoard() {
        val ana = start()
        val paint = ana.board.createTicket(ticket("Paint")).id
        val ben = join("Ben", ana)
        assertTrue(ben.board.problem is BoardException.Waiting)
        assertThrows(BoardException.Waiting::class.java) { ben.board.createTicket(ticket("Too early")) }
        meet(ana, ben)
        assertNull(ben.board.problem)
        assertEquals("Kitchen", ben.board.workspace.displayName)

        ana.board.updateTicket(paint, TicketUpdate("Paint the wall"))
        ana.board.createTicket(ticket("Order tiles"))
        // Edits in the same millisecond are a tie, which either may win.
        Thread.sleep(5)
        ben.board.updateTicket(paint, TicketUpdate("Paint the door", "done"))
        ben.board.createTicket(ticket("Call the plumber"))
        meet(ana, ben)

        assertEquals(ana.board.state.tickets, ben.board.state.tickets)
        assertEquals(listOf("KR-1", "KR-2", "KR-3"), ana.board.state.tickets.map { it.id })
        assertEquals(setOf("Paint the door", "Order tiles", "Call the plumber"), ana.titles.toSet())
        // Ben's title won because it is newer, and Ana's is still in the history.
        assertEquals(ana.board.state.history, ben.board.state.history)
        val titles = ana.board.state.history.filter { it.field == "title" }.map { it.newValue }
        assertTrue("$titles", titles.containsAll(listOf("Paint the wall", "Paint the door")))
        assertTrue("With nothing new there is nothing to send", ana.packetsToSend().isEmpty())
    }

    @Test
    fun aRemovedDeviceGetsNothingNew() {
        val ana = start()
        val ben = join("Ben", ana)
        val cat = join("Cat", ana)
        meet(ana, ben, cat)
        ana.remove(ben.locked.device.id)
        ana.board.createTicket(ticket("Secret"))
        meet(ana, cat)
        meet(ana, ben, cat)
        assertEquals(listOf("Secret"), cat.titles)
        assertTrue(ben.titles.isEmpty() && !ben.locked.canSend)
        ben.board.createTicket(ticket("Mine alone"))
        assertTrue(ben.packetsToSend().isEmpty())
        assertEquals(listOf("Mine alone"), ben.titles)
    }

    @Test
    fun nothingReadableIsInAPacketOrTheLockedFolder() {
        val ana = start()
        val ben = join("Ben", ana)
        ana.board.createTicket(ticket("Surprise party"))
        meet(ana, ben)
        fun ByteArray.holds(part: ByteArray) = String(this, Charsets.ISO_8859_1).contains(String(part, Charsets.ISO_8859_1))
        val device = ana.locked.device
        val secrets = listOf(device.secret.copyOf(32), device.secret.copyOfRange(32, 64))
        val hidden = listOf("Surprise", "party", "Kitchen", "ticket.create", "payload", "device", Device.kind, device.id).map { it.toByteArray() } +
            secrets + device.id.hexToByteArray()
        for (packet in ana.locked.packets) for (word in hidden) assertFalse(packet.holds(word))
        val files = folder("Ana").locked.listFiles()!!
        assertTrue(files.size >= 4 && files.none { it.extension == "part" })
        for (file in files) for (word in secrets + secrets.map { it.base64().toByteArray() } + "Surprise".toByteArray()) {
            assertFalse(file.readBytes().holds(word))
        }
    }

    @Test
    fun everythingIsThereAfterReopening() {
        val ana = start()
        val ben = join("Ben", ana)
        ana.board.createTicket(ticket("One"))
        meet(ana, ben)
        ben.board.createTicket(ticket("Two"))
        val sent = ben.packetsToSend()
        val again = reopen("Ben")!!
        assertEquals(ben.board.state.tickets, again.board.state.tickets)
        assertEquals(packets(ben), packets(again))
        assertTrue(again.packetsToSend().isEmpty())
        ana.receive(sent)
        assertEquals(listOf("One", "Two"), ana.titles)
        assertEquals(ana.titles, reopen("Ana")!!.titles)
    }

    /** The app can close after saving packets and before adding their changes. */
    @Test
    fun changesThatWereCutOffAreAddedOnOpening() {
        val ana = start()
        val ben = join("Ben", ana)
        meet(ana, ben)
        val file = folder("Ben").changes
        val before = file.readBytes()
        ana.board.createTicket(ticket("One"))
        meet(ana, ben)
        file.writeBytes(before)
        assertEquals(listOf("One"), reopen("Ben")!!.titles)
    }

    @Test
    fun aRestoredDeviceHasToBeAddedAgainAndKeepsItsEdits() {
        val ana = start()
        val ben = join("Ben", ana)
        meet(ana, ben)
        ben.board.createTicket(ticket("Only here"))
        // Restored on a new device: the board came along, the keys didn't.
        devices["Ben"] = DeviceKeys.make()
        assertThrows(BoardException.WrongDevice::class.java) { reopen("Ben") }
        val again = join("Ben", ana)
        meet(ana, again)
        assertEquals(listOf("Only here"), ana.titles)
    }

    @Test
    fun aSecondWelcomeDoesNotCostTheDeviceItsPackets() {
        val ana = start()
        val ben = join("Ben", ana)
        meet(ana, ben)
        ben.board.createTicket(ticket("One"))
        ben.packetsToSend()
        val again = join("Ben", ana)
        assertEquals(packets(ben), packets(again))
        again.board.createTicket(ticket("Two"))
        meet(ana, again)
        assertEquals(listOf("One", "Two"), ana.titles)
        assertTrue(ana.locked.conflicting.isEmpty())
    }

    @Test
    fun oneDeviceCanBeOnManyBoards() {
        val kitchen = start()
        val garden = BoardSync.start(LocalBoard.start("Garden", "GA", boardFolder(root.root, "ws_garden")), device("Ana"), mailbox)
        assertTrue(kitchen.locked.id != garden.locked.id)
        assertEquals("Another board's packets don't open", 0, kitchen.receive(garden.locked.packets))
        assertEquals(kitchen.locked.members, listOf(device("Ana").id))
        assertEquals("Kitchen", kitchen.board.workspace.name)
    }

    @Test
    fun aChangeFromANewerVersionIsKeptAndPassedOn() {
        val ana = start()
        val ben = join("Ben", ana)
        val cat = join("Cat", ana)
        val newer = """{"v":4,"id":"01KDFX00000000000000000009","new":1.50}"""
        ben.receive(ana.locked.copy().send(listOf(newer), "Ana") + ana.locked.packets)
        assertTrue(ben.board.problem is BoardException.NewerVersion)
        assertTrue(newer in ben.board.lines())
        cat.receive(ben.locked.packets)
        assertTrue(newer in cat.board.lines())
    }

    /**
     * A packet may have reached the disk before the error, so making another with its
     * number would look like two devices with the same keys.
     */
    @Test
    fun afterAFailedSaveTheSamePacketsAreUsed() {
        val ana = start()
        val ben = join("Ben", ana)
        meet(ana, ben)
        val locked = folder("Ben").locked
        ben.board.createTicket(ticket("One"))
        assertTrue(locked.setWritable(false))
        assertThrows(IOException::class.java) { ben.packetsToSend() }
        val made = packets(ben)
        assertThrows(IOException::class.java) { ben.packetsToSend() }
        assertEquals(made, packets(ben))
        assertTrue(locked.setWritable(true))
        ben.board.createTicket(ticket("Two"))
        ben.packetsToSend()
        assertTrue(packets(ben).containsAll(made))
        val again = reopen("Ben")!!
        assertTrue(again.locked.canSend)
        assertEquals(packets(ben), packets(again))
        meet(ana, again)
        assertEquals(setOf("One", "Two"), ana.titles.toSet())
    }

    @Test
    fun halfAnEmojiFromTheCommandLineIsShownAsAMark() {
        val ana = start()
        val ben = join("Ben", ana)
        ana.board.createTicket(ticket("TITLE"))
        val half = ana.board.lines().last().replace("TITLE", """a\\\ud83d\ud83d\ude00\ud83d""")
        ben.receive(ana.locked.copy().send(listOf(ana.board.lines()[0], half), "Ana") + ana.locked.packets)
        assertEquals(0, ben.unclearChanges)
        assertEquals(listOf("a\\\uFFFD\uD83D\uDE00\uFFFD"), ben.titles)
        assertTrue(half in ben.board.lines())
    }

    @Test
    fun aChangeNobodyCanMakeSenseOfIsCounted() {
        val ana = start()
        val ben = join("Ben", ana)
        ben.receive(ana.locked.copy().send(listOf("""{"id":"odd","kind":5}"""), "Ana") + ana.locked.packets)
        assertEquals(1, ben.unclearChanges)
    }

    @Test
    fun twoVersionsOfOneChangeEndAsOne() {
        val ana = start()
        val ben = join("Ben", ana)
        meet(ana, ben)
        val other = ana.board.lines()[0].replace("Kitchen", "Kitten")
        ben.board.merge(mapOf(LockedJson.changeId(LockedJson.line(other))!! to other))
        meet(ana, ben)
        assertEquals(ana.board.workspace.name, ben.board.workspace.name)
        assertEquals(ben.board.workspace.name, reopen("Ana")!!.board.workspace.name)
        assertTrue(ana.packetsToSend().isEmpty())
    }

    /** Not one mailbox would take its packet, and everything after it would wait. */
    @Test
    fun aBrokenOrHugeLineDoesNotHoldUpOthers() {
        val board = LockedBoard.start(DeviceKeys.make())
        val good = """{"id":"good","kind":"x"}"""
        val broken = "{\"id\":\"broken\",\"kind\":\"\uD83D\"}"
        val huge = """{"id":"huge","kind":"${"x".repeat(LockedBoard.LONGEST_CHANGE)}"}"""
        board.send(listOf(broken, huge, good), "Ana")
        assertEquals(setOf("good"), board.changes.keys)
        assertTrue(board.send(listOf(broken, huge, good), "Ana").isEmpty())
    }

    @Test
    fun aTicketTooLongToSyncIsRefused() {
        val ana = start()
        val long = CreateTicket("Long", description = "x".repeat(LockedBoard.LONGEST_CHANGE), status = "todo")
        assertThrows(BoardException.TooLong::class.java) { ana.board.createTicket(long) }
        assertTrue(ana.titles.isEmpty())
        ana.board.createTicket(ticket("Short"))
        assertEquals(listOf("Short"), ana.titles)
    }

    @Test
    fun whatTheMailboxHasIsRemembered() {
        val ana = start()
        ana.packetsToSend()
        val sent = ana.store.toUpload
        assertEquals(ana.locked.packets.size, sent.size)
        ana.store.mailboxHas(sent, 7)
        ana.store.mailboxKnows(MailboxProgress.Devices(setOf("a"), setOf("b")))
        val again = reopen("Ana")!!.store
        assertTrue(again.toUpload.isEmpty())
        assertEquals(ana.store.progress, again.progress)
        val other = MailboxPlace.new("https://other.example")
        again.startMailboxOver(other)
        assertEquals(other, reopen("Ana")!!.store.mailbox)
        assertEquals(sent.size, reopen("Ana")!!.store.toUpload.size)
    }

    @Test
    fun aBoardOnlyHereHasNoLockedFolder() {
        LocalBoard.start("Alone", "AL", folder("Dee"))
        assertNull(reopen("Dee"))
        assertFalse(folder("Dee").locked.exists())
    }

    @Test
    fun aWholeFileIsWrittenOrNone() {
        val file = File(root.root, "file")
        file.writeWhole(byteArrayOf(1, 2))
        file.writeWhole(byteArrayOf(3))
        assertArrayEquals(byteArrayOf(3), file.readBytes())
        assertEquals(listOf("file"), root.root.list()!!.toList())
    }
}
