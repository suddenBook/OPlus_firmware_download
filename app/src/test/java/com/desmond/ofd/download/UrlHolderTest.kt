package com.desmond.ofd.download

import com.desmond.ofd.firmware.LinkProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class UrlHolderTest {

    @Test fun there_is_no_url_before_the_first_refresh() = runBlocking {
        val calls = AtomicInteger()
        val holder = holderOf(calls)
        assertEquals("" to 0, holder.current())
        holder.refresh(0)
        assertEquals(1, calls.get())
        assertEquals("url-1" to 1, holder.current())
    }

    @Test fun every_refresh_begins_at_the_source() = runBlocking {
        val asked = mutableListOf<String>()
        val holder = UrlHolder("gate://x", beforeRetry = { e, _ -> throw e }) { source ->
            asked += source
            "link-${asked.size}"
        }
        holder.refresh(0)
        holder.refresh(1)
        assertEquals(listOf("gate://x", "gate://x"), asked)
        assertEquals("link-2" to 2, holder.current())
    }

    @Test fun concurrent_refresh_of_one_generation_resolves_exactly_once() = runBlocking {
        // The case that matters: 64 workers all see their link expire at the same instant.
        // Without single-flight this would be 64 requests to the gate in a burst.
        val calls = AtomicInteger()
        val holder = holderOf(calls, delayMs = 20)
        holder.refresh(0)
        coroutineScope { repeat(64) { launch { holder.refresh(1) } } }
        assertEquals("one initial + exactly one refresh", 2, calls.get())
        assertEquals("url-2" to 2, holder.current())
    }

    @Test fun refresh_of_a_stale_generation_does_not_resolve_again() = runBlocking {
        val calls = AtomicInteger()
        val holder = holderOf(calls)
        holder.refresh(0)
        holder.refresh(0)
        assertEquals("no extra resolve for a generation already superseded", 1, calls.get())
        assertEquals("url-1" to 1, holder.current())
    }

    @Test fun a_link_that_has_just_replaced_another_one_is_not_replaced_again() = runBlocking {
        var now = 0L
        val calls = AtomicInteger()
        val holder = UrlHolder("gate", { e, _ -> throw e }, nowMs = { now }) { "url-${calls.incrementAndGet()}" }
        holder.refresh(0)
        holder.refresh(1)
        assertEquals("the first link may be replaced at any time", "url-2" to 2, holder.current())
        repeat(64) { holder.refresh(2) }
        assertEquals("url-2" to 2, holder.current())
        now += 30_000
        holder.refresh(2)
        assertEquals("url-3" to 3, holder.current())
    }

    @Test fun a_source_in_trouble_gets_one_caller_until_it_recovers() = runBlocking {
        val calls = AtomicInteger()
        val waits = mutableListOf<Pair<String?, Int>>()
        val holder = UrlHolder(
            "gate",
            beforeRetry = { error, failures ->
                waits += error.message to failures
                delay(5)
            },
        ) {
            val call = calls.incrementAndGet()
            if (call in 2..4) throw IOException("outage $call")
            "url-$call"
        }
        holder.refresh(0)
        coroutineScope { repeat(64) { launch { holder.refresh(1) } } }
        assertEquals(listOf("outage 2" to 1, "outage 3" to 2, "outage 4" to 3), waits)
        assertEquals(5, calls.get())
        assertEquals("url-5" to 2, holder.current())
    }

    @Test fun after_a_final_refusal_nobody_asks_the_source_again() = runBlocking {
        val calls = AtomicInteger()
        val holder = UrlHolder(
            "gate",
            beforeRetry = { _, _ -> throw DownloadFailedException(DownloadFailure.BadLink(LinkProblem.PackageGone)) },
        ) { if (calls.incrementAndGet() > 1) throw IOException("refused") else "url" }
        holder.refresh(0)
        // Supervised, so that the first failure does not cancel the others while they wait for their turn.
        val failures = supervisorScope {
            List(64) { async { runCatching { holder.refresh(1) }.exceptionOrNull() } }.awaitAll()
        }
        assertTrue(failures.all { it is DownloadFailedException })
        assertEquals("one link, one refusal", 2, calls.get())
        assertEquals("url" to 1, holder.current())
    }

    @Test fun cancellation_is_not_swallowed_as_a_failed_refresh() = runBlocking {
        val holder = UrlHolder(
            "gate",
            beforeRetry = { _, _ -> error("a cancelled call must not be repeated") },
        ) { throw CancellationException("cancelled by user") }
        assertTrue(runCatching { holder.refresh(0) }.exceptionOrNull() is CancellationException)
    }

    private fun holderOf(calls: AtomicInteger, delayMs: Long = 0) = UrlHolder("gate", beforeRetry = { e, _ -> throw e }) {
        if (delayMs > 0) delay(delayMs)
        "url-${calls.incrementAndGet()}"
    }
}
