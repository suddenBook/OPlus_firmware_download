package com.desmond.ofd.download

import com.desmond.ofd.download.DownloadEngine.Outcome
import com.desmond.ofd.download.FakeCdn.Companion.GATE
import com.desmond.ofd.download.FakeCdn.Companion.hang
import com.desmond.ofd.download.FakeCdn.Companion.range
import com.desmond.ofd.firmware.LinkProblem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/** What the engine does when something goes wrong half way. */
class DownloadEngineRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val cdn = FakeCdn()
    private val time = FastTime()
    private val target by lazy { FileTarget(temporary.newFile("firmware.zip")) }
    private val transfer = Transfer()
    private val engine = DownloadEngine(cdn.client, cdn.client, Dispatchers.IO, time::nowMs, time::pause)
    private var checksum: String? = TestFirmware.md5

    @Test fun a_file_assembled_across_many_interruptions_has_every_byte_in_place() = runBlocking {
        for (seed in 1..3) {
            val random = Random(seed)
            val transfer = Transfer()
            cdn.served.set(0)
            // Connections break, servers are busy, and links expire all the time.
            cdn.beforePiece = { _, _ -> if (random.nextInt(1_500) == 0) throw IOException("Connection reset") }
            cdn.intercept = { request ->
                when (if (request.range() == 0L..0L) -1 else random.nextInt(12)) {
                    0 -> throw UnknownHostException("cdn.test")
                    1 -> cdn.error(request, 503, retryAfter = 2)
                    2 -> cdn.error(request, 403)
                    else -> null
                }
            }
            // And the whole pass is stopped again and again, as for a lost network.
            var passes = 0
            while (!transfer.complete) {
                val stopAt = cdn.served.get() + random.nextLong(1 * MIB, 25 * MIB)
                val pass = launch(Dispatchers.Default) { download(transfer) }
                while (pass.isActive && cdn.served.get() < stopAt) delay(1)
                pass.cancelAndJoin()
                passes++
            }
            TestFirmware.assertComplete(target.file)
            assertTrue("seed $seed took only $passes passes", passes > 3)
            assertServedOnce()
            target.file.writeBytes(byteArrayOf())
        }
    }

    @Test fun a_gap_in_the_network_costs_no_progress() = runBlocking {
        val gapEnds = AtomicLong(NEVER)
        val isDown = {
            if (cdn.served.get() > TestFirmware.SIZE / 2) gapEnds.compareAndSet(NEVER, time.nowMs() + 30_000)
            time.nowMs() < gapEnds.get()
        }
        cdn.intercept = { if (isDown()) throw UnknownHostException("cdn.test") else null }
        cdn.interceptGate = cdn.intercept
        cdn.beforePiece = { _, _ -> if (isDown()) throw IOException("Software caused connection abort") }

        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
    }

    @Test fun a_busy_part_of_the_server_does_not_stop_the_other_parts() = runBlocking {
        val refusals = AtomicInteger()
        val quarter = TestFirmware.SIZE / 4
        cdn.intercept = { request ->
            if (request.range()!!.first == 2 * quarter && refusals.get() < 10) {
                refusals.incrementAndGet()
                cdn.error(request, 503, retryAfter = 7)
            } else null
        }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
        assertEquals(10, refusals.get())
        for (start in listOf(quarter, 3 * quarter)) {
            assertEquals("the others were not disturbed", 1, cdn.ranges.count { it.first == start })
        }
        assertEquals("the server's own waiting time is respected", 10, time.pauses.count { it >= 7_000 })
    }

    @Test fun the_other_parts_arrive_while_one_is_refused() = runBlocking {
        val quarter = TestFirmware.SIZE / 4
        cdn.intercept = {
            if (it.range()!!.first == 2 * quarter && cdn.served.get() < 3 * quarter) cdn.error(it, 503) else null
        }
        assertEquals(Outcome.Complete, download(engine = engineInFastMotion(100)))
        assertServedOnce()
    }

    @Test fun a_worker_that_was_told_to_wait_does_not_hold_up_a_complete_file() = runBlocking {
        val patient = DownloadEngine(cdn.client, cdn.client, Dispatchers.IO, pause = { if (it >= 60_000) awaitCancellation() })
        val refused = AtomicBoolean()
        cdn.intercept = { request ->
            if (request.range()!!.first == TestFirmware.SIZE / 2 && refused.compareAndSet(false, true)) {
                cdn.error(request, 429, retryAfter = 3_600)
            } else null
        }
        val outcome = withTimeout(20_000) {
            patient.download(GATE, target, transfer, TestFirmware.SIZE, checksum) {}
        }
        assertEquals(Outcome.Complete, outcome)
        TestFirmware.assertComplete(target.file)
    }

    @Test fun a_server_that_refuses_every_link_is_not_flooded_with_requests_for_new_ones() = runBlocking {
        cdn.intercept = { if (it.range() == 0L..0L) null else cdn.error(it, 403) }
        assertTrue(download() is Outcome.Stalled)
        // One new link right away, and then at most one every 30 seconds.
        assertTrue("${cdn.links} links in ${time.nowMs()} ms", cdn.links.get() <= 2 + time.nowMs() / 30_000)
    }

    @Test fun a_storage_that_takes_long_to_finish_is_not_called_a_silent_source() = runBlocking {
        val progress = ConcurrentLinkedQueue<DownloadProgress>()
        target.onSync = {
            // Long enough for a few reports of the progress before and after the wait.
            Thread.sleep(600)
            time.advance(DownloadEngine.GIVE_UP_AFTER_MS * 2)
            Thread.sleep(600)
        }
        val outcome = engine.download(GATE, target, transfer, TestFirmware.SIZE, checksum) { progress.add(it) }
        assertEquals(Outcome.Complete, outcome)
        assertTrue(progress.none { it.stalled })
    }

    @Test fun it_gives_up_after_ten_minutes_without_a_new_byte_and_keeps_what_it_has() = runBlocking {
        cdn.beforePiece = { _, _ -> if (cdn.served.get() > 10 * MIB) throw IOException("Connection reset") }
        assertTrue(download() is Outcome.Stalled)
        assertTrue(time.nowMs() >= 10 * 60_000)
        assertTrue(transfer.written >= 10 * MIB)

        // The next pass gets only the rest.
        cdn.beforePiece = { _, _ -> }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
    }

    @Test fun ten_minutes_are_about_ten_minutes_and_a_doubtful_network_gets_less() = runBlocking {
        fun now() = System.nanoTime() / 1_000_000 * 1_000
        val quick = engineInFastMotion(1_000)
        cdn.intercept = { throw UnknownHostException("cdn.test") }
        suspend fun waitUntilStalled(limitMs: Long): Long {
            val from = now()
            val outcome = quick.download(
                GATE, target, Transfer(), TestFirmware.SIZE, checksum, giveUpAfterMs = { limitMs },
            ) {}
            assertTrue(outcome is Outcome.Stalled)
            return (now() - from) / 60_000
        }
        assertTrue(waitUntilStalled(DownloadEngine.GIVE_UP_AFTER_MS) in 10..60)
        assertTrue(waitUntilStalled(60_000) in 1..9)
    }

    @Test fun a_trickle_of_data_keeps_the_download_alive_for_hours() = runBlocking {
        val turn = AtomicInteger()
        val starts = ConcurrentHashMap<Call, Long>()
        cdn.intercept = { request ->
            if (request.range() != 0L..0L && turn.incrementAndGet() % 2 == 0) cdn.error(request, 429, retryAfter = 60) else null
        }
        cdn.beforePiece = { position, call ->
            if (position - starts.computeIfAbsent(call) { position } >= 512 * 1024) throw IOException("Connection reset")
        }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertTrue("took only ${time.nowMs() / 60_000} minutes", time.nowMs() > 30 * 60_000)
    }

    @Test fun connections_that_are_always_cut_short_are_not_reopened_without_a_pause() = runBlocking {
        val starts = ConcurrentHashMap<Call, Long>()
        val cuts = AtomicInteger()
        cdn.beforePiece = { position, call ->
            if (position - starts.computeIfAbsent(call) { position } >= 256 * 1024) {
                cuts.incrementAndGet()
                throw IOException("Connection reset")
            }
        }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
        assertTrue(cuts.get() > 100)
        assertEquals("one pause after every cut", cuts.get(), time.pauses.size)
        assertTrue(time.pauses.all { it >= 250 })
    }

    @Test fun a_storage_error_ends_the_download_at_once() = runBlocking {
        for (trouble in StorageTrouble.entries) {
            val transfer = Transfer()
            target.onWrite = { if (transfer.written > 30 * MIB) throw FileTarget.failure(trouble) }
            assertEquals(trouble, ((download(transfer) as Outcome.Failed).failure as DownloadFailure.Storage).trouble)
            val requests = cdn.requests.size
            delay(50)
            assertEquals("nothing is tried again", requests, cdn.requests.size)
        }
    }

    @Test fun a_storage_that_others_fill_is_noticed_on_the_way() = runBlocking {
        target.spare = { if (cdn.served.get() > 10 * MIB) 0 else 1L shl 30 }
        val failure = (download() as Outcome.Failed).failure as DownloadFailure.Storage
        assertEquals(StorageTrouble.FULL, failure.trouble)
        assertTrue("not only at the end", cdn.served.get() < TestFirmware.SIZE / 2)
    }

    @Test fun a_download_never_takes_more_than_the_storage_can_spare_however_late_that_counts() = runBlocking {
        for (countsAtOnce in listOf(true, false)) {
            val transfer = Transfer()
            val storage = SlowlyCountingStorage(spare = 40 * MIB, countsAtOnce)
            val failure = (download(transfer) as Outcome.Failed).failure as DownloadFailure.Storage
            assertEquals(StorageTrouble.FULL, failure.trouble)
            // Each connection may have one more piece in its hands.
            val limit = 40 * MIB + 4 * DownloadEngine.BUFFER_BYTES
            assertTrue("${storage.written} bytes written", storage.written.get() in 30 * MIB..limit)
        }
    }

    @Test fun not_even_64_connections_overrun_what_the_storage_can_spare() = runBlocking {
        val large = FakeCdn(size = 1L shl 30).apply { checksum = null }
        val storage = SlowlyCountingStorage(spare = 40 * MIB, countsAtOnce = false)
        val busy = ConcurrentHashMap.newKeySet<Thread>()
        val count = target.onWrite
        val deadline = System.nanoTime() + 20_000_000_000
        target.onWrite = {
            busy += Thread.currentThread()
            // On a busy machine a few of them could otherwise fill the storage before the others have begun.
            while (busy.size < 64 && System.nanoTime() < deadline) Thread.sleep(1)
            count(it)
        }
        val outcome = DownloadEngine.create(large.client)
            .download("https://cdn.test/large.zip", target, transfer, 1L shl 30, null) {}
        assertEquals(StorageTrouble.FULL, ((outcome as Outcome.Failed).failure as DownloadFailure.Storage).trouble)
        assertTrue("${busy.size} connections", busy.size >= 64)
        val limit = 40 * MIB + 64 * DownloadEngine.BUFFER_BYTES
        assertTrue("${storage.written} bytes written", storage.written.get() in 30 * MIB..limit)
    }

    @Test fun only_so_much_waits_in_memory_however_much_room_there_is() = runBlocking {
        // Another download on the same storage cannot know of it, and with a slow drive the wait for it gets long.
        val large = FakeCdn(size = 400 * MIB).apply { checksum = null }
        val storage = SlowlyCountingStorage(spare = 1L shl 40, countsAtOnce = false)
        val waiting = AtomicLong()
        val synced = AtomicLong()
        val count = target.onWrite
        target.onWrite = {
            count(it)
            waiting.accumulateAndGet(storage.written.get() - synced.get(), ::maxOf)
        }
        val sync = target.onSync
        target.onSync = {
            val before = storage.written.get()
            sync()
            synced.set(before)
        }
        val outcome = DownloadEngine.create(large.client)
            .download("https://cdn.test/large.zip", target, transfer, 400 * MIB, null) {}
        assertEquals(Outcome.Complete, outcome)
        assertTrue("${waiting.get() / MIB} MiB", waiting.get() < 200 * MIB)
        assertTrue("${storage.syncs} syncs", storage.syncs.get() in 3..6)
    }

    @Test fun looking_after_the_storage_costs_little() = runBlocking {
        // Enough room for the file, but not enough to believe a storage that has not counted everything yet.
        for (countsAtOnce in listOf(true, false)) {
            val storage = SlowlyCountingStorage(spare = TestFirmware.SIZE + 8 * MIB, countsAtOnce)
            assertEquals(Outcome.Complete, download(Transfer()))
            assertTrue("${storage.looks} looks", storage.looks.get() in 3..20)
            assertTrue("${storage.syncs} syncs", storage.syncs.get() in 1..8)
        }
        val large = SlowlyCountingStorage(spare = 10 * TestFirmware.SIZE, countsAtOnce = true)
        assertEquals(Outcome.Complete, download(Transfer()))
        assertEquals("only at the end", 1, large.syncs.get())
    }

    @Test fun a_file_that_has_all_its_room_already_does_not_depend_on_what_is_left() = runBlocking {
        target.allocates = true
        target.spare = { 0 }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
    }

    @Test fun a_full_storage_gets_its_room_back_before_the_document_is_closed() = runBlocking {
        // Android's own provider crashes if it finds no room at that moment, and takes the app with it.
        val sizes = ConcurrentLinkedQueue<Long>()
        target.onClose = { sizes += target.file.length() }
        target.spare = { if (transfer.written > 30 * MIB) 0 else 1L shl 30 }
        assertTrue(download() is Outcome.Failed)
        val lost = Transfer()
        target.spare = { null }
        target.onSync = { throw FileTarget.failure(StorageTrouble.FULL) }
        assertTrue(download(lost) is Outcome.Failed)
        assertEquals(listOf(0L, 0L), sizes.toList())

        // An old file that nothing has replaced yet is not touched for that.
        sizes.clear()
        target.file.writeText("old content")
        target.onResize = { if (it > 0) throw FileTarget.failure(StorageTrouble.FULL) }
        assertTrue(download(Transfer()) is Outcome.Failed)
        assertEquals("old content", target.file.readText())
    }

    @Test fun a_storage_that_blocks_for_long_is_not_called_a_silent_source() = runBlocking {
        val progress = ConcurrentLinkedQueue<DownloadProgress>()
        val blocked = AtomicBoolean()
        target.onWrite = {
            if (blocked.compareAndSet(false, true)) {
                Thread.sleep(400)
                time.advance(DownloadEngine.GIVE_UP_AFTER_MS * 2)
                Thread.sleep(400)
            } else while (transfer.written == 0L) Thread.sleep(2)
        }
        val outcome = engine.download(GATE, target, transfer, TestFirmware.SIZE, checksum) { progress.add(it) }
        assertEquals(Outcome.Complete, outcome)
        assertTrue(progress.none { it.stalled })
    }

    @Test fun a_file_that_was_deleted_during_a_pause_is_not_filled_up_from_the_middle() = runBlocking {
        interruptAfter(40 * MIB)
        // Android's own provider creates the document anew when it is opened for writing.
        assertTrue(target.file.delete())
        assertEquals(StorageTrouble.GONE, ((download() as Outcome.Failed).failure as DownloadFailure.Storage).trouble)
        assertFalse(transfer.complete)
        assertFalse("not even an empty file is left", target.file.exists())
    }

    @Test fun a_size_that_cannot_be_read_once_does_not_cost_the_progress() = runBlocking {
        interruptAfter(40 * MIB)
        // The drive goes after the first look at the document, and is back when the download goes on.
        val looks = AtomicInteger()
        target.onTouch = { if (looks.incrementAndGet() == 2) target.isMounted = false }
        assertEquals(StorageTrouble.GONE, ((download() as Outcome.Failed).failure as DownloadFailure.Storage).trouble)
        target.onTouch = {}
        target.isMounted = true
        assertEquals(Outcome.Complete, download())
        assertServedOnce()
    }

    @Test fun nothing_is_written_into_a_file_that_has_taken_the_place_of_the_own_one() = runBlocking {
        interruptAfter(40 * MIB)
        target.file.writeText("something else")
        assertEquals(StorageTrouble.GONE, ((download() as Outcome.Failed).failure as DownloadFailure.Storage).trouble)
        assertEquals("something else", target.file.readText())
    }

    @Test fun a_provider_that_cannot_set_the_size_can_be_continued_all_the_same() = runBlocking {
        target.canResize = false
        interruptAfter(40 * MIB)
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
    }

    @Test fun a_storage_that_refuses_the_size_is_asked_only_once() = runBlocking {
        val asked = AtomicInteger()
        target.onResize = {
            asked.incrementAndGet()
            Thread.sleep(50)
            throw FileTarget.failure(StorageTrouble.FULL)
        }
        assertTrue(download() is Outcome.Failed)
        assertEquals(1, asked.get())
    }

    @Test fun nothing_is_claimed_any_more_once_the_storage_has_lost_something() = runBlocking {
        val lost = AtomicBoolean()
        val claims = AtomicInteger()
        lateinit var transfer: Transfer
        transfer = Transfer(onStored = { if (transfer.storageFailure != null) claims.incrementAndGet() })
        target.spare = { if (cdn.served.get() > 30 * MIB) MIB else 1L shl 30 }
        // The storage reports an error only once, and whoever asks next is told that all is well.
        target.onSync = {
            if (lost.compareAndSet(false, true)) {
                time.advance(30_000)
                throw FileTarget.failure(StorageTrouble.OTHER)
            }
        }
        assertTrue(download(transfer) is Outcome.Failed)
        assertEquals(0, claims.get())
    }

    @Test fun only_what_was_written_before_a_sync_counts_as_stored() = runBlocking {
        val claims = ConcurrentLinkedQueue<Pair<Long, Long>>()
        val before = AtomicLong()
        lateinit var transfer: Transfer
        transfer = Transfer(onStored = { claims += transfer.stored!!.sumOf { it.written } to before.get() })
        // The other connections finish what they are writing while one waits for the storage.
        target.onWrite = { Thread.sleep(3) }
        target.onSync = {
            before.set(transfer.written)
            Thread.sleep(50)
        }
        // Half a minute passes with every tenth of the file.
        val tenths = AtomicLong()
        cdn.beforePiece = { _, _ ->
            val now = cdn.served.get() * 10 / TestFirmware.SIZE
            if (tenths.getAndUpdate { maxOf(it, now) } < now) time.advance(30_000)
        }
        assertEquals(Outcome.Complete, download(transfer))
        assertTrue("${claims.size} times", claims.size in 5..12)
        for ((claimed, written) in claims) assertTrue("$claimed of $written", claimed <= written)
        assertEquals("the end is stored as well", TestFirmware.SIZE, claims.last().first)

        target.canSync = false
        val unsure = Transfer(onStored = { error("nobody knows that") })
        assertEquals(Outcome.Complete, download(unsure))
        assertNull(unsure.stored)
    }

    @Test fun a_storage_error_that_shows_only_at_the_end_is_not_taken_for_success() = runBlocking {
        target.onSync = { if (transfer.written == TestFirmware.SIZE) throw FileTarget.failure(StorageTrouble.FULL) }
        assertTrue(download() is Outcome.Failed)
        assertFalse(transfer.complete)
        assertEquals("one pass", TestFirmware.SIZE, cdn.served.get())
    }

    @Test fun too_little_space_is_reported_before_anything_is_requested_or_touched() = runBlocking {
        target.file.writeText("old content")
        target.room = TestFirmware.SIZE - 1
        assertEquals(
            Outcome.Failed(DownloadFailure.NoSpace(needed = TestFirmware.SIZE, free = TestFirmware.SIZE - 1)), download(),
        )
        assertTrue(cdn.ranges.isEmpty())
        assertEquals("old content", target.file.readText())
        assertFalse(transfer.started)
    }

    @Test fun the_room_has_to_suffice_for_the_reserve_and_for_other_downloads_as_well() = runBlocking {
        target.reserve = 5 * MIB
        target.volume = 7
        val needed = TestFirmware.SIZE + 5 * MIB + 20 * MIB
        suspend fun downloadInto(room: Long): Outcome {
            target.room = room
            return engine.download(
                GATE, target, Transfer(), TestFirmware.SIZE, checksum,
                neededByOthers = { volume -> if (volume == 7L) 20 * MIB else 0 },
            ) {}
        }
        assertEquals(Outcome.Failed(DownloadFailure.NoSpace(needed, free = needed - 1)), downloadInto(needed - 1))
        assertEquals(Outcome.Complete, downloadInto(needed))
    }

    @Test fun the_old_content_stays_until_the_first_new_bytes_arrive() = runBlocking {
        target.file.writeText("old content")
        var announced = 0
        val transfer = Transfer(onStart = {
            announced++
            assertEquals("announced while the old content is still there", "old content", target.file.readText())
        })
        cdn.intercept = { if (it.range() == 0L..0L) null else cdn.error(it, 503) }
        assertTrue(download(transfer) is Outcome.Stalled)
        assertEquals("old content", target.file.readText())
        assertFalse(transfer.started)
        assertEquals(0, announced)

        cdn.intercept = { null }
        assertEquals(Outcome.Complete, download(transfer))
        TestFirmware.assertComplete(target.file)
        assertEquals(1, announced)
    }

    @Test fun the_file_has_its_final_size_before_the_first_data_is_written() = runBlocking {
        target.file.writeText("old content")
        val sizes = ConcurrentHashMap.newKeySet<Long>()
        target.onWrite = { sizes += target.file.length() }
        assertEquals(Outcome.Complete, download())
        assertEquals(setOf(TestFirmware.SIZE), sizes)
        TestFirmware.assertComplete(target.file)
    }

    @Test fun a_drive_that_cannot_hold_the_file_says_so_before_anything_is_written() = runBlocking {
        target.file.writeText("old content")
        target.onResize = { throw FileTarget.failure(StorageTrouble.FILE_TOO_LARGE) }
        val failure = (download() as Outcome.Failed).failure as DownloadFailure.Storage
        assertEquals(StorageTrouble.FILE_TOO_LARGE, failure.trouble)
        assertEquals(0, target.writes.get())
        assertTrue("fetched ${cdn.served}", cdn.served.get() < TestFirmware.SIZE / 2)
        assertEquals("old content", target.file.readText())
    }

    @Test fun cancelling_before_anything_was_written_leaves_the_old_content_alone() = runBlocking {
        target.file.writeText("old content")
        // Every connection delivers a little, which is still in memory when the user cancels.
        cdn.beforePiece = { position, call -> if (position % (TestFirmware.SIZE / 4) >= 64 * 1024) hang(call) }
        val job = CoroutineScope(Dispatchers.Default).launch { download() }
        withTimeout(10_000) { while (cdn.served.get() < 4 * 64 * 1024) delay(1) }
        job.cancelAndJoin()
        assertEquals("old content", target.file.readText())
        assertFalse(transfer.started)
    }

    @Test fun a_segment_is_finished_with_its_last_byte_whatever_its_response_does_then() = runBlocking {
        cdn.statesLength = false
        cdn.beforePiece = { position, call ->
            if (position == call.request().range()!!.last + 1) throw IOException("Connection reset")
        }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
        assertTrue("nothing was tried again", time.pauses.isEmpty())
    }

    @Test fun data_is_written_in_large_pieces() = runBlocking {
        assertEquals(Outcome.Complete, download())
        assertTrue("${target.writes} writes", target.writes.get() <= TestFirmware.SIZE / DownloadEngine.BUFFER_BYTES + 100)
        assertTrue(DownloadEngine.BUFFER_BYTES <= SegmentTable.SMALLEST_TAKEOVER)
    }

    @Test fun parts_of_different_files_are_never_joined_without_a_checksum() = runBlocking {
        checksum = null
        cdn.checksum = null
        val replaced = AtomicBoolean()
        cdn.tag = { if (replaced.get()) "\"second\"" else "\"first\"" }
        cdn.beforePiece = { _, _ ->
            if (cdn.served.get() > TestFirmware.SIZE / 2 && replaced.compareAndSet(false, true)) {
                throw IOException("Connection reset")
            }
        }
        assertEquals(Outcome.Failed(DownloadFailure.FileReplaced), download())
    }

    @Test fun a_single_answer_with_another_tag_costs_nothing() = runBlocking {
        checksum = null
        cdn.checksum = null
        val broken = AtomicBoolean()
        val odd = AtomicBoolean()
        cdn.beforePiece = { _, _ ->
            if (cdn.served.get() > TestFirmware.SIZE / 2 && broken.compareAndSet(false, true)) {
                throw IOException("Connection reset")
            }
        }
        // One of the servers has its own idea of the tag.
        cdn.tag = { if (broken.get() && odd.compareAndSet(false, true)) "\"other\"" else "\"first\"" }
        assertEquals(Outcome.Complete, download())
        assertTrue(odd.get())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
    }

    @Test fun another_tag_ends_nothing_while_other_connections_deliver() = runBlocking {
        checksum = null
        cdn.checksum = null
        val quarter = TestFirmware.SIZE / 4
        // The first quarter breaks off, and is then served only with another tag. The others go on for five minutes.
        val broken = AtomicBoolean()
        cdn.beforePiece = { position, _ ->
            if (position == 1 * MIB && broken.compareAndSet(false, true)) throw IOException("Connection reset")
            if (position >= quarter && position % (256 * 1024) == 0L) time.advance(1_000)
        }
        cdn.tag = {
            val isOdd = broken.get() && it.range()!!.first in 1 until quarter && cdn.served.get() < 3 * quarter
            if (isOdd) "\"other\"" else "\"first\""
        }
        val engine = DownloadEngine(cdn.client, cdn.client, Dispatchers.IO, time::nowMs, pause = { delay(1) })
        assertEquals(Outcome.Complete, download(engine = engine))
        TestFirmware.assertComplete(target.file)
    }

    @Test fun with_a_checksum_the_tags_do_not_matter() = runBlocking {
        val tags = AtomicInteger()
        cdn.tag = { "\"${tags.incrementAndGet()}\"" }
        assertEquals(Outcome.Complete, download())
    }

    @Test fun the_checksum_of_the_cdn_is_noted() = runBlocking {
        checksum = null
        assertEquals(Outcome.Complete, download())
        assertEquals(TestFirmware.md5, transfer.cdnMd5)

        val other = Transfer()
        cdn.checksum = "not an MD5"
        assertEquals(Outcome.Complete, download(other))
        assertNull(other.cdnMd5)
    }

    @Test fun a_link_that_cannot_be_renewed_for_a_while_costs_no_progress() = runBlocking {
        val brokenUntil = AtomicLong(NEVER)
        cdn.beforePiece = { _, _ ->
            if (cdn.served.get() > TestFirmware.SIZE / 2 && brokenUntil.compareAndSet(NEVER, time.nowMs() + 5_000)) {
                throw IOException("Connection reset")
            }
        }
        // The first link expires together with the gate's ability to sign new ones.
        cdn.intercept = { if (brokenUntil.get() != NEVER && it.url.encodedPath == "/1.zip") cdn.error(it, 403) else null }
        cdn.interceptGate = { if (time.nowMs() < brokenUntil.get()) throw IOException("gate is down") else null }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
    }

    @Test fun a_source_that_refuses_is_asked_only_once() = runBlocking {
        cdn.interceptGate = { cdn.gateError(it, 2306) }
        assertEquals(Outcome.Failed(DownloadFailure.BadLink(LinkProblem.AntiLeech("2306"))), download())
        assertEquals(1, cdn.requests.size)
    }

    @Test fun a_busy_source_is_asked_again_when_it_says_so() = runBlocking {
        val asked = AtomicInteger()
        cdn.interceptGate = { if (asked.incrementAndGet() == 1) cdn.error(it, 429, retryAfter = 90) else null }
        assertEquals(Outcome.Complete, download())
        assertEquals(90_000L, time.pauses.first())
    }

    @Test fun a_refusal_half_way_has_to_be_repeated_before_the_data_is_given_up() = runBlocking {
        expireFirstLinkAfter(20 * MIB)
        val refusals = AtomicInteger()
        cdn.interceptGate = {
            if (cdn.links.get() == 1 && refusals.incrementAndGet() == 1) cdn.gateError(it, 2404) else null
        }
        assertEquals("one odd answer costs nothing", Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)

        cdn.links.set(0)
        cdn.served.set(0)
        refusals.set(0)
        cdn.interceptGate = {
            if (cdn.links.get() == 1) {
                refusals.incrementAndGet()
                cdn.gateError(it, 2404)
            } else null
        }
        val begin = time.nowMs()
        assertEquals(Outcome.Failed(DownloadFailure.BadLink(LinkProblem.PackageGone)), download(Transfer()))
        assertTrue("given up after ${time.nowMs() - begin} ms", time.nowMs() - begin >= 2 * 60_000)
        assertTrue("${refusals.get()} questions", refusals.get() in 4..9)
    }

    @Test fun a_source_that_refuses_when_a_pass_begins_does_not_cost_what_is_on_disk() = runBlocking {
        val first = CoroutineScope(Dispatchers.Default).launch { download() }
        withTimeout(10_000) { while (transfer.written < 20 * MIB) delay(1) }
        first.cancelAndJoin()

        // The source is being restarted, and answers nonsense for half a minute.
        val until = time.nowMs() + 30_000
        cdn.interceptGate = { if (time.nowMs() < until) cdn.gateError(it, 2404) else null }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
    }

    @Test fun an_odd_answer_counts_as_the_first_one_also_after_other_trouble() = runBlocking {
        expireFirstLinkAfter(20 * MIB)
        val answers = ConcurrentLinkedQueue(listOf("timeout", "odd", "timeout"))
        cdn.interceptGate = { request ->
            when (if (cdn.links.get() == 1) answers.poll() else null) {
                "timeout" -> throw IOException("timeout")
                "odd" -> cdn.gateError(request, 2404)
                else -> null
            }
        }
        assertEquals(Outcome.Complete, download())
        assertTrue(answers.isEmpty())
    }

    @Test fun a_refusal_does_not_stop_connections_that_still_deliver() = runBlocking {
        val quarter = TestFirmware.SIZE / 4
        val refusals = AtomicInteger()
        // One connection breaks and finds its link expired. The others go on, slowly.
        cdn.beforePiece = { position, _ ->
            if (position == 8 * 1024L && cdn.links.get() == 1) throw IOException("Connection reset")
            if (position >= quarter && position % (256 * 1024) == 0L) Thread.sleep(3)
        }
        cdn.intercept = { if (it.range()!!.first in 1 until quarter && it.url.encodedPath == "/1.zip") cdn.error(it, 403) else null }
        // The gate says no, more than once, and changes its mind.
        cdn.interceptGate = {
            if (cdn.links.get() == 1 && refusals.incrementAndGet() <= 5) cdn.gateError(it, 2404) else null
        }
        assertEquals(Outcome.Complete, download(engine = engineInFastMotion(1_000)))
        assertEquals(6, refusals.get())
        assertServedOnce()
    }

    @Test fun work_taken_over_goes_back_when_the_new_connection_gets_nowhere() = runBlocking {
        val quarter = TestFirmware.SIZE / 4
        // The links have expired, and there will be no new ones. Everything missing is on its way in running responses.
        cdn.intercept = {
            val start = it.range()!!.first
            if (start != 0L && start % quarter != 0L) cdn.error(it, 403) else null
        }
        cdn.interceptGate = { if (cdn.links.get() > 0) cdn.gateError(it, 2404) else null }
        // The first connection pauses, until the others have asked for parts of its work, and got nowhere.
        fun refused() = cdn.ranges.count { it.first % quarter != 0L }
        cdn.beforePiece = { position, _ ->
            if (position == 1 * MIB) {
                while (refused() < 3) Thread.sleep(2)
                Thread.sleep(100)
            }
        }
        assertEquals(Outcome.Complete, download(engine = engineInFastMotion(100)))
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
    }

    @Test fun a_server_that_ignores_a_range_once_does_not_cost_what_ranges_have_brought() = runBlocking {
        val first = CoroutineScope(Dispatchers.Default).launch { download() }
        withTimeout(10_000) { while (transfer.written < 30 * MIB) delay(1) }
        first.cancelAndJoin()
        assertTrue(transfer.written < TestFirmware.SIZE)

        val probes = AtomicInteger()
        cdn.intercept = {
            cdn.supportsRanges = it.range() != 0L..0L || probes.incrementAndGet() > 3
            null
        }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertServedOnce()
    }

    @Test fun a_single_odd_probe_does_not_condemn_the_package_to_one_connection() = runBlocking {
        val probes = AtomicInteger()
        cdn.intercept = {
            cdn.supportsRanges = it.range() != 0L..0L || probes.incrementAndGet() > 1
            null
        }
        assertEquals(Outcome.Complete, download())
        assertTrue(cdn.ranges.size >= 4)
    }

    @Test fun a_large_package_is_fetched_over_64_connections_at_once() = runBlocking {
        val large = FakeCdn(size = 2L shl 30).apply { checksum = null }
        val reading = ConcurrentHashMap.newKeySet<Call>()
        large.beforePiece = { _, call ->
            reading += call
            hang(call)
        }
        // With the threads and connections of the app.
        val engine = DownloadEngine.create(large.client)
        val jobs = List(3) { i ->
            val target = FileTarget(temporary.newFile("large-$i.zip"))
            CoroutineScope(Dispatchers.Default).launch {
                engine.download("https://cdn.test/$i.zip", target, Transfer(), 2L shl 30, null) {}
            }
        }
        withTimeout(20_000) { while (reading.size < 3 * 64) delay(5) }
        jobs.forEach { it.cancelAndJoin() }
    }

    @Test fun idle_connections_take_over_the_work_of_a_silent_one() = runBlocking {
        val silent = AtomicReference<Call>()
        cdn.beforePiece = { position, call ->
            // One connection stops after its first piece.
            if (position == 8 * 1024L) silent.compareAndSet(null, call)
            if (call === silent.get()) hang(call)
        }
        val job = async(Dispatchers.Default) { download() }
        withTimeout(20_000) { while (transfer.written < TestFirmware.SIZE - 2 * SegmentTable.SMALLEST_TAKEOVER) delay(5) }
        assertTrue("the silent one is still at it", job.isActive)
        silent.get().cancel()
        assertEquals(Outcome.Complete, job.await())
        TestFirmware.assertComplete(target.file)
    }

    @Test fun cancelling_ends_blocked_connections_at_once() = runBlocking {
        cdn.beforePiece = { position, call -> if (position % (TestFirmware.SIZE / 4) >= MIB) hang(call) }
        val job = CoroutineScope(Dispatchers.Default).launch { download() }
        withTimeout(10_000) { while (cdn.served.get() < 4 * MIB) delay(5) }
        withTimeout(2_000) { job.cancelAndJoin() }
        assertTrue("what had arrived was kept", transfer.written >= 4 * MIB - 4 * DownloadEngine.BUFFER_BYTES)
    }

    @Test fun blocked_connections_are_closed_although_the_engine_had_no_time_to_prepare_for_it() = runBlocking {
        cdn.beforePiece = { _, call -> hang(call) }
        // Everything that is not a connection has to wait, as on a busy phone.
        val isBusy = AtomicBoolean(true)
        repeat(Runtime.getRuntime().availableProcessors() + 2) {
            launch(Dispatchers.Default) { while (isActive && isBusy.get()) Thread.sleep(1) }
        }
        val job = CoroutineScope(Dispatchers.IO).launch { download() }
        withTimeout(10_000) { while (cdn.ranges.size < 4) delay(5) }
        delay(100)
        job.cancel()
        isBusy.set(false)
        withTimeout(5_000) { job.join() }
    }

    @Test fun a_connection_that_begins_while_the_others_are_being_closed_is_closed_as_well() = runBlocking {
        // The first worker waits for a busy server, and the others hang in their connections.
        cdn.intercept = {
            if (it.range()!!.first == 0L && it.range() != 0L..0L) cdn.error(it, 429, retryAfter = 60) else null
        }
        cdn.beforePiece = { _, call -> hang(call) }
        val job = CoroutineScope(Dispatchers.Default).launch { download(engine = engineThatEndsSlowly()) }
        withTimeout(10_000) { while (cdn.ranges.size < 4) delay(5) }
        delay(100)
        withTimeout(5_000) { job.cancelAndJoin() }
    }

    @Test fun the_old_content_survives_a_cancel_that_ends_the_connections_first() = runBlocking {
        target.file.writeText("old content")
        cdn.intercept = {
            if (it.range()!!.first == 0L && it.range() != 0L..0L) cdn.error(it, 429, retryAfter = 60) else null
        }
        // All others have received a little, which is still in memory.
        cdn.beforePiece = { position, call -> if (position % (TestFirmware.SIZE / 4) >= 64 * 1024) hang(call) }
        val job = CoroutineScope(Dispatchers.Default).launch { download(engine = engineThatEndsSlowly()) }
        withTimeout(10_000) { while (cdn.served.get() < 3 * 64 * 1024) delay(5) }
        delay(100)
        withTimeout(5_000) { job.cancelAndJoin() }
        assertFalse(transfer.started)
        assertEquals("old content".length.toLong(), target.file.length())
    }

    @Test fun a_fatal_error_does_not_wait_for_blocked_connections() = runBlocking {
        val fail = AtomicBoolean()
        cdn.beforePiece = { position, call -> if (position >= TestFirmware.SIZE / 4) hang(call) else if (position > 5 * MIB) fail.set(true) }
        target.onWrite = { if (fail.get()) throw FileTarget.failure(StorageTrouble.FULL) }
        val outcome = withTimeout(5_000) { download() }
        assertTrue(outcome is Outcome.Failed)
    }

    @Test fun a_server_without_ranges_starts_over_after_a_break() = runBlocking {
        cdn.supportsRanges = false
        target.file.writeBytes(ByteArray(1_000))
        val broken = AtomicBoolean()
        cdn.beforePiece = { position, _ ->
            if (position > 60 * MIB && broken.compareAndSet(false, true)) throw IOException("Connection reset")
        }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)
        assertTrue(cdn.served.get() > TestFirmware.SIZE + 59 * MIB)
    }

    @Test fun starting_over_counts_as_progress_but_not_for_ever() = runBlocking {
        cdn.supportsRanges = false
        val broken = AtomicBoolean()
        cdn.beforePiece = { position, _ ->
            if (position == 90 * MIB && broken.compareAndSet(false, true)) throw IOException("Connection reset")
            // The second attempt takes its time, and more of it than the limit before it gets as far as the first one.
            if (broken.get() && position in 1..80 * MIB && position % MIB == 0L) {
                Thread.sleep(5)
                time.advance(30_000)
            }
        }
        assertEquals(Outcome.Complete, download())
        TestFirmware.assertComplete(target.file)

        cdn.requests.clear()
        cdn.beforePiece = { position, _ -> if (position == 90 * MIB) throw IOException("Connection reset") }
        assertTrue((download(Transfer()) as Outcome.Failed).failure is DownloadFailure.Unexpected)
        assertTrue("${cdn.requests.size} requests", cdn.requests.size < 10)

        // Attempts that cost nothing do not count.
        val refusals = AtomicInteger()
        cdn.beforePiece = { _, _ -> }
        cdn.intercept = { if (it.range() == null && refusals.incrementAndGet() <= 8) cdn.error(it, 503) else null }
        assertEquals(Outcome.Complete, download(Transfer()))
    }

    @Test fun hashing_reads_the_document_from_start_to_end() = runBlocking {
        download()
        val progress = mutableListOf<Long>()
        assertEquals(TestFirmware.md5, engine.md5(target, progress::add))
    }

    /** One pass that is stopped on the way. */
    private suspend fun interruptAfter(bytes: Long) {
        val pass = CoroutineScope(Dispatchers.Default).launch { download() }
        withTimeout(10_000) { while (transfer.written < bytes) delay(1) }
        pass.cancelAndJoin()
        assertTrue(transfer.written < TestFirmware.SIZE)
    }

    /** Counts what was written to [target] at once, or only when it is synced. */
    private inner class SlowlyCountingStorage(private val spare: Long, countsAtOnce: Boolean) {
        val written = AtomicLong()
        private val counted = AtomicLong()
        val looks = AtomicInteger()
        val syncs = AtomicInteger()

        init {
            target.onWrite = {
                written.addAndGet(DownloadEngine.BUFFER_BYTES.toLong())
                if (countsAtOnce) counted.set(written.get())
            }
            target.onSync = {
                syncs.incrementAndGet()
                counted.set(written.get())
            }
            target.spare = {
                looks.incrementAndGet()
                spare - counted.get()
            }
        }
    }

    private suspend fun download(transfer: Transfer = this.transfer, engine: DownloadEngine = this.engine): Outcome =
        engine.download(GATE, target, transfer, TestFirmware.SIZE, checksum) {}

    /** For tests in which waiting and receiving have to keep their proportions. */
    private fun engineInFastMotion(factor: Int) = DownloadEngine(
        cdn.client, cdn.client, Dispatchers.IO,
        nowMs = { System.nanoTime() / 1_000_000 * factor },
        pause = { delay(it / factor) },
    )

    /**
     * Word of the end reaches a worker that waits for a busy server, and takes a while to get to the
     * next one. In the meantime all connections are closed.
     */
    private fun engineThatEndsSlowly(): DownloadEngine {
        val slow = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (context[Job]?.isCancelled == true) Thread.sleep(200)
                Dispatchers.IO.dispatch(context, block)
            }
        }
        return DownloadEngine(cdn.client, cdn.client, slow, pause = { if (it >= 60_000) awaitCancellation() else delay(1) })
    }

    /** From then on the first link is refused, and the connections that use it break. */
    private fun expireFirstLinkAfter(bytes: Long) {
        fun isExpired() = cdn.served.get() > bytes && cdn.links.get() == 1
        cdn.intercept = { if (cdn.served.get() > bytes && it.url.encodedPath == "/1.zip") cdn.error(it, 403) else null }
        cdn.beforePiece = { _, _ -> if (isExpired()) throw IOException("Connection reset") }
    }

    /** Nothing was fetched twice, apart from the few bytes that were on their way when a connection broke. */
    private fun assertServedOnce() {
        val extra = cdn.served.get() - TestFirmware.SIZE
        assertTrue("served $extra bytes more than the file has", extra in 0..MIB)
    }

    private companion object {
        const val MIB = 1L shl 20
        const val NEVER = -1L
    }
}
