package com.briannadoubt.scope.local

import kotlinx.coroutines.delay
import java.io.IOException
import java.util.UUID

/** Mailboxes and meeting places in memory, as strict as the real ones (`src/mailbox.js`). */
class TestMailboxes : MeetingPlace {
    class Box(val allowed: MutableSet<String>) {
        val made = UUID.randomUUID().toString()
        val shutOut = mutableSetOf<String>()
        val packets = mutableListOf<ByteArray>()
        var isDeleted = false
    }

    val boxes = mutableMapOf<String, Box>()
    val meetings = mutableMapOf<String, MutableList<ByteArray>>()
    val downAddresses = mutableSetOf<String>()
    @Volatile var limit = Int.MAX_VALUE

    val everything get() = synchronized(this) { boxes.values.flatMap { it.packets } + meetings.values.flatten() }

    fun loseEverything() = synchronized(this) { boxes.clear() }

    fun mailbox(place: MailboxPlace, device: DeviceKeys): Mailbox = Client(place, device.card.sign.base64())

    private fun fail(reason: MailboxException.Reason): Nothing = throw MailboxException(reason)

    private fun reach(place: MailboxPlace) {
        if (place.address in downAddresses) throw OfflineException(IOException("down"))
    }

    private fun <T> use(place: MailboxPlace, key: String, work: Box.() -> T): T = synchronized(this) {
        reach(place)
        val box = boxes[place.id] ?: fail(MailboxException.Reason.NoMailbox)
        if (box.isDeleted) fail(MailboxException.Reason.Deleted)
        if (key in box.shutOut) fail(MailboxException.Reason.Removed)
        if (key !in box.allowed) fail(MailboxException.Reason.NotADevice)
        box.work()
    }

    override suspend fun leave(note: ByteArray, meeting: String) {
        synchronized(this) { meetings.getOrPut(meeting) { mutableListOf() } += note }
    }

    override suspend fun notes(meeting: String, count: Int): List<ByteArray> {
        fun now() = synchronized(this) { meetings[meeting].orEmpty().toList() }
        repeat(200) { if (now().size <= count) delay(5) }
        return now()
    }

    private inner class Client(private val place: MailboxPlace, private val key: String) : Mailbox {
        override suspend fun create(devices: Set<String>) = synchronized(this@TestMailboxes) {
            reach(place)
            if (place.id in boxes) fail(MailboxException.Reason.Exists)
            Box(devices.toMutableSet()).also { boxes[place.id] = it }.made
        }

        override suspend fun delete() = use(place, key) {
            isDeleted = true
            packets.clear()
        }

        override suspend fun add(packets: List<ByteArray>) = use(place, key) {
            val new = packets.filter { packet -> this.packets.none { it.contentEquals(packet) } }
            if ((this.packets + new).sumOf { it.size } > limit) fail(MailboxException.Reason.Full)
            this.packets += new
        }

        override suspend fun packets(after: Int, wait: Boolean) = use(place, key) {
            val page = packets.drop(after).take(3)
            MailboxPage(made, page, after + page.size, after + page.size < packets.size)
        }

        override suspend fun setDevices(add: Set<String>, remove: Set<String>) = use(place, key) {
            allowed += add
            shutOut += remove
        }
    }
}
