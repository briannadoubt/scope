package com.briannadoubt.scope.local

/**
 * Keeps a board on this device the same as on the person's other devices, by making and
 * taking in locked packets. [DeviceSync] carries them, and has the device's keys.
 */
class BoardSync private constructor(val board: LocalBoard, val store: LockedStore) {
    val locked: LockedBoard get() = store.locked

    /** Changes from other devices that this version of Scope can't make sense of. */
    var unclearChanges = 0
        private set

    companion object {
        /** Gets a board that is only on this device ready for others. */
        fun start(board: LocalBoard, device: DeviceKeys, mailbox: MailboxPlace) =
            BoardSync(board, LockedStore.start(board.folder.locked, device, mailbox))

        /**
         * Joins a board another device let this one into. If the board is here already, its
         * changes are kept and sent to the others.
         */
        fun join(folder: BoardFolder, device: DeviceKeys, welcome: LockedBoard.Welcome, mailbox: MailboxPlace, board: LocalBoard? = null): BoardSync {
            val here = board ?: if (folder.changes.exists()) LocalBoard.open(folder) else null
            val store = LockedStore.join(folder.locked, device, welcome, mailbox)
            return BoardSync(here ?: LocalBoard.join(folder), store).apply { mergeChanges() }
        }

        /** Null for a board that is only on this device. */
        fun open(board: LocalBoard, device: DeviceKeys): BoardSync? = LockedStore.open(board.folder.locked, device)?.let {
            // The app may have closed between saving packets and adding their changes.
            BoardSync(board, it).apply { mergeChanges() }
        }
    }

    /**
     * Locks everything the other devices don't have yet. The packets are saved before they
     * are returned, and `locked.packets` has all of them. After an error, send those again.
     */
    fun packetsToSend(): List<ByteArray> {
        val lines = board.lines()
        return store.change { it.send(lines, Device.kind) }
    }

    /** Takes in packets in any order. Returns how many were refused as altered or forged. */
    fun receive(packets: List<ByteArray>): Int = store.receive(packets).also { mergeChanges() }

    /** Lets another device in, and returns the welcome only that device can open. */
    fun add(device: DeviceKeys.Card): LockedBoard.Welcome = store.change { it.add(device) }

    /** Shuts a device out. The others get a new key, so it can't read what comes after. */
    fun remove(device: String) = store.change { it.remove(device) }

    private fun mergeChanges() {
        unclearChanges = board.merge(locked.changes)
    }
}
