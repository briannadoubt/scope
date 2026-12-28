package com.briannadoubt.scope.store

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred

/**
 * Makes sure the device's owner is the one adding or removing devices. The screen in front
 * answers [request], because only a screen can ask for a fingerprint or the screen lock.
 */
@Stable
class Owner {
    var request by mutableStateOf<CompletableDeferred<Boolean>?>(null)
        private set

    /** Throws if the owner didn't confirm it. */
    suspend fun check() {
        val asked = CompletableDeferred<Boolean>()
        request?.complete(false)
        request = asked
        try {
            if (!asked.await()) throw NotConfirmed()
        } finally {
            if (request === asked) request = null
        }
    }

    class NotConfirmed : Exception("Scope has to check that it's you first.")
}
