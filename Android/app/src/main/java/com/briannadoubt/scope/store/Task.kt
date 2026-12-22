package com.briannadoubt.scope.store

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.briannadoubt.scope.net.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Something the user asked for, such as saving a ticket. It belongs to the store and not
 * to a screen: rotating or folding the device rebuilds the screen, and must neither stop
 * a request that the hub may already have acted on nor forget how it went.
 */
@Stable
class Task internal constructor(private val scope: CoroutineScope) {
    var isRunning by mutableStateOf(false)
        private set

    /** Stays true until the screen has dealt with it and calls [clear]. */
    var isDone by mutableStateOf(false)
        private set
    var failure by mutableStateOf<Exception?>(null)
        private set
    val problem: String? get() = failure?.userMessage
    private var job: Job? = null

    fun run(work: suspend () -> Unit) {
        if (isRunning) return
        isRunning = true
        isDone = false
        failure = null
        job = scope.launch {
            try {
                work()
                isDone = true
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failure = e
            } finally {
                isRunning = false
            }
        }
    }

    fun clear() {
        if (isRunning) return
        isDone = false
        failure = null
    }

    internal fun cancel() {
        job?.cancel()
    }
}
