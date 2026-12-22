package com.briannadoubt.scope

import com.briannadoubt.scope.model.TicketUpdate
import com.briannadoubt.scope.net.HubEvent
import com.briannadoubt.scope.net.HubException
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.store.BoardCache
import com.briannadoubt.scope.store.ConnectionStore
import com.briannadoubt.scope.store.SavedConnection
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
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

class AppStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val values = MemoryValues()
    private val secrets = MemorySecrets()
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
                return MockResponse(code = status, body = replies[key] ?: "{}")
            }
        }
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun newStore() = AppStore(ConnectionStore(values, secrets), BoardCache(folder.root), MemoryIdentities(), Dispatchers.Unconfined)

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
}
