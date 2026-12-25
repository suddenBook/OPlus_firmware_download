package com.desmond.ofd.http

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The last refusal of a server. It is meant for the phone's address and so holds for every question. While it holds,
 * the app repeats it instead of asking again.
 */
internal class LastRefusal(private val now: () -> Long) {

    private class Refusal(val code: Int, val savedAt: Long, val silence: Duration)

    @Volatile private var refusal: Refusal? = null

    /** Notes [trouble] for as long as it asks the app to wait. */
    fun note(trouble: RequestTrouble.Http) {
        val silence = minOf(trouble.retryAfterSeconds?.seconds ?: USUAL_SILENCE, LONGEST_SILENCE)
        refusal = Refusal(trouble.code, savedAt = now(), silence)
    }

    /** The refusal with the wait that is left of it, or null if it no longer holds. */
    fun current(): RequestTrouble.Http? {
        val last = refusal ?: return null
        val age = (now() - last.savedAt).milliseconds
        // A clock that was set back ends it rather than prolong it.
        if (age >= Duration.ZERO && age < last.silence) {
            return RequestTrouble.Http(last.code, (last.silence - age).inWholeSeconds)
        }
        // Dropped for good, because a clock that is set back could make it hold again.
        refusal = null
        return null
    }

    private companion object {
        /** How long a refusal holds when the server names no time, and at most. */
        val USUAL_SILENCE = 5.minutes
        val LONGEST_SILENCE = 1.hours
    }
}
