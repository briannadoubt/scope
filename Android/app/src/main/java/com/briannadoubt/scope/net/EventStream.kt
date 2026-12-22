package com.briannadoubt.scope.net

import com.briannadoubt.scope.model.HubJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import java.io.IOException
import java.util.concurrent.TimeUnit

enum class HubEvent {
    Connected,

    /** The stream dropped or couldn't open. Sent once until it connects again. */
    Disconnected,

    /** Something on the board changed. The hub doesn't say enough to patch it, so reload. */
    TicketsChanged,
    RelationsChanged,

    /** A board was added, removed, renamed, or changed its connection state. */
    WorkspacesChanged,
}

/** Collects server-sent event lines into one event at each blank line. */
class SseParser {
    private var name = ""
    private val data = mutableListOf<String>()

    fun line(line: String): HubEvent? {
        when {
            line.isEmpty() -> {
                val event = if (name == "change" && data.isNotEmpty()) decode(data.joinToString("\n")) else null
                name = ""
                data.clear()
                return event
            }
            line.startsWith("event:") -> name = line.substring(6).trim()
            line.startsWith("data:") -> data += line.substring(5).trim()
        }
        return null
    }

    private fun decode(json: String): HubEvent? {
        val type = runCatching { HubJson.parseToJsonElement(json).jsonObject.getValue("type").jsonPrimitive.content }
            .getOrNull() ?: return null
        return when (type) {
            "presence" -> null
            "relation.added", "relation.removed" -> HubEvent.RelationsChanged
            "workspace.attached", "workspace.detached", "workspace.updated" -> HubEvent.WorkspacesChanged
            else -> HubEvent.TicketsChanged
        }
    }
}

/** The board's live events. Reconnects by itself for as long as it is collected. */
fun HubClient.events(workspace: String?, firstRetryMillis: Long = 2_000): Flow<HubEvent> = callbackFlow {
    // The hub sends a keepalive every 20 seconds, so a minute of silence is a dead connection.
    val streaming = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
    val request = request("events", workspace).header("Accept", "text/event-stream").build()
    var call: Call? = null
    launch(Dispatchers.IO) {
        var reportedDrop = false
        var wait = firstRetryMillis
        while (isActive) {
            val current = streaming.newCall(request).also { call = it }
            if (!isActive) break
            try {
                current.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    send(HubEvent.Connected)
                    reportedDrop = false
                    wait = firstRetryMillis
                    val parser = SseParser()
                    while (true) parser.line(response.body.source().readUtf8Line() ?: break)?.let { send(it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                // Reconnect below.
            }
            if (!reportedDrop) {
                reportedDrop = true
                send(HubEvent.Disconnected)
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(15_000)
        }
    }
    awaitClose { call?.cancel() }
}
