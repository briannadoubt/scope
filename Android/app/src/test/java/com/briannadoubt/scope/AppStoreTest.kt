package com.briannadoubt.scope

import androidx.compose.runtime.snapshots.Snapshot
import com.briannadoubt.scope.local.BoardException
import com.briannadoubt.scope.local.DeviceKeys
import com.briannadoubt.scope.local.DeviceSync
import com.briannadoubt.scope.local.TestMailboxes
import com.briannadoubt.scope.local.TestPhone
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.TicketUpdate
import com.briannadoubt.scope.net.HubEvent
import com.briannadoubt.scope.net.HubException
import com.briannadoubt.scope.net.IdentityStore
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.store.BoardCache
import com.briannadoubt.scope.store.ConnectionStore
import com.briannadoubt.scope.store.SavedConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class AppStoreTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val boards = TemporaryFolder()
    private val server = MockWebServer()
    private val values = MemoryValues()
    private val secrets = MemorySecrets()
    private var identities: IdentityStore = MemoryIdentities()
    private val replies = mutableMapOf(
        "GET /api/meta" to """{"version":"1","hosted":true}""",
        "GET /api/workspaces" to """[{"id":"t1","label":"Garden","key":"GRDN","name":"Garden","role":"owner"},{"id":"t2","label":"Shed","role":"viewer"}]""",
        "GET /api/board?workspace=t1" to board("GRDN-1", "Plant list"),
        "GET /api/board?workspace=t2" to board("SHED-1", "Hooks"),
        "PATCH /api/tickets/GRDN-1?workspace=t1" to ticket("GRDN-1", "Plant list", "done"),
    )
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var status = 200
    @Volatile private var offline = false

    /** Paths that fail, with the status to fail with. Zero drops the connection. */
    private val failing = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val background = CoroutineScope(Dispatchers.Unconfined)

    private fun ticket(id: String, title: String, status: String = "todo") =
        """{"id":"$id","title":"$title","type":"story","status":"$status","priority":"medium","labels":[],"created_at":"2026-01-01T00:00:00.000Z","updated_at":"2026-01-01T00:00:00.000Z"}"""

    private fun board(id: String, title: String) = """{"columns":[],"terminal_columns":[],"buckets":{"todo":[${ticket(id, title)}]}}"""

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val key = "${request.method} ${request.target}"
                requests += key
                if (offline) return MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                failing.entries.firstOrNull { it.key in key }?.let { (_, code) ->
                    if (code == 0) return MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                    return MockResponse(code = code, body = """{"error":"made to fail"}""")
                }
                if ("/events" in key) return MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(": hello\n\n").bodyDelay(5, TimeUnit.SECONDS).build()
                return MockResponse(code = status, body = replies[key] ?: "{}")
            }
        }
        server.start()
    }

    @After
    fun stop() {
        background.cancel()
        server.close()
    }

    private fun newStore() = AppStore(ConnectionStore(values, secrets), BoardCache(folder.root), identities, devices(), values, background, Dispatchers.Unconfined, retryMillis = 20)

    private fun devices() = DeviceSync(boardsIn(boards.root), boards.root.resolve("devices"), MemoryDeviceKeys(), connect = { _, _ -> error("No mailbox here") })

    private fun connection(workspace: String? = null) = SavedConnection(server.url("/").toString(), "sk_secret", workspace)

    /** Connects once, as a person does. */
    private suspend fun signIn(workspace: String? = null) = newStore().apply {
        connect(connection(workspace))
        loadTickets()
    }

    /** A fresh launch that finds the saved connection. */
    private suspend fun relaunch() = newStore().apply {
        restore()
        loadTickets()
    }

    @Test
    fun theApiKeyIsKeptApartAndTheConnectionIsRestored() = runBlocking {
        signIn("t2")
        assertFalse(values.map.values.any { "sk_secret" in it })
        val store = relaunch()
        assertEquals("t2", store.selected?.id)
        assertTrue(store.isOnlineBoard(store.selected!!))
        store.select(store.workspaces.first())
        assertEquals("t1", relaunch().selected?.id)

        store.disconnect()
        assertNull(secrets.token)
        assertNull(relaunch().client)
    }

    @Test
    fun offlineShowsTheLastLoadedBoardReadOnlyUntilItIsBack() = runBlocking {
        val live = signIn()
        assertTrue(live.canEdit)
        assertNull(live.savedCopyDate)

        offline = true
        val store = relaunch()
        assertEquals("Garden", store.selected?.name)
        assertEquals(listOf("Plant list"), store.tickets.map { it.title })
        assertNotNull(store.savedCopyDate)
        assertFalse(store.isOnline)
        assertFalse(store.canEdit)
        assertEquals(listOf("GRDN-1"), store.search("plant").map { it.id })
        requests.clear()
        assertThrows(HubException.Offline::class.java) { runBlocking { store.updateTicket("GRDN-1", TicketUpdate(status = "done")) } }
        assertEquals(emptyList<String>(), requests)

        offline = false
        store.loadTickets()
        assertNull(store.savedCopyDate)
        assertTrue(store.canEdit)

        store.disconnect()
        assertTrue("disconnecting removes saved boards", folder.root.walk().none { it.isFile })
    }

    @Test
    fun aRejectedKeyShowsTheSavedCopyAndSaysWhy() = runBlocking {
        signIn()
        status = 401
        val store = relaunch()
        assertEquals(1, store.tickets.size)
        assertFalse(store.canEdit)
        assertTrue(store.error!!.contains("sign-in"))
    }

    @Test
    fun viewersCannotEdit() = runBlocking {
        val store = signIn("t2")
        assertNull(store.savedCopyDate)
        assertFalse(store.canEdit)
        assertThrows(HubException.ReadOnly::class.java) { runBlocking { store.moveTicket("SHED-1", "done") } }
        assertTrue(requests.none { it.startsWith("PATCH") })
    }

    @Test
    fun movingACardChangesOnlyItsColumn() = runBlocking {
        val store = signIn()
        store.moveTicket("GRDN-1", "todo")
        store.moveTicket("dropped text", "done")
        assertTrue(requests.none { it.startsWith("PATCH") })
        store.moveTicket("GRDN-1", "done")
        assertEquals("done", store.tickets.single().status)
    }

    @Test
    fun aFailedConnectionChangesNothing() {
        val store = newStore()
        status = 401
        val error = assertThrows(HubException.Rejected::class.java) { runBlocking { store.connect(connection()) } }
        assertTrue(error.message!!.contains("API key"))
        assertNull(store.client)
        assertTrue(values.map.isEmpty())
    }

    @Test
    fun aSlowReplyNeverLandsOnAnotherBoard() = runBlocking {
        val store = signIn()
        val slow = launch(start = CoroutineStart.UNDISPATCHED) { store.loadTickets() }
        store.select(store.workspaces[1])
        slow.join()
        assertTrue(store.tickets.none { it.id == "GRDN-1" })
        store.loadTickets()
        assertEquals(listOf("SHED-1"), store.tickets.map { it.id })
    }

    @Test
    fun eventsReloadWhatChanged() = runBlocking {
        val store = signIn()
        replies["GET /api/board?workspace=t1"] = board("GRDN-1", "Seed list")
        requests.clear()
        store.apply(setOf(HubEvent.RelationsChanged))
        assertEquals(1, store.relationsVersion)
        assertTrue(requests.isEmpty())
        store.apply(setOf(HubEvent.TicketsChanged))
        assertEquals("Seed list", store.tickets.single().title)
        replies["GET /api/workspaces"] = """[{"id":"t1","label":"Garden","role":"viewer"}]"""
        store.apply(setOf(HubEvent.WorkspacesChanged))
        assertFalse(store.canEdit)
    }

    /** Runs the live updates as the app does while it is on screen. */
    private fun live(store: AppStore, test: suspend CoroutineScope.() -> Unit) = runBlocking {
        val running = launch { store.live() }
        // On a device Compose does this for every frame.
        val frames = launch { while (true) { Snapshot.sendApplyNotifications(); delay(2) } }
        try { test() } finally { running.cancel(); frames.cancel() }
    }

    private suspend fun until(what: String, check: () -> Boolean) {
        assertNotNull(what, withTimeoutOrNull(5_000) { while (!check()) delay(5); true })
    }

    @Test
    fun aLaunchOpensTheBoardUsedLastEvenIfLiveUpdatesAskFirst() {
        runBlocking { signIn("t2") }
        repeat(5) {
            val store = newStore()
            live(store) {
                launch { store.restore() }
                until("a board opens") { store.isBoardShown }
                assertEquals("t2", store.selected?.id)
            }
        }
    }

    @Test
    fun aFailedRequestBesideTheBoardDoesNotLookOffline() = runBlocking {
        val store = signIn()
        for (code in listOf(0, 500)) {
            failing["/api/workspaces"] = code
            store.loadWorkspaces()
            store.loadHubMeta()
            assertTrue("after $code", store.isOnline && store.canEdit)
        }
    }

    @Test
    fun aBusyHubLeavesTheBoardAsItIs() = runBlocking {
        val store = signIn()
        for (code in listOf(429, 500)) {
            failing["/api/board"] = code
            store.loadTickets()
            assertTrue("after $code", store.canEdit)
            assertNull(store.savedCopyDate)
        }
    }

    @Test
    fun theBoardComesBackByItself() {
        val store = runBlocking { signIn() }
        failing["/api/board"] = 0
        live(store) {
            until("it goes offline") { !store.isOnline && store.savedCopyDate != null }
            failing.clear()
            until("it recovers") { store.canEdit }
        }
    }

    @Test
    fun theFirstBoardShowsUpWhenItIsMade() {
        replies["GET /api/workspaces"] = "[]"
        val store = runBlocking { signIn() }
        live(store) {
            delay(50)
            assertNull(store.selected)
            assertTrue("the screen says there are none", store.hasLoadedWorkspaces && store.error == null)
            replies["GET /api/workspaces"] = """[{"id":"t1","label":"Garden"}]"""
            until("the board opens") { store.isBoardShown }
        }
    }

    @Test
    fun aBrokenKeyDoesNotStopTheLaunch() = runBlocking {
        ConnectionStore(values, secrets).save(SavedConnection("https://192.168.1.4:4321/", pairedHubId = "192.168.1.4:4321"))
        identities = object : IdentityStore by MemoryIdentities() {
            override fun load(hubId: String) = throw java.security.UnrecoverableKeyException("gone")
        }
        val store = relaunch()
        assertTrue(store.isReady)
        assertNull(store.client)
        assertNotNull(store.error)
    }

    @Test
    fun signingInOnTheComputerIsNotConfusedWithSigningInHere() = runBlocking {
        replies["GET /api/workspaces"] = """[{"id":"t1","label":"Garden","kind":"online"}]"""
        val store = signIn()
        failing["/api/board"] = 401
        store.loadTickets()
        assertTrue(store.error!!, "computer" in store.error!!)
        // Here the hub refuses this device for everything, so it is this sign-in that ended.
        failing["/api/meta"] = 401
        store.loadTickets()
        assertTrue(store.error!!, "Disconnect in Settings" in store.error!!)
        val signedOut = HubException.BadStatus(401, """{"error":"Not signed in. Run: scope auth login","code":"HUB_SIGNED_OUT"}""")
        assertEquals("Not signed in. Run: scope auth login", signedOut.message)
    }

    @Test
    fun relationsAreAskedForOnceAndKeptWhenARequestFails() = runBlocking {
        replies["GET /api/tickets/GRDN-1/relations?workspace=t1"] = """[{"type":"blocks","to_ticket_id":"GRDN-2"}]"""
        val store = signIn()
        fun asked() = requests.count { "/relations" in it }
        assertTrue(store.loadRelations())
        assertTrue(store.loadRelations())
        assertEquals(1, asked())
        store.apply(setOf(HubEvent.TicketsChanged))
        failing["/relations"] = 500
        assertFalse(store.loadRelations())
        assertEquals(2, asked())
        assertEquals("GRDN-2", store.relations.getValue("GRDN-1").single().toTicketId)
    }

    @Test
    fun aBusyHubIsAskedAgainForRelations() = runBlocking {
        replies["GET /api/tickets/GRDN-1/relations?workspace=t1"] = "[]"
        val store = signIn()
        failing["/relations"] = 429
        val loading = async { store.loadRelations() }
        delay(300)
        failing.clear()
        assertTrue(loading.await())
        assertEquals(setOf("GRDN-1"), store.relations.keys)
    }

    @Test
    fun aLocalHubMustKeepTheAuthorityItFirstShowed() = runBlocking {
        fun authority() = HeldCertificate.Builder().certificateAuthority(0).rsa2048().build()
        fun MockWebServer.show(authority: HeldCertificate) {
            val leaf = HeldCertificate.Builder().rsa2048().signedBy(authority).addSubjectAlternativeName("somewhere.local").build()
            useHttps(HandshakeCertificates.Builder().heldCertificate(leaf, authority.certificate).build().sslSocketFactory())
            dispatcher = server.dispatcher
        }
        val port = MockWebServer().use { hub ->
            hub.show(authority())
            hub.start()
            val store = newStore().apply { connect(SavedConnection("https://127.0.0.1:${hub.port}/", "sk_secret", "t1")) }
            store.loadTickets()
            assertTrue(store.canEdit)
            assertTrue(relaunch().canEdit)
            hub.port
        }
        MockWebServer().use { impostor ->
            impostor.show(authority())
            impostor.start(port)
            requests.clear()
            val store = relaunch()
            assertFalse(store.canEdit)
            assertTrue(store.error!!, "certificate" in store.error!!)
            assertEquals("the key was never sent", emptyList<String>(), requests)
        }
    }

    @Test
    fun boardsWorkWithoutAHub() = runBlocking {
        val store = relaunch()
        assertTrue(store.isReady && store.allBoards.isEmpty())
        store.select(store.startBoard("Trip", "TRIP"))
        assertTrue(store.canEdit)
        val made = store.createTicket(CreateTicket("Book a train", status = "todo"))
        store.createTicket(CreateTicket("Pack"))
        store.updateTicket(made.id, TicketUpdate(title = "Book the night train"))
        store.moveTicket(made.id, "done")
        assertEquals(listOf(made.id), store.search("night").map { it.id })
        store.deleteTicket("TRIP-2")
        assertEquals(listOf("Book the night train" to "done"), store.tickets.map { it.title to it.status })
        assertEquals(listOf("status", "title"), store.loadHistory().entries.map { it.field })
        assertThrows(BoardException.NoTitle::class.java) { runBlocking { store.createTicket(CreateTicket(" ")) } }
        assertNull(store.error)
        store.hasNetwork = false
        assertTrue(store.canEdit)

        val again = relaunch()
        assertEquals("Trip", again.selected?.displayName)
        assertEquals(store.tickets, again.tickets)
        assertEquals(emptyList<String>(), requests)
    }

    @Test
    fun boardsHereStayWhenAHubIsConnectedLostAndDisconnected() = runBlocking {
        val store = newStore()
        store.select(store.startBoard("Trip", "TRIP"))
        store.createTicket(CreateTicket("Pack"))
        offline = true
        assertThrows(java.io.IOException::class.java) { runBlocking { store.connect(connection()) } }
        assertEquals("Trip", store.selected?.name)
        offline = false
        store.connect(connection())
        assertEquals("connecting shows the hub's boards", "Garden", store.selected?.name)
        assertEquals(listOf("Trip", "Garden", "Shed"), store.allBoards.map { it.displayName })
        assertFalse(store.isOnlineBoard(store.boardsOnThisDevice.single()))

        store.select(store.boardsOnThisDevice.single())
        offline = true
        val later = relaunch()
        later.loadWorkspaces()
        assertEquals("Trip", later.selected?.name)
        assertEquals(listOf("Pack"), later.tickets.map { it.title })
        assertTrue(later.canEdit)
        assertFalse(later.isOnline)
        assertNull("the hub's troubles are nothing to this board", later.error)
        assertNotNull(later.hubProblem)
        requests.clear()
        later.updateTicket("TRIP-1", TicketUpdate(status = "done"))
        assertEquals(emptyList<String>(), requests)

        later.disconnect()
        assertEquals("Trip", later.selected?.name)
        assertEquals("done", later.tickets.single().status)
        assertEquals("done", relaunch().tickets.single().status)
    }

    @Test
    fun theHubIsStillCheckedWhileABoardHereIsOpen() {
        val store = runBlocking { signIn("t1") }
        runBlocking { store.select(store.startBoard("Trip", "TRIP")) }
        live(store) {
            until("connected") { store.isOnline }
            offline = true
            until("the hub is gone") { !store.isOnline }
            assertTrue(store.canEdit && store.error == null)
            offline = false
            until("the hub is back") { store.isOnline && store.hubProblem == null }
            assertEquals("Trip", store.selected?.name)
        }
    }

    @Test
    fun theHubsBoardOpenLastIsOpenedAgainNextToBoardsHere() = runBlocking {
        val store = signIn("t2")
        store.select(store.startBoard("Trip", "TRIP"))
        store.select(store.workspaces[1])
        assertEquals("Shed", relaunch().selected?.displayName)
        store.disconnect()
        assertEquals("Trip", store.selected?.displayName)
    }

    @Test
    fun deletingTheLastBoardGoesBackToTheStart() = runBlocking {
        val store = newStore()
        store.select(store.startBoard("One", "ONE"))
        store.select(store.startBoard("Two", "TWO"))
        store.renameBoard("Second")
        assertEquals("Second", store.selected?.displayName)
        assertEquals(listOf("One", "Second"), store.boardsOnThisDevice.map { it.displayName })
        store.deleteBoard()
        assertEquals("One", store.selected?.displayName)
        store.deleteBoard()
        assertTrue(store.selected == null && store.tickets.isEmpty() && store.allBoards.isEmpty())
        assertTrue(relaunch().allBoards.isEmpty())
        assertTrue(boards.root.walk().none { it.isFile })
    }

    @Test
    fun aBoardFromANewerVersionSaysSoAndIsLeftAlone() = runBlocking<Unit> {
        val store = newStore()
        val board = store.startBoard("Trip", "TRIP")
        val file = boardFolder(boards.root, board.id).changes
        file.appendText("""{"v":4,"id":"01KDFX00000000000000000009"}""" + "\n")
        val again = relaunch()
        assertFalse(again.canEdit)
        assertTrue(again.error!!, "Update the app" in again.error!!)
        assertThrows(BoardException.NewerVersion::class.java) { runBlocking { again.createTicket(CreateTicket("New")) } }
    }

    @Test
    fun aTaskOutlivesTheScreenThatStartedIt() = runBlocking {
        val store = signIn()
        val reply = CompletableDeferred<Unit>()
        var runs = 0
        store.task("create").run { runs++; reply.await() }
        val again = store.task("create")
        assertTrue(again.isRunning)
        again.run { runs++ }
        reply.complete(Unit)
        assertTrue(again.isDone)
        assertEquals("a second tap does nothing", 1, runs)
        again.clear()
        again.run { throw HubException.Offline() }
        assertFalse(again.isDone)
        assertNotNull(again.problem)
    }

    /** A phone whose boards are shared with this store, and the store itself. */
    private suspend fun sharedWithAnother(mailboxes: TestMailboxes, store: AppStore): TestPhone {
        val other = TestPhone(folder.newFolder(), connect = mailboxes::mailbox)
        other.sync.prepareToAdd()
        val device = DeviceKeys.make()
        store.devices.join(other.sync.add(device.card), device)
        return other
    }

    private fun storeWith(mailboxes: TestMailboxes) = AppStore(
        ConnectionStore(values, secrets), BoardCache(folder.root), identities,
        DeviceSync(boardsIn(boards.root), boards.root.resolve("devices"), MemoryDeviceKeys(), connect = mailboxes::mailbox),
        values, background, Dispatchers.Unconfined, retryMillis = 20,
    )

    @Test
    fun aBoardFromAnotherDeviceShowsUpAndGoesAgain() = runBlocking {
        val mailboxes = TestMailboxes()
        val store = storeWith(mailboxes)
        store.restore()
        val other = sharedWithAnother(mailboxes, store)
        assertNull(store.selected)
        val board = other.start("Kitchen")
        other.add("Paint", "Kitchen")
        repeat(2) {
            other.sync.syncOnce()
            store.devices.syncOnce()
        }
        waitFor { store.tickets.isNotEmpty() }
        assertEquals("Kitchen", store.selected?.name)
        assertEquals(listOf("Paint"), store.tickets.map { it.title })

        // An edit on the other device shows without opening the board again.
        other.add("Tiles", "Kitchen")
        other.sync.syncOnce()
        store.devices.syncOnce()
        waitFor { store.tickets.size == 2 }

        other.delete(board)
        other.sync.syncOnce()
        store.devices.syncOnce()
        waitFor { store.boardsOnThisDevice.isEmpty() && store.selected == null }
    }

    @Test
    fun deletingABoardHereDeletesItOnTheOtherDevice() = runBlocking {
        val mailboxes = TestMailboxes()
        val store = storeWith(mailboxes)
        store.restore()
        val other = sharedWithAnother(mailboxes, store)
        store.open(store.startBoard("Garden", "GA"))
        waitFor { store.selected?.name == "Garden" }
        repeat(2) {
            store.devices.syncOnce()
            other.sync.syncOnce()
        }
        assertEquals(listOf("Garden"), other.names)
        store.deleteBoard()
        store.devices.syncOnce()
        other.sync.syncOnce()
        assertTrue(other.names.isEmpty())
    }

    private suspend fun waitFor(isTrue: () -> Boolean) {
        repeat(200) { if (!isTrue()) delay(10) }
        assertTrue(isTrue())
    }
}
