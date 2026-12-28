package com.briannadoubt.scope.local

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * A [LockedBoard] kept in a folder: its welcome, each packet as a file, where its mailbox is
 * and how far that got. It doesn't know what the changes are about, and never sees where
 * the device's keys are kept.
 *
 * The folder must stay out of backups. A device restored from one could otherwise use a
 * packet number twice.
 */
class LockedStore private constructor(private val folder: File, locked: LockedBoard, mailbox: MailboxPlace) {
    var locked = locked
        private set
    var mailbox = mailbox
        private set

    /** What the mailbox has. Losing this only means sending or fetching something twice. */
    var progress = MailboxProgress()
        private set
    private val saved = mutableSetOf<String>()

    @Serializable
    private class Setup(val welcome: LockedBoard.Welcome, val mailbox: MailboxPlace)

    companion object {
        /** Starts a board that only [device] can open so far. */
        fun start(folder: File, device: DeviceKeys, mailbox: MailboxPlace): LockedStore = create(folder, LockedBoard.start(device), mailbox)

        /** Joins a board another device let [device] into. */
        fun join(folder: File, device: DeviceKeys, welcome: LockedBoard.Welcome, mailbox: MailboxPlace): LockedStore {
            val locked = LockedBoard(device, welcome)
            // A second welcome to the same board must not cost the packets this device already made.
            val existing = try {
                open(folder, device)
            } catch (_: BoardException.WrongDevice) {
                null
            }
            if (existing?.locked?.id != locked.id) return create(folder, locked, mailbox)
            if (existing.mailbox != mailbox) existing.startMailboxOver(mailbox)
            return existing
        }

        private fun create(folder: File, locked: LockedBoard, mailbox: MailboxPlace): LockedStore {
            if (!folder.deleteRecursively() || !folder.mkdirs()) throw IOException("Can't make $folder")
            return LockedStore(folder, locked, mailbox).apply {
                save()
                // Last, because the board counts as set up once this is there.
                saveSetup()
            }
        }

        /**
         * Null if nothing was set up here. If something was but can't be read, this throws, and
         * the folder has to be left alone: starting over would start the packet numbers over.
         */
        fun open(folder: File, device: DeviceKeys): LockedStore? {
            if (!isSetUp(folder)) return null
            val setup = Json.decodeFromString<Setup>(setupFile(folder).readText())
            val files = (folder.listFiles() ?: throw IOException("Can't read $folder")).filter { it.extension == "packet" }
            return LockedStore(folder, LockedBoard(device, setup.welcome, files.map { it.readBytes() }), setup.mailbox).apply {
                saved += files.map { it.nameWithoutExtension }
                progress = runCatching { Json.decodeFromString<MailboxProgress>(progressFile.readText()) }.getOrDefault(progress)
            }
        }

        fun isSetUp(folder: File): Boolean = setupFile(folder).exists()

        private fun setupFile(folder: File) = File(folder, "setup.json")

        private fun name(packet: ByteArray) = sha256(packet).toHexString()
    }

    private fun saveSetup() = setupFile(folder).writeWhole(Json.encodeToString(Setup(locked.welcome, mailbox)).toByteArray())

    // Packets

    /** Takes in packets in any order. Returns how many were refused as altered or forged. */
    fun receive(packets: List<ByteArray>): Int {
        val next = locked.copy()
        val refused = next.receive(packets)
        keep(next)
        return refused
    }

    /** Makes packets. They are saved before this returns. After an error, send `locked.packets` again. */
    fun <T> change(make: (LockedBoard) -> T): T {
        // What couldn't be saved earlier goes first.
        save()
        val next = locked.copy()
        val result = make(next)
        keep(next)
        return result
    }

    /**
     * Goes on with these packets even if saving fails. Some may be on the disk already, and
     * making others with the same numbers would look like a second device with these keys.
     */
    private fun keep(next: LockedBoard) {
        locked = next
        save()
    }

    /** In order, so that whatever happens, a packet is only here if the ones before it are. */
    private fun save() {
        for (packet in locked.packets) {
            val name = name(packet)
            if (name in saved) continue
            File(folder, "$name.packet").writeWhole(packet)
            saved += name
        }
    }

    // The mailbox

    private val progressFile get() = File(folder, "mailbox.json")

    /** Packets the mailbox isn't known to have. Only ones that are saved here may leave. */
    val toUpload: List<ByteArray>
        get() = locked.packets.filter { packet -> name(packet).let { it in saved && it !in progress.has } }

    fun mailboxHas(packets: List<ByteArray>, next: Int = progress.next) =
        keepProgress(progress.copy(has = progress.has + packets.map(::name), next = next))

    fun mailboxKnows(devices: MailboxProgress.Devices) = keepProgress(progress.copy(devices = devices))

    /** For a mailbox that lost everything, or a different one. */
    fun startMailboxOver(place: MailboxPlace = mailbox, made: String? = null) {
        if (place != mailbox) {
            mailbox = place
            saveSetup()
        }
        keepProgress(MailboxProgress(made))
    }

    private fun keepProgress(new: MailboxProgress) {
        if (new == progress) return
        progress = new
        runCatching { progressFile.writeWhole(Json.encodeToString(new).toByteArray()) }
    }
}
