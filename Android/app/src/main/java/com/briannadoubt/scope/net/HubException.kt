package com.briannadoubt.scope.net

import com.briannadoubt.scope.model.HubJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

sealed class HubException(message: String) : Exception(message) {
    class BadStatus(val code: Int, body: String) : HubException(describe(code, body)) {
        /** The hub answered, but only to say that it can't reach the online board. */
        val isBoardUnreachable = code == 502 && reply(body)?.code == "HUB_UNREACHABLE"
    }

    class Offline : HubException("You're offline. Try again when the network returns.")
    class ReadOnly : HubException("You can look at this board, but not change it.")

    /** The hub refused the key or certificate while connecting. */
    class Rejected(message: String) : HubException(message)
    class InsecureAddress : HubException("A hub on the internet needs an https:// address.")
    class Pairing(message: String) : HubException(message)

    @Serializable
    private data class Reply(val error: String, val code: String? = null)

    companion object {
        private fun reply(body: String) = runCatching { HubJson.decodeFromString<Reply>(body) }.getOrNull()

        fun errorText(body: String): String? = reply(body)?.error

        private fun describe(code: Int, body: String) = when (code) {
            401 -> "Your sign-in is no longer valid. Disconnect in Settings, then connect again with a new API key or pairing code."
            else -> reply(body)?.error ?: "The hub answered with an error (HTTP $code)."
        }
    }
}

private val Throwable.isCertificateProblem get() = this is SSLHandshakeException || this is SSLPeerUnverifiedException

/** Whether this means the hub, or the online board behind it, couldn't be reached at all. */
val Throwable.isUnreachable: Boolean
    get() = if (this is HubException.BadStatus) isBoardUnreachable else this is IOException && !isCertificateProblem

val Throwable.userMessage: String
    get() = when {
        this is HubException -> message!!
        isCertificateProblem -> "The hub's certificate isn't trusted, so the app didn't connect."
        this is UnknownHostException -> "Can't find a hub at that address."
        this is IOException -> "Can't reach the hub."
        this is SerializationException -> "The hub sent a reply this app can't read."
        else -> message ?: "Something went wrong."
    }
