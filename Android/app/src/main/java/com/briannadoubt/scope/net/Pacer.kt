package com.briannadoubt.scope.net

import kotlinx.coroutines.delay

/**
 * Spreads out requests to an online hub, which allows an account a burst of 50 and then
 * 5 a second. This stays well under that, because agents may share the account.
 */
internal class Pacer(private val burst: Int = 25, private val perSecond: Int = 3, private val now: () -> Long = System::nanoTime) {
    private var ready = burst.toDouble()
    private var checkedAt = now()

    suspend fun take() {
        val time = now()
        ready = (ready + (time - checkedAt) / 1e9 * perSecond).coerceAtMost(burst.toDouble()) - 1
        checkedAt = time
        // Below zero, this request has a place in the queue behind the others.
        if (ready < 0) delay((-ready / perSecond * 1000).toLong())
    }
}
