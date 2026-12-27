@file:OptIn(ExperimentalSerializationApi::class)

package com.briannadoubt.scope.local

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The person's own devices: who they are, and which boards they share. It is a locked board
 * of its own that never shows, so adding a device once is enough for every board, now and
 * later. `docs/your-devices.md` has the format.
 */
class DeviceGroup private constructor(private val folder: File, val store: LockedStore) {
    val locked: LockedBoard get() = store.locked
    val device: DeviceKeys get() = locked.device

    /** A line of the group's own log. */
    @Serializable
    private class Line(
        val kind: String,
        val board: String,
        @EncodeDefault val id: String = Ulid.make(System.currentTimeMillis()),
        val locked: String? = null,
        val mailbox: MailboxPlace? = null,
        val to: String? = null,
        val key: String? = null,
        val sealed: String? = null,
    ) {
        /** Null unless this version knows the kind and everything it says is there. */
        val share: Share?
            get() {
                if (kind != "device.board" || !boardId.matches(board)) return null
                val welcome = LockedBoard.Welcome(locked ?: return null, key ?: return null, sealed ?: return null)
                return Share(board, mailbox?.takeIf { it.isValid } ?: return null, to ?: return null, welcome)
            }
    }

    /** One device's way into one board. */
    data class Share(val board: String, val mailbox: MailboxPlace, val to: String, val welcome: LockedBoard.Welcome)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

        /** It becomes the name of a folder, so it can't be just anything. */
        private val boardId = Regex("[A-Za-z0-9_-]{1,64}")

        /** Only this device so far. */
        fun start(folder: File, address: String, secrets: DeviceKeyStore): DeviceGroup {
            val device = DeviceKeys.make()
            keep(device, folder, secrets)
            return DeviceGroup(folder, LockedStore.start(lockedFolder(folder), device, MailboxPlace.new(address)))
        }

        /** Joins the devices that let this one in. [device] is what they added. */
        fun join(folder: File, welcome: LockedBoard.Welcome, device: DeviceKeys, mailbox: MailboxPlace, secrets: DeviceKeyStore): DeviceGroup {
            // Makes sure it can be opened before anything here is replaced.
            LockedBoard(device, welcome)
            keep(device, folder, secrets)
            return DeviceGroup(folder, LockedStore.join(lockedFolder(folder), device, welcome, mailbox))
        }

        /**
         * Null if this device doesn't share boards, or lost its keys, as after restoring a
         * backup on another device.
         */
        fun open(folder: File, secrets: DeviceKeyStore): DeviceGroup? {
            val name = keysFile(folder).takeIf { it.exists() }?.readText() ?: return null
            val device = secrets.load(name)?.let(DeviceKeys::from) ?: return null
            return LockedStore.open(lockedFolder(folder), device)?.let { DeviceGroup(folder, it) }
        }

        fun forget(folder: File, secrets: DeviceKeyStore) {
            keysFile(folder).takeIf { it.exists() }?.let { secrets.delete(it.readText()) }
            if (!folder.deleteRecursively()) throw IOException("Can't delete $folder")
        }

        private fun keep(device: DeviceKeys, folder: File, secrets: DeviceKeyStore) {
            forget(folder, secrets)
            val name = UUID.randomUUID().toString()
            secrets.save(device.secret, name)
            if (!folder.mkdirs()) throw IOException("Can't make $folder")
            keysFile(folder).writeWhole(name.toByteArray())
        }

        private fun keysFile(folder: File) = File(folder, "keys")
        private fun lockedFolder(folder: File) = File(folder, "locked")
    }

    // Boards

    private val lines: List<Line>
        get() = locked.changes.values.mapNotNull { text ->
            try {
                LockedJson.line(text)?.let { json.decodeFromJsonElement<Line>(it) }
            } catch (_: SerializationException) {
                null
            }
        }.sortedBy { it.id }

    /** Boards somebody deleted on all devices. */
    val goneBoards: Set<String> get() = lines.filter { it.kind == "device.board_gone" }.mapTo(mutableSetOf()) { it.board }

    /**
     * Ways into the shared boards. If two devices began sharing one board while apart,
     * everybody goes with the same one: the lowest id.
     */
    val shares: Map<String, List<Share>>
        get() {
            val lines = lines
            val gone = goneBoards
            val moved = lines.filter { it.kind == "device.mailbox" && it.mailbox?.isValid == true }.associate { it.board to it.mailbox!! }
            return lines.mapNotNull { it.share }.filter { it.board !in gone }.groupBy { it.board }.mapValues { (board, shares) ->
                val first = shares.minOf { it.welcome.board }
                shares.filter { it.welcome.board == first }.map { it.copy(mailbox = moved[board] ?: it.mailbox) }
            }
        }

    /** Devices a person can hold. The others are recovery codes, which only exist on paper. */
    val people: List<String>
        get() {
            val codes = lines.filter { it.kind == "device.recovery" }.map { it.to }
            return locked.members - codes.filterNotNull().toSet()
        }

    fun share(board: BoardSync, with: String, welcome: LockedBoard.Welcome) = write(
        Line(
            "device.board", board.board.id, locked = welcome.board, mailbox = board.store.mailbox, to = with,
            key = welcome.key, sealed = welcome.sealed,
        ),
    )

    fun deleteEverywhere(board: String) = write(Line("device.board_gone", board))

    fun move(board: String, to: MailboxPlace) = write(Line("device.mailbox", board, mailbox = to))

    /** Tells the others what this device is called. */
    fun sayName() {
        if (locked.names[device.id] != Device.name) write(Line("device.here", ""))
    }

    // Mailboxes to delete

    private val leftoversFile get() = File(folder, "leftovers.json")

    /** Mailboxes of deleted boards that couldn't be deleted yet. */
    var leftovers: List<MailboxPlace>
        get() = runCatching { json.decodeFromString<List<MailboxPlace>>(leftoversFile.readText()) }.getOrDefault(emptyList())
        set(places) = leftoversFile.writeWhole(json.encodeToString(places).toByteArray())

    private fun write(line: Line) = send(listOf(json.encodeToString(line)))

    /** Also hands out keys and passes on what a removed device wrote, where that is needed. */
    fun send(new: List<String> = emptyList()) {
        store.change { it.send(it.changes.values + new, Device.name) }
    }
}
