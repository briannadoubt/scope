package com.briannadoubt.scope

import com.briannadoubt.scope.net.HubClient
import com.briannadoubt.scope.net.HubEvent
import com.briannadoubt.scope.net.HubTrust
import com.briannadoubt.scope.net.SseParser
import com.briannadoubt.scope.net.events
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class EventStreamTest {
    private fun parse(text: String): List<HubEvent> = SseParser().let { parser -> text.lines().mapNotNull(parser::line) }

    private fun change(type: String) = parse("event: change\ndata: {\"type\":\"$type\",\"workspace\":\"SCP\"}\n\n")

    @Test
    fun framesEndAtBlankLines() {
        assertEquals(
            listOf(HubEvent.TicketsChanged),
            parse("retry: 2000\nevent: hello\ndata: {}\n\n: keepalive\n\nevent: change\ndata: {\"type\":\n" + "data: \"ticket.updated\"}\n\n"),
        )
        assertEquals("an unfinished frame isn't an event", emptyList<HubEvent>(), parse("event: change\ndata: {\"type\":\"x\"}"))
        assertEquals("the name doesn't carry over", emptyList<HubEvent>(), parse("event: change\n\ndata: {\"type\":\"x\"}\n\n"))
        assertEquals(emptyList<HubEvent>(), parse("event: change\ndata: not json\n\n"))
    }

    @Test
    fun kindsOfChange() {
        for (type in listOf("sync.applied", "remote.pulled", "gossip.pulled", "ticket.updated", "comment.added", "external")) {
            assertEquals(type, listOf(HubEvent.TicketsChanged), change(type))
        }
        assertEquals(listOf(HubEvent.RelationsChanged), change("relation.added"))
        assertEquals(listOf(HubEvent.WorkspacesChanged), change("workspace.updated"))
        assertEquals(emptyList<HubEvent>(), change("presence"))
    }

    @Test
    fun carriesTheKeyAndReconnectsAfterADrop() = runBlocking {
        MockWebServer().use { server ->
            val body = "retry: 2000\r\nevent: change\r\ndata: {\"type\":\"ticket.updated\"}\r\n\r\n"
            server.enqueue(MockResponse(code = 200, body = body))
            server.enqueue(MockResponse(code = 503))
            server.enqueue(MockResponse(code = 200, body = body))
            server.start()
            val client = HubClient(server.url("/"), "sk_test", HubTrust.httpClient(server.url("/")))
            val events = withTimeout(10_000) { client.events("SCP", firstRetryMillis = 10).take(5).toList() }
            assertEquals(
                listOf(HubEvent.Connected, HubEvent.TicketsChanged, HubEvent.Disconnected, HubEvent.Connected, HubEvent.TicketsChanged),
                events,
            )
            val request = server.takeRequest()
            assertEquals("Bearer sk_test", request.headers["Authorization"])
            assertEquals("text/event-stream", request.headers["Accept"])
            assertEquals("/events?workspace=SCP", request.target)
        }
    }
}
