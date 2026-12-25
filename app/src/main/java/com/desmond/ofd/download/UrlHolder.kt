package com.desmond.ofd.download

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * A download's current URL, plus the ability to get a fresh one from the source.
 *
 * Pre-signed firmware URLs expire within minutes and a multi-GB download outlives them — when
 * that happens the CDN rejects every new range at once. A worker that sees such a rejection asks
 * for a refresh, quoting the generation it was using. Exactly one re-resolution happens per
 * generation however many workers noticed at the same moment; the others pick up whatever URL the
 * first one installed. Without that, 64 workers noticing together would mean 64 requests to
 * OPPO's gate in a burst.
 *
 * Failed attempts are repeated here as well, so that a source in trouble gets one caller and not 64.
 */
internal class UrlHolder(
    private val sourceUrl: String,
    /**
     * Waits after a failure, given how many there were in a row. Throws a [DownloadFailedException]
     * when there is no point in going on, and then nobody asks the source again.
     */
    private val beforeRetry: suspend (error: IOException, failures: Int) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Follows the source to a link that the CDN has just accepted. */
    private val resolve: suspend (sourceUrl: String) -> String,
) {
    private val mutex = Mutex()
    // Publish the URL and generation together; separate volatile reads could pair an old URL
    // with a new generation and cause a worker to refresh the wrong link.
    @Volatile private var snapshot = "" to 0
    private var mintedAtMs = 0L
    private var end: DownloadFailedException? = null

    /** The current URL paired with the generation it belongs to. Generation 0 means there is none yet. */
    fun current(): Pair<String, Int> = snapshot

    /**
     * Makes sure that the URL is newer than [seenGeneration]. Returns at once when another caller
     * already took care of it, and also when the URL has only just replaced another one: it cannot
     * have expired yet, so if the CDN refuses it as well, a third one would not help.
     */
    suspend fun refresh(seenGeneration: Int): Unit = mutex.withLock {
        var failures = 0
        while (snapshot.second == seenGeneration) {
            if (seenGeneration > 1 && nowMs() - mintedAtMs < SHORTEST_LIFE_MS) return@withLock
            end?.let { throw it }
            try {
                snapshot = resolve(sourceUrl) to seenGeneration + 1
                mintedAtMs = nowMs()
            } catch (e: IOException) {
                try {
                    beforeRetry(e, ++failures)
                } catch (final: DownloadFailedException) {
                    end = final
                    throw final
                }
            }
        }
    }

    private companion object {
        const val SHORTEST_LIFE_MS = 30_000L
    }
}
