package com.briannadoubt.scope

import androidx.compose.runtime.saveable.SaverScope
import com.briannadoubt.scope.model.HubJson
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.net.HubInfo
import com.briannadoubt.scope.net.Pacer
import com.briannadoubt.scope.net.fingerprintFor
import com.briannadoubt.scope.net.retrying
import com.briannadoubt.scope.ui.ticket.OpenTicket
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OpenTicketTest {
    private val ticket = HubJson.decodeFromString<Ticket>(
        """{"id":"GRDN-1","title":"Plants","type":"story","status":"todo","priority":"medium","labels":[],"created_at":"2026-01-01T00:00:00.000Z","updated_at":"2026-01-01T00:00:00.000Z"}""",
    )

    private fun editing() = OpenTicket().apply {
        follow("t1")
        show("GRDN-1")
        edit(ticket)
        draft = draft!!.copy(title = "Plants and seeds")
    }

    /** What the system does when it rebuilds the screen. */
    private fun rebuilt(open: OpenTicket): OpenTicket = with(OpenTicket.saver) {
        restore(with(SaverScope { true }) { save(open) }!!)!!
    }

    @Test
    fun editsSurviveARebuiltScreen() {
        val open = rebuilt(editing())
        assertEquals("GRDN-1", open.id)
        assertTrue(open.hasEdits)
        assertEquals("Plants and seeds", open.draft!!.title)
        // A launch has no board for a moment. That must not close the ticket.
        open.follow(null)
        open.follow("t1")
        assertTrue(open.hasEdits)
    }

    @Test
    fun leavingATicketWithEditsAsksFirst() {
        val open = editing()
        open.show(null)
        assertTrue(open.isAsking)
        open.keepEditing()
        assertEquals("Plants and seeds", open.draft!!.title)
        open.show("GRDN-2")
        open.discard()
        assertEquals("GRDN-2", open.id)
        assertFalse(open.hasEdits)
    }

    @Test
    fun aTicketNeverOpensOnAnotherBoard() {
        val open = OpenTicket().apply { follow("t1"); show("GRDN-1") }
        assertNull(rebuilt(open).apply { follow("t2") }.id)
    }

    @Test
    fun aTypedAddressUsesTheAnnouncedAuthority() {
        val hubs = listOf(HubInfo("Studio", "192.168.1.4", 4321, "https", "aa:bb"), HubInfo("Old", "192.168.1.5", 4321, "http", "cc"))
        assertEquals("aa:bb", hubs.fingerprintFor("https://192.168.1.4:4321/".toHttpUrl()))
        assertNull(hubs.fingerprintFor("https://192.168.1.4:9999/".toHttpUrl()))
        assertNull(hubs.fingerprintFor("https://192.168.1.5:4321/".toHttpUrl()))
    }

    @Test
    fun aFailedLookupIsTriedAgain() = runTest {
        var tries = 0
        assertTrue(retrying(listOf(1_000, 2_000)) { ++tries == 3 })
        assertEquals(3_000, currentTime)
        assertFalse(retrying(listOf(1_000)) { false })
    }

    @Test
    fun manyRequestsStayUnderTheHubsLimit() = runTest {
        val pacer = Pacer(burst = 25, perSecond = 3) { currentTime * 1_000_000 }
        repeat(25) { pacer.take() }
        assertEquals(0, currentTime)
        repeat(55) { pacer.take() }
        assertTrue("$currentTime", currentTime in 18_000..19_000)
    }
}
