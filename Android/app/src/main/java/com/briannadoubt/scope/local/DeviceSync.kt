package com.briannadoubt.scope.local

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException

/**
 * Carries locked changes between the person's devices, through each board's mailbox.
 * Nothing here can stop the app from working by itself: a mailbox that is away only means
 * the others hear later.
 *
 * Everything that touches boards on this device runs on [work], one thing at a time.
 */
@Stable
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSync(
    val boards: LocalBoards,
    private val folder: File,
    private val secrets: DeviceKeyStore,
    /** Where new groups and boards leave their changes. */
    val usualAddress: String = MailboxPlace.STANDARD,
    val work: CoroutineDispatcher = oneAtATime,
    private val connect: (MailboxPlace, DeviceKeys) -> Mailbox = { place, device -> WebMailbox(place, device) },
) {
    companion object {
        /** Shared, so that an app that is closing and one that opens don't write at the same time. */
        private val oneAtATime = Dispatchers.IO.limitedParallelism(1)
    }

    sealed interface Status {
        /** Boards are only on this device. */
        data object Off : Status
        data object Syncing : Status
        data object UpToDate : Status
        data object Offline : Status

        /** Another device shut this one out. The boards stay as they were. */
        data object Removed : Status
        data class Problem(val text: String) : Status
    }

    data class Member(val id: String, val name: String, val isThisDevice: Boolean)

    /** What a new device needs from the one letting it in. */
    @Serializable
    data class Invitation(val welcome: LockedBoard.Welcome, val mailbox: MailboxPlace)

    sealed class SyncException(message: String) : Exception(message) {
        class HasOtherDevices : SyncException("This device already shares its boards with others. Stop syncing on it first, in Settings.")
        class NotSyncing : SyncException("This device doesn't share its boards.")
        class Unreadable : SyncException("Scope couldn't open what it needs to sync one of your boards. Close Scope and open it again.")
    }

    var status by mutableStateOf<Status>(Status.Off)
        private set
    var members by mutableStateOf<List<Member>>(emptyList())
        private set

    /** Where each shared board's changes go. */
    var addresses by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    /** Told on [work] when boards arrived, changed or went away. */
    @Volatile
    var onBoardsChanged: () -> Unit = {}

    /** The board on screen, whose changes should show up at once. */
    @Volatile
    var openBoard: () -> String? = { null }

    private var group: DeviceGroup? = null
    private val shared = mutableMapOf<String, BoardSync>()
    private val unreadable = mutableSetOf<String>()

    /** Joined, but not yet with everything there is. Until then nothing may be sent. */
    private val arriving = mutableSetOf<String>()
    private val mailboxes = mutableMapOf<MailboxPlace, Mailbox>()
    private var isBusy = false
    private val woken = Channel<Unit>(Channel.CONFLATED)
    private var running: Job? = null
    private var isRunning = false

    val isOn: Boolean get() = status != Status.Off && status != Status.Removed
    var canJoin by mutableStateOf(true)
        private set

    /** Opens what was set up before. The boards have to be open already. */
    suspend fun open() = withContext(work) {
        try {
            val group = DeviceGroup.open(folder, secrets) ?: return@withContext
            this@DeviceSync.group = group
            for (board in boards.all) {
                try {
                    BoardSync.open(board, group.device)?.let { shared[board.id] = it }
                } catch (_: Exception) {
                    // Joining it again would start its packet numbers over, and the others
                    // would take this for a second device with the same keys.
                    unreadable += board.id
                }
            }
            status = Status.Syncing
            listMembers()
            wake()
        } catch (e: Exception) {
            status = Status.Problem(explain(e))
        }
    }

    // Devices

    /** Where this device meets others. */
    suspend fun meetingAddress(): String = withContext(work) { group?.store?.mailbox?.address ?: usualAddress }

    /**
     * Makes this device the first of a group, if it isn't in one, and checks that the
     * others will be able to reach its mailbox.
     */
    suspend fun prepareToAdd() = changing {
        val group = group?.takeIf { status != Status.Removed } ?: run {
            reset()
            DeviceGroup.start(folder, usualAddress, secrets).also { group = it }
        }
        listMembers()
        exchange(group)
        status = Status.Syncing
        wake()
    }

    /** Lets a device in to every board. The invitation can only be opened by that device. */
    suspend fun add(card: DeviceKeys.Card): Invitation = changing {
        val group = group ?: throw SyncException.NotSyncing()
        val welcome = group.store.change { it.add(card) }
        listMembers()
        // The new device has to find its way in as soon as it has the invitation.
        exchange(group)
        wake()
        Invitation(welcome, group.store.mailbox)
    }

    /** Joins the devices that let [device] in. Boards that are here already come along. */
    suspend fun join(invitation: Invitation, device: DeviceKeys) = changing {
        if (!canJoin) throw SyncException.HasOtherDevices()
        if (!invitation.mailbox.isValid) throw MeetingException.Unreadable()
        reset()
        group = DeviceGroup.join(folder, invitation.welcome, device, invitation.mailbox, secrets)
        arriving += group!!.locked.id
        status = Status.Syncing
        listMembers()
        wake()
    }

    /** Shuts a device out of every board. It keeps what it has but gets nothing new. */
    suspend fun remove(member: String) = changing {
        val group = group ?: throw SyncException.NotSyncing()
        // A removal says how many of the device's packets count, so it needs the latest ones.
        try {
            exchange(group)
        } catch (_: OfflineException) {
        }
        group.store.change { it.remove(member) }
        listMembers()
        wake()
        settle()
    }

    /** Goes back to keeping boards only here. The other devices are told if they can be. */
    suspend fun leave() = changing {
        val group = group
        if (group != null && status != Status.Removed && group.locked.canSend && group.locked.members.size > 1) {
            group.store.change { it.remove(group.device.id) }
            try {
                exchange(group)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
        }
        reset()
        status = Status.Off
        listMembers()
    }

    suspend fun renameThisDevice(name: String) = changing {
        Device.name = name
        listMembers()
        wake()
    }

    /** The boards stay. Only what ties them to other devices goes. */
    private fun reset() {
        group = null
        shared.clear()
        mailboxes.clear()
        unreadable.clear()
        arriving.clear()
        DeviceGroup.forget(folder, secrets)
        for (board in boards.all) if (!board.folder.locked.deleteRecursively()) throw IOException("Can't delete ${board.folder.locked}")
    }

    private fun listMembers() {
        val group = group
        val isRemoved = status == Status.Removed
        canJoin = group == null || isRemoved || group.locked.members.size <= 1
        // After being removed, the others are no longer this device's to change.
        members = group?.people.orEmpty().filter { !isRemoved || it == group!!.device.id }.map { id ->
            val isThis = id == group!!.device.id
            Member(id, if (isThis) Device.name else group.locked.names[id] ?: "New device", isThis)
        }.sortedWith(compareBy({ !it.isThisDevice }, { it.name }, { it.id }))
        addresses = if (isOn) shared.mapValues { it.value.store.mailbox.address } else emptyMap()
    }

    /** One change the person asked for, with problems in words for them. */
    private suspend fun <T> changing(change: suspend () -> T): T = withContext(work) {
        try {
            change()
        } catch (e: OfflineException) {
            throw e
        } catch (_: IOException) {
            throw BoardException.NotSaved()
        }
    }

    // Boards

    /** Deletes a board on the other devices, and what its mailbox holds. Runs on [work]. */
    fun deleteElsewhere(board: String) {
        val group = group ?: return
        // Also one that can't be opened, or it would come back.
        val mailbox = shared[board]?.store?.mailbox ?: group.shares[board]?.first()?.mailbox ?: return
        group.deleteEverywhere(board)
        group.leftovers += mailbox
        shared -= board
        wake()
    }

    /**
     * Uses another mailbox for a board from now on. Every device still has the whole board,
     * so the new one is filled again.
     */
    suspend fun move(board: String, address: String) = changing {
        val group = group
        if (group == null || board !in shared) throw SyncException.NotSyncing()
        group.move(board, MailboxPlace.new(address))
        wake()
        settle()
        listMembers()
    }

    // Keeping up

    /** Keeps up while the app is on screen. [start] and [pause] are for the main thread. */
    fun start(scope: CoroutineScope) {
        if (isRunning) return
        isRunning = true
        val before = running
        running = scope.launch(work) {
            before?.cancelAndJoin()
            var pause = 5L
            while (isActive) {
                val went = group == null || status == Status.Removed || syncOnce()
                pause = if (went) 5 else minOf(pause * 2, 60)
                rest(if (went) 60 else pause, listening = went)
            }
        }
    }

    /** Sends what was changed last, as long as the system lets the app go on. */
    fun pause(scope: CoroutineScope) {
        if (!isRunning) return
        isRunning = false
        val before = running
        running = scope.launch(work) {
            before?.cancelAndJoin()
            if (isOn) withTimeoutOrNull(20_000) { syncOnce() }
        }
    }

    /** Something changed here, so there is something to send. */
    fun wake() {
        woken.trySend(Unit)
    }

    /** Fetches and sends everything once. Returns whether all of it worked. */
    suspend fun syncOnce(): Boolean = withContext(work) {
        val group = group
        if (group == null || isBusy) return@withContext false
        isBusy = true
        try {
            sync(group)
        } finally {
            isBusy = false
        }
    }

    private suspend fun sync(group: DeviceGroup): Boolean {
        woken.tryReceive()
        if (status != Status.UpToDate) status = Status.Syncing
        tryTo {
            exchange(group)
            settle()
        }?.let {
            if (group !== this.group) return false
            show(it)
            if (it.reason == MailboxException.Reason.Removed) return false
        }
        if (group !== this.group) return false

        // Each board by itself, so that one mailbox being down doesn't hold up the rest.
        val problems = coroutineScope {
            shared.values.toList().map { async { tryTo { exchange(it) } } }.awaitAll()
        }.filterNotNull().toMutableList()
        if (group !== this.group) return false
        tryTo {
            // Sharing a board or letting someone in is news for the group's mailbox.
            settle()
            exchange(group)
            // Only now that the others can know why it's gone.
            for (place in group.leftovers) {
                tryTo { connect(place, group.device).delete() }?.let { if (it.reason !in isGone) throw it }
                if (group === this.group) group.leftovers -= place
            }
        }?.let(problems::add)
        if (group !== this.group) return false
        listMembers()
        onBoardsChanged()
        if (unreadable.isNotEmpty()) problems += SyncException.Unreadable()
        val first = problems.firstOrNull { it !is OfflineException } ?: problems.firstOrNull()
        if (first == null) status = Status.UpToDate else show(first)
        return first == null
    }

    /** What went wrong, if anything did. */
    private suspend fun tryTo(work: suspend () -> Unit): Exception? = try {
        work()
        null
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        e
    }

    private val Exception.reason get() = (this as? MailboxException)?.reason

    private val isGone = setOf(MailboxException.Reason.NoMailbox, MailboxException.Reason.Deleted, MailboxException.Reason.Removed, MailboxException.Reason.NotADevice)

    private fun show(e: Exception) {
        status = when {
            e.reason == MailboxException.Reason.Removed -> Status.Removed
            e is OfflineException -> Status.Offline
            else -> Status.Problem(explain(e))
        }
        if (status == Status.Removed) listMembers()
    }

    private fun explain(e: Exception): String = when (e) {
        is BoardException, is MailboxException, is SyncException -> e.message!!
        is IOException -> BoardException.NotSaved().message!!
        else -> SyncException.Unreadable().message!!
    }

    /**
     * Makes the boards here and the ones the group shares match. [matchDevices] does the
     * same for who may open them.
     */
    private fun settle() {
        val group = group ?: return
        if (!group.locked.canSend || group.locked.id in arriving) return
        group.sayName()
        val gone = group.goneBoards
        var problem: Exception? = null
        // One board that can't be opened doesn't stop the others.
        fun each(work: () -> Unit) {
            try {
                work()
            } catch (e: Exception) {
                problem = e
            }
        }
        for (board in boards.all) if (board.id in gone) each {
            shared -= board.id
            boards.delete(board)
            onBoardsChanged()
        }
        val known = group.shares
        for (board in boards.all) if (board.id !in known && board.id !in gone && board.canBeShared && board.id !in unreadable) each {
            val sync = shared.getOrPut(board.id) { BoardSync.start(board, group.device, MailboxPlace.new(group.store.mailbox.address)) }
            group.share(sync, group.device.id, sync.locked.welcome)
        }
        for ((id, ways) in group.shares) if (id !in unreadable) each { settle(id, ways, group) }
        problem?.let { throw it }
    }

    private fun settle(id: String, ways: List<DeviceGroup.Share>, group: DeviceGroup) {
        val first = ways.first()
        if (shared[id]?.locked?.id != first.welcome.board) {
            val way = ways.lastOrNull { it.to == group.device.id } ?: return
            val here = boards.all.firstOrNull { it.id == id }
            val sync = BoardSync.join(boards.folder(id), group.device, way.welcome, way.mailbox, here)
            shared[id] = sync
            arriving += sync.locked.id
            if (here == null) boards.add(sync.board)
        }
        val sync = shared.getValue(id)
        if (sync.store.mailbox != first.mailbox) sync.store.startMailboxOver(first.mailbox)
    }

    /**
     * Lets every device of the group into a board, and nobody who was removed. Only right
     * after fetching: removing a device says how many of its packets count, so one that isn't
     * here yet would be lost, and with it whoever that packet let in.
     */
    private fun matchDevices(sync: BoardSync) {
        val group = group ?: return
        val ways = group.shares[sync.board.id] ?: return
        if (!sync.locked.canSend || ways.first().welcome.board != sync.locked.id) return
        for (member in group.locked.members) {
            if (ways.any { it.to == member } || member in sync.locked.removed) continue
            group.share(sync, member, sync.add(group.locked.card(member) ?: continue))
        }
        for (member in sync.locked.members) if (member in group.locked.removed) sync.remove(member)
    }

    // One mailbox

    private fun mailbox(store: LockedStore) = mailboxes.getOrPut(store.mailbox) { connect(store.mailbox, store.locked.device) }

    private suspend fun exchange(group: DeviceGroup) = exchange(group.store, group.store::receive) { group.send() }

    private suspend fun exchange(sync: BoardSync) = exchange(
        sync.store,
        take = {
            sync.receive(it)
            onBoardsChanged()
        },
        prepare = {
            matchDevices(sync)
            sync.packetsToSend()
        },
    )

    private suspend fun exchange(store: LockedStore, take: (List<ByteArray>) -> Unit, prepare: () -> Unit) {
        val place = store.mailbox
        val mailbox = mailbox(store)
        // While waiting for an answer the board may have moved or gone, or this device left.
        fun isCurrent() = store.mailbox == place && (store === group?.store || shared.values.any { it.store === store })
        try {
            while (true) {
                val page = mailbox.packets(store.progress.next, wait = false)
                if (!isCurrent()) return
                if (store.progress.made != page.made) {
                    // It was lost and another device made it again, so what is known about it is wrong.
                    val isNews = store.progress.made != null
                    store.startMailboxOver(made = page.made)
                    if (isNews) continue
                }
                if (page.packets.isNotEmpty()) take(page.packets)
                store.mailboxHas(page.packets, page.next)
                if (!page.more) break
            }
        } catch (e: MailboxException) {
            if (e.reason != MailboxException.Reason.NoMailbox) throw e
            if (!isCurrent()) return
            // New, or it lost everything. Whoever comes first makes it and sends all there is.
            if (!store.locked.canSend) throw MailboxException(MailboxException.Reason.NotADevice)
            store.startMailboxOver()
            val allowed = keys(store.locked.members, store.locked)
            try {
                val made = mailbox.create(allowed)
                if (!isCurrent()) return
                store.startMailboxOver(made = made)
                store.mailboxKnows(MailboxProgress.Devices(allowed))
            } catch (e: MailboxException) {
                // Another device may have been quicker.
                if (e.reason != MailboxException.Reason.Exists) throw e
            }
        }
        if (!isCurrent()) return
        arriving -= store.locked.id
        prepare()
        if (store.locked.canSend) {
            val known = store.progress.devices
            val allowed = keys(store.locked.members, store.locked) - known.allowed
            val shutOut = keys(store.locked.removed, store.locked) - known.shutOut
            if (allowed.isNotEmpty() || shutOut.isNotEmpty()) {
                mailbox.setDevices(allowed, shutOut)
                if (!isCurrent()) return
                store.mailboxKnows(MailboxProgress.Devices(known.allowed + allowed, known.shutOut + shutOut))
            }
        }
        val packets = store.toUpload
        if (packets.isNotEmpty()) {
            mailbox.add(packets)
            if (isCurrent()) store.mailboxHas(packets)
        }
    }

    private fun keys(devices: List<String>, locked: LockedBoard) = devices.mapNotNullTo(mutableSetOf()) { locked.card(it)?.sign?.base64() }

    // Waiting

    /** Until something changes here, news arrives, or it has been long enough. */
    private suspend fun rest(seconds: Long, listening: Boolean) = coroutineScope {
        val stores = if (listening && isOn) listOfNotNull(group?.store, openBoard()?.let { shared[it]?.store }) else emptyList()
        val news = Channel<Unit>(Channel.CONFLATED)
        for (store in stores) launch { if (hasNews(mailbox(store), store.progress)) news.send(Unit) }
        val isOwn = select {
            woken.onReceive { true }
            news.onReceive { false }
            onTimeout(seconds * 1000) { false }
        }
        currentCoroutineContext().cancelChildren()
        // Several edits in a row go together.
        if (isOwn) delay(300)
    }

    /** Waits for news in one mailbox. Being shut out of it is news, too. False if it can't be asked. */
    private suspend fun hasNews(mailbox: Mailbox, known: MailboxProgress): Boolean {
        while (true) {
            var isNew = false
            val problem = tryTo { isNew = mailbox.packets(known.next, wait = true).let { it.packets.isNotEmpty() || it.made != known.made } }
            if (problem != null) return problem.reason in isGone
            if (isNew) return true
            // A mailbox with too many waiting answers at once.
            delay(2_000)
        }
    }
}
