package com.briannadoubt.scope.net

import com.briannadoubt.scope.model.HubJson
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Talks to one hub. Every call names its board, so a reply can't land on another one. */
class HubClient(val baseUrl: HttpUrl, private val token: String?, val http: OkHttpClient) {

    fun request(path: String, workspace: String? = null, query: Map<String, String> = emptyMap()): Request.Builder {
        val url = baseUrl.newBuilder().addPathSegments(path)
        query.forEach { (name, value) -> url.addQueryParameter(name, value) }
        workspace?.let { url.addQueryParameter("workspace", it) }
        return Request.Builder().url(url.build())
            .header("Accept", "application/json")
            .apply { token?.let { header("Authorization", "Bearer $it") } }
    }

    /** The reply as sent, for callers that also keep a copy. */
    suspend fun getText(path: String, workspace: String? = null, query: Map<String, String> = emptyMap()): String =
        http.newCall(request(path, workspace, query).build()).text()

    suspend inline fun <reified T> get(path: String, workspace: String? = null, query: Map<String, String> = emptyMap()): T =
        HubJson.decodeFromString(getText(path, workspace, query))

    suspend inline fun <reified B, reified T> send(method: String, path: String, workspace: String?, body: B): T {
        val json = HubJson.encodeToString(body).toRequestBody(JSON)
        return HubJson.decodeFromString(http.newCall(request(path, workspace).method(method, json).build()).text())
    }

    suspend fun delete(path: String, workspace: String?) {
        http.newCall(request(path, workspace).delete(RequestBody.EMPTY).build()).text()
    }

    companion object {
        val JSON = "application/json".toMediaType()
    }
}

/** Runs the call and returns its body, or throws [HubException.BadStatus]. */
suspend fun Call.text(): String = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) {
            val result = runCatching {
                response.use {
                    val body = it.body.string()
                    if (!it.isSuccessful) throw HubException.BadStatus(it.code, body, it.header("Retry-After")?.toLongOrNull())
                    body
                }
            }
            result.fold(continuation::resume, continuation::resumeWithException)
        }
    })
}
