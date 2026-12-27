package com.briannadoubt.scope.local

import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * A [LockedBoard] kept in a folder: its welcome, and each packet as a file. It doesn't
 * know what the changes are about, and never sees where the device's keys are kept.
 *
 * The folder must stay out of backups. A device restored from one could otherwise use a
 * packet number twice.
 */
class LockedStore private constructor(private val folder: File, locked: LockedBoard) {
    var locked = locked
        private set
    private val saved = mutableSetOf<String>()

    companion object {
        /** Starts a board that only [device] can open so far. */
        fun start(folder: File, device: DeviceKeys): LockedStore = create(folder, LockedBoard.start(device))

        /** Joins a board another device let [device] into. */
        fun join(folder: File, device: DeviceKeys, welcome: LockedBoard.Welcome): LockedStore {
            val locked = LockedBoard(device, welcome)
            // A second welcome to the same board must not cost the packets this device already made.
            val existing = try {
                open(folder, device)
            } catch (_: BoardException.WrongDevice) {
                null
            }
            return existing?.takeIf { it.locked.id == locked.id } ?: create(folder, locked)
        }

        private fun create(folder: File, locked: LockedBoard): LockedStore {
            if (!folder.deleteRecursively() || !folder.mkdirs()) throw IOException("Can't make $folder")
            return LockedStore(folder, locked).apply {
                save()
                // Last, because the board counts as set up once this is there.
                welcomeFile(folder).writeWhole(Json.encodeToString(locked.welcome).toByteArray())
            }
        }

        /** Null if nothing was set up here. */
        fun open(folder: File, device: DeviceKeys): LockedStore? {
            val welcome = welcome(folder) ?: return null
            val files = (folder.listFiles() ?: throw IOException("Can't read $folder")).filter { it.extension == "packet" }
            return LockedStore(folder, LockedBoard(device, welcome, files.map { it.readBytes() }))
                .apply { saved += files.map { it.nameWithoutExtension } }
        }

        fun isSetUp(folder: File): Boolean = welcomeFile(folder).exists()

        private fun welcomeFile(folder: File) = File(folder, "welcome.json")

        private fun welcome(folder: File): LockedBoard.Welcome? =
            if (isSetUp(folder)) Json.decodeFromString(welcomeFile(folder).readText()) else null
    }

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
            val name = sha256(packet).toHexString()
            if (name in saved) continue
            File(folder, "$name.packet").writeWhole(packet)
            saved += name
        }
    }
}
