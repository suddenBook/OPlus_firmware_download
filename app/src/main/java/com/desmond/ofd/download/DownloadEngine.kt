package com.desmond.ofd.download

import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.FirmwareUrlProbeResult
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.firmware.isTransient
import com.desmond.ofd.firmware.technicalDetail
import com.desmond.ofd.http.FIRMWARE_ID_HEADER
import com.desmond.ofd.http.FIRMWARE_ID_VALUE
import com.desmond.ofd.http.FIRMWARE_USER_AGENT
import com.desmond.ofd.http.RequestTrouble
import com.desmond.ofd.http.await
import com.desmond.ofd.http.isTransient
import com.desmond.ofd.http.parseContentRange
import com.desmond.ofd.http.technicalDetail
import com.desmond.ofd.http.toTrouble
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** What a download has achieved so far. It outlives the passes of the engine, and each pass continues from it. */
internal class Transfer(
    /** The document holds a whole copy of the file, which this one overwrites in place. */
    val replacesCopy: Boolean = false,
    /** Called once, right before the old content of the document is removed. */
    val onStart: () -> Unit = {},
    /** Called whenever there is more in [stored]. */
    val onStored: () -> Unit = {},
) {
    /** The document holds data of this download. What it held before is gone. */
    @Volatile var started = replacesCopy
    /** The storage on which room for the file was found, see [TargetWriter.volume]. Null before that. */
    @Volatile var volume: Long? = null
    /** The document takes up all its room already, so its data takes nothing more from the storage. */
    @Volatile var hasRoom = replacesCopy
    @Volatile var segments: SegmentTable? = null
    /** What not even a sudden end of the app or of the phone can take away. */
    @Volatile var stored: List<SegmentTable.Part>? = null
    /** The size of the document after the last pass. If it has another one later, it is not the same file any more. */
    @Volatile var sizeLeft: Long? = null
    /** Parts of the file were fetched on their own, so the server can do that. */
    @Volatile var usesRanges = false
    /** Every byte has reached the storage. */
    @Volatile var complete = false
    /** The user wants the file no more, so its data need not reach the storage. */
    @Volatile var isUnwanted = false
    /** What the storage has reported. That is final, because it may also have lost data that it had accepted before. */
    @Volatile var storageFailure: DownloadFailure? = null
    val isStorageFull get() = (storageFailure as? DownloadFailure.Storage)?.trouble == StorageTrouble.FULL
    /** The checksum the CDN names for the file. */
    @Volatile var cdnMd5: String? = null
    @Volatile var etag: String? = null
    val written: Long get() = segments?.written ?: 0L
    /** What the file will still take from the storage. */
    val claim: Long get() = if (hasRoom || isUnwanted) 0L else (segments?.totalSize ?: 0L) - written
}

data class DownloadProgress(
    val bytes: Long,
    val totalBytes: Long,
    val bytesPerSecond: Long = 0,
    /** Nothing has arrived for a while, although there is a network. */
    val stalled: Boolean = false,
)

/**
 * Downloads a firmware package into a document over many parallel range requests.
 *
 * One call of [download] is one pass over the ranges that are still missing:
 *
 *  1. Get a link from the source and verify it with a one-byte request.
 *  2. Check the free space while the document is still untouched. Later on, stop before the storage is full.
 *  3. Let up to [MAX_CONNECTIONS] workers fetch the segments. They share one file descriptor and
 *     use positional writes, because some providers behave poorly when the same document is opened
 *     for writing many times.
 *  4. Wait until everything has reached the storage. A pass that is interrupted does the same.
 *
 * Broken connections, busy servers and expired links are dealt with inside the pass. Each worker
 * waits and tries again on its own, and none of them stops the others. The pass ends early when the
 * file cannot be completed, when nothing has arrived for a long time, or when its coroutine is
 * cancelled. The [Transfer] keeps what was achieved in every case.
 */
internal class DownloadEngine(
    private val httpClient: OkHttpClient,
    /** For the short requests that lead to a link. They should fail much sooner than a slow body. */
    linkClient: OkHttpClient,
    private val workerDispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val linkProbe = FirmwareUrlProbe(linkClient)

    suspend fun download(
        sourceUrl: String,
        target: DownloadTarget,
        transfer: Transfer,
        expectedSize: Long,
        expectedMd5: String?,
        /** What other downloads will still take from the storage with this [TargetWriter.volume]. */
        neededByOthers: (volume: Long) -> Long = { 0 },
        /** How long to wait for a new byte. Asked again and again, because it may depend on the network. */
        giveUpAfterMs: () -> Long = { GIVE_UP_AFTER_MS },
        onProgress: (DownloadProgress) -> Unit,
    ): Outcome = try {
        coroutineScope {
            val pass = Pass(sourceUrl, target, transfer, expectedSize, expectedMd5, neededByOthers)
            val watch = launch(Dispatchers.Default) { pass.watch(giveUpAfterMs, onProgress) }
            pass.run()
            watch.cancel()
        }
        onProgress(DownloadProgress(transfer.written, transfer.written))
        Outcome.Complete
    } catch (e: DownloadFailedException) {
        Outcome.Failed(e.failure)
    } catch (e: StalledException) {
        Outcome.Stalled(e.lastError?.describe() ?: "no answer")
    }

    /** Not for the main thread, because closing a TLS connection sends a farewell. */
    fun closeIdleConnections() = httpClient.connectionPool.evictAll()

    /** The MD5 of the document in lower-case hex. Throws an [IOException] when it cannot be read to its end. */
    suspend fun md5(target: DownloadTarget, onProgress: (Long) -> Unit): String = withContext(workerDispatcher) {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(BUFFER_BYTES)
        var done = 0L
        var reportAt = nowMs()
        target.openForReading().use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                done += count
                if (nowMs() >= reportAt) {
                    onProgress(done)
                    reportAt = nowMs() + TICK_MS
                }
            }
        }
        digest.digest().toHexString()
    }

    private inner class Pass(
        sourceUrl: String,
        private val target: DownloadTarget,
        private val transfer: Transfer,
        private val expectedSize: Long,
        private val expectedMd5: String?,
        private val neededByOthers: (volume: Long) -> Long,
    ) {
        private val urls = UrlHolder(sourceUrl, ::waitForSource, nowMs, ::verify)
        private val calls: MutableSet<Call> = ConcurrentHashMap.newKeySet()
        /** The pass is ending, and its connections are being closed. */
        @Volatile private var isClosing = false
        /** Workers that are busy with the storage at this moment. */
        private val writing = AtomicInteger()
        @Volatile private lateinit var link: FirmwareUrlProbeResult.Success
        @Volatile private var lastError: IOException? = null
        /** When the source began to refuse, and how much was on disk then. */
        private var refusedSince = 0L
        private var refusedAt = NOT_REFUSED
        private var linksWithoutRanges = 0
        /** When the server began to answer with another tag, and how much was on disk then. Guarded by [transfer]. */
        private var otherTagSince = 0L
        private var otherTagAt = NOT_REFUSED
        /** How much may be written before the next look at the storage. Guarded by this pass, as the next two. */
        private var allowance = 0L
        /** Written since the last sync, so the storage may not have counted it yet. */
        private var unsynced = 0L
        private var storedAt = nowMs()

        suspend fun run() {
            urls.refresh(seenGeneration = 0)
            val ranged = link.acceptsRanges
            val table = transfer.segments?.takeIf { ranged }
                ?: SegmentTable(link.totalSize, if (ranged) connectionsFor(link.totalSize) else 1)
            transfer.segments = table
            transfer.usesRanges = ranged
            withContext(workerDispatcher) {
                if (transfer.started) requireSameDocument()
                try {
                    target.openForWriting().use { file ->
                        if (!transfer.started) requireRoom(file, table.totalSize)
                        try {
                            fetchAll(table, file, ranged)
                            store(table, file)
                        } catch (e: CancellationException) {
                            // Some phones accept data they have no room for, and admit it only here, and only once.
                            if (transfer.started && !transfer.isUnwanted) store(table, file)
                            throw e
                        } finally {
                            if (transfer.isStorageFull) giveBackRoom(file)
                        }
                        transfer.complete = true
                    }
                } finally {
                    if (transfer.started) transfer.sizeLeft = target.size() ?: transfer.sizeLeft
                }
            }
        }

        /**
         * Nobody has the document open during a pause. If it was deleted in that time, Android's own provider creates it
         * anew when it is opened for writing. Then everything that was fetched before would be missing in it.
         */
        private fun requireSameDocument() {
            val size = target.size()
            if (size != null && size == transfer.sizeLeft) return
            throw DownloadFailedException(DownloadFailure.Storage(StorageTrouble.GONE, "size $size, was ${transfer.sizeLeft}"))
        }

        /** Waits until the data has reached the storage, and notes what can no longer be lost. */
        @Synchronized
        private fun store(table: SegmentTable, file: TargetWriter) = whileWriting {
            // Other connections may be writing at this moment, and nobody knows whether that gets there as well.
            val parts = table.parts()
            val isCertain = file.sync()
            unsynced = 0
            storedAt = nowMs()
            // The storage reports a loss only once. Whoever asks after that is told that all is well.
            if (isCertain && transfer.storageFailure == null) {
                transfer.stored = parts
                transfer.onStored()
            }
        }

        /** Reports the progress, and ends a pass that has stopped making any. */
        suspend fun watch(giveUpAfterMs: () -> Long, onProgress: (DownloadProgress) -> Unit) {
            val samples = ArrayDeque<Pair<Long, Long>>()
            var last = transfer.written
            var changedAt = nowMs()
            while (true) {
                delay(TICK_MS)
                val now = nowMs()
                val written = transfer.written
                // A slow storage is not the source's fault. Some drives need minutes for a single write.
                if (written != last || writing.get() > 0) {
                    last = written
                    changedAt = now
                }
                if (now - changedAt >= giveUpAfterMs()) throw StalledException(lastError)
                samples.addLast(now to written)
                if (samples.size > SPEED_SAMPLES) samples.removeFirst()
                val (since, before) = samples.first()
                onProgress(
                    DownloadProgress(
                        bytes = written,
                        totalBytes = transfer.segments?.totalSize ?: expectedSize,
                        bytesPerSecond = ((written - before) * 1000 / (now - since).coerceAtLeast(1)).coerceAtLeast(0),
                        stalled = now - changedAt >= STALLED_AFTER_MS,
                    ),
                )
            }
        }

        /** One download at a time, because the next one has to know what this one is going to take. */
        private fun requireRoom(file: TargetWriter, size: Long) = synchronized(this@DownloadEngine) {
            val volume = file.volume
            val wanted = size + (volume?.let(neededByOthers) ?: 0L)
            val needed = wanted + file.reserve
            val room = file.room(wanted)
            if (room != null && room < needed) throw DownloadFailedException(DownloadFailure.NoSpace(needed, free = room))
            transfer.volume = volume
        }

        /**
         * Every piece passes here before it is written, so that all connections together cannot overrun the last look at
         * the storage. Ends the download while there is still something left for others.
         */
        @Synchronized
        private fun admit(count: Int, table: SegmentTable, file: TargetWriter) {
            allowance -= count
            // The app can be killed at any time. Then the next run of it goes on from what was stored last.
            val isDue = nowMs() - storedAt >= STORE_EVERY_MS
            if (allowance < 0 || isDue) {
                // Android keeps data in memory for up to half a minute, and counts it only when it reaches the storage.
                // Another download there cannot know of it, and a slow drive needs long for it, so it must not be too much.
                if (isDue || unsynced > MOST_UNSYNCED_BYTES || spare(file) < unsynced + count) store(table, file)
                allowance = minOf(spare(file) - unsynced - count, LOOK_EVERY_BYTES)
                if (allowance < 0) {
                    throw DownloadFailedException(DownloadFailure.Storage(StorageTrouble.FULL, "only the reserve is left"))
                }
            }
            unsynced += count
        }

        /** How much the storage can still take, or more than anybody needs where that does not matter. */
        private fun spare(file: TargetWriter): Long = file.spare().takeUnless { transfer.hasRoom } ?: Long.MAX_VALUE

        /**
         * Android's own provider needs some room at the moment the document is closed. If other apps have taken all there
         * was, it would crash and take this app with it. The document is of no use any more in any case.
         */
        private fun giveBackRoom(file: TargetWriter) {
            try {
                if (transfer.started) file.resize(0)
            } catch (_: DownloadFailedException) {
                // The first failure is the one that counts.
            }
        }

        private suspend fun fetchAll(table: SegmentTable, file: TargetWriter, ranged: Boolean) = coroutineScope {
            // A worker that is blocked in a read does not notice that it was cancelled, until its socket is closed.
            // Undispatched, because a coroutine that is cancelled before it has begun would close nothing.
            launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    isClosing = true
                    calls.forEach(Call::cancel)
                }
            }
            val complete = Job()
            repeat(if (ranged) connectionsFor(table.totalSize) else 1) {
                launch {
                    work(table, file, ranged)
                    if (table.isComplete) complete.complete()
                }
            }
            complete.join()
            // A worker that a server has told to wait may still be waiting, for nothing.
            coroutineContext.cancelChildren()
        }

        private suspend fun work(table: SegmentTable, file: TargetWriter, ranged: Boolean) {
            val buffer = ByteArray(BUFFER_BYTES)
            var failures = 0
            var restarts = 0
            while (true) {
                val segment = table.claim() ?: return
                val (url, generation) = urls.current()
                val error = try {
                    if (!ranged && table.written > 0) {
                        // Each of these costs everything so far, so there cannot be many.
                        if (++restarts > MAX_RESTARTS) throw DownloadFailedException(NO_RANGES)
                        table.restart()
                    }
                    fetch(url, segment, ranged) { body ->
                        copy(body, segment, buffer) { count ->
                            whileWriting { write(file, table, segment, buffer, count) }
                            failures = 0
                        }
                    }
                    null
                } catch (e: IOException) {
                    e
                } finally {
                    table.release(segment)
                }
                currentCoroutineContext().ensureActive()
                if (error == null) continue
                failures++
                if (error is HttpException && !error.trouble.isTransient) {
                    urls.refresh(generation)
                    // Links expire all the time. Only a new link that is refused as well calls for patience.
                    if (failures == 1) continue
                }
                waitAfter(error, failures)
            }
        }

        private suspend fun fetch(
            url: String,
            segment: SegmentTable.Segment,
            ranged: Boolean,
            consume: suspend (InputStream) -> Unit,
        ) {
            val start = segment.position
            val end = segment.end
            val request = Request.Builder()
                .url(url)
                .header("Accept-Encoding", "identity")
                .header(FIRMWARE_ID_HEADER, FIRMWARE_ID_VALUE)
                .header("User-Agent", FIRMWARE_USER_AGENT)
                .header("Accept", "*/*")
            if (ranged) request.header("Range", "bytes=$start-$end")
            val call = httpClient.newCall(request.build())
            calls += call
            // Its worker may not have been told of the end yet, and then nobody else closes this one.
            if (isClosing) call.cancel()
            try {
                call.await().use { response ->
                    if (response.code != if (ranged) 206 else 200) throw HttpException(response.toTrouble())
                    if (ranged) requireRange(response, start, end)
                    val length = response.body.contentLength()
                    if (length != -1L && length != end - start + 1) {
                        throw IOException("Response has $length bytes instead of ${end - start + 1}")
                    }
                    requireSameFile(response)
                    consume(response.body.byteStream())
                }
            } finally {
                calls -= call
            }
        }

        private fun requireRange(response: Response, start: Long, end: Long) {
            val header = response.header("Content-Range")
            val range = parseContentRange(header)
            if (range?.start != start || range.end != end || range.totalSize != link.totalSize) {
                throw IOException("Content-Range is $header for bytes $start-$end of ${link.totalSize}")
            }
        }

        /**
         * Without a checksum nothing would show that the parts of the file belong to different
         * versions, so then they must at least carry the same tag as the first one. Some server may have
         * its own idea of the tag, so another one matters only when nothing else arrives any more.
         */
        private fun requireSameFile(response: Response) {
            if (expectedMd5 != null || transfer.cdnMd5 != null) return
            val tag = response.header("ETag") ?: return
            synchronized(transfer) {
                val first = transfer.etag ?: tag.also { transfer.etag = it }
                if (tag == first) return
                val written = transfer.written
                if (written != otherTagAt) {
                    otherTagAt = written
                    otherTagSince = nowMs()
                } else if (nowMs() - otherTagSince >= REFUSAL_HOLDS_MS) {
                    throw DownloadFailedException(DownloadFailure.FileReplaced)
                }
            }
            throw IOException("Another ETag")
        }

        private fun write(
            file: TargetWriter,
            table: SegmentTable,
            segment: SegmentTable.Segment,
            buffer: ByteArray,
            count: Int,
        ) {
            start(file, table.totalSize)
            admit(count, table, file)
            file.write(buffer, count, segment.position)
            table.advance(segment, count)
        }

        /** Nobody hears the exception of a pass that is being stopped, so [transfer] remembers a failure as well. */
        private inline fun whileWriting(block: () -> Unit) {
            writing.incrementAndGet()
            try {
                block()
            } catch (e: DownloadFailedException) {
                // The first one is the cause of all others.
                if (transfer.storageFailure == null) transfer.storageFailure = e.failure
                throw e
            } finally {
                writing.decrementAndGet()
            }
        }

        /**
         * Hands the body to [write] in large pieces, but holds nothing back for long. Whatever has
         * arrived when the connection breaks is written as well.
         */
        private suspend fun copy(
            body: InputStream,
            segment: SegmentTable.Segment,
            buffer: ByteArray,
            write: (Int) -> Unit,
        ) {
            var held = 0
            var writeAt = nowMs() + HOLD_AT_MOST_MS
            fun flush() {
                val count = held
                held = 0
                if (count > 0) write(count)
                writeAt = nowMs() + HOLD_AT_MOST_MS
            }
            try {
                while (segment.missing > held) {
                    currentCoroutineContext().ensureActive()
                    val wanted = minOf(segment.missing - held, buffer.size.toLong() - held).toInt()
                    val count = body.read(buffer, held, wanted)
                    if (count < 0) throw IOException("Connection closed ${segment.missing - held} bytes too early")
                    held += count
                    if (held == buffer.size || nowMs() >= writeAt) flush()
                }
            } finally {
                // A cancelled download that has not written anything yet must not begin with it now. The connections
                // may have been closed before their workers were told why.
                if (transfer.started || !isClosing && currentCoroutineContext().isActive) flush()
            }
        }

        /** Gives up the old content, but not before there is something to take its place. */
        private fun start(file: TargetWriter, size: Long) {
            if (transfer.started) return
            synchronized(transfer) {
                if (transfer.started) return
                // If the storage has refused, nobody has to ask it again, because that can take long.
                transfer.storageFailure?.let { throw DownloadFailedException(it) }
                transfer.onStart()
                whileWriting { transfer.hasRoom = file.resize(size) }
                transfer.started = true
            }
        }

        /** Follows a link to the file and checks that it is the right one. */
        private suspend fun verify(url: String): String {
            val size = transfer.segments?.totalSize ?: expectedSize
            val md5 = expectedMd5 ?: transfer.cdnMd5
            when (val result = linkProbe.probe(url, size, expectedMd5 = md5, retryTransient = false)) {
                is FirmwareUrlProbeResult.Failure -> throw LinkException(result.problem)
                is FirmwareUrlProbeResult.Success -> {
                    // A server may ignore a range now and then. Believing it at once would mean to start over, and
                    // to fetch the whole package over a single connection.
                    if (!result.acceptsRanges && (transfer.usesRanges || ++linksWithoutRanges < 2)) {
                        throw IOException("Range ignored")
                    }
                    link = result
                    refusedAt = NOT_REFUSED
                    if (transfer.cdnMd5 == null) transfer.cdnMd5 = result.md5
                    return result.resolvedUrl
                }
            }
        }

        /** Decides after a failed attempt to get a link whether to try again, and waits until then. */
        private suspend fun waitForSource(error: IOException, failures: Int) {
            val failure = error.finalFailure() ?: return waitAfter(error, failures)
            // What is on disk is worth some patience: a source that is being restarted gives odd answers. And as long
            // as other connections deliver, nothing is lost by asking again.
            val written = transfer.written
            if (written == 0L) throw DownloadFailedException(failure, error)
            if (written != refusedAt) {
                refusedAt = written
                refusedSince = nowMs()
            } else if (nowMs() - refusedSince >= REFUSAL_HOLDS_MS) throw DownloadFailedException(failure, error)
            lastError = error
            pause((FIRST_CONFIRM_MS shl (failures - 1).coerceAtMost(4)).coerceAtMost(LONGEST_CONFIRM_MS))
        }

        private suspend fun waitAfter(error: IOException, failures: Int) {
            lastError = error
            val longest = (FIRST_PAUSE_MS shl (failures - 1).coerceAtMost(10)).coerceAtMost(LONGEST_PAUSE_MS)
            // The random part keeps the workers from coming back all at once.
            pause(maxOf(Random.nextLong(longest / 2, longest + 1), error.retryAfterMs()))
        }
    }

    sealed interface Outcome {
        /** Every byte is on the storage. */
        data object Complete : Outcome

        /** Nothing has arrived for as long as the caller wanted to wait. */
        data class Stalled(val detail: String) : Outcome
        data class Failed(val failure: DownloadFailure) : Outcome
    }

    companion object {
        /**
         * Connections for a large package. The CDN limits the speed of each connection, so the
         * download gets faster with their number.
         */
        const val MAX_CONNECTIONS = 64
        const val GIVE_UP_AFTER_MS = 10 * 60_000L

        /** Requests that wait for an answer at the same time. Those that receive data do not count. */
        private const val MAX_CONCURRENT_CALLS = MAX_CONNECTIONS * 2

        /** Must not exceed [SegmentTable.SMALLEST_TAKEOVER]. */
        const val BUFFER_BYTES = 256 * 1024
        private const val HOLD_AT_MOST_MS = 1_000L
        private const val TICK_MS = 250L
        private const val SPEED_SAMPLES = 12
        private const val STALLED_AFTER_MS = 10_000L
        private const val FIRST_PAUSE_MS = 500L
        private const val LONGEST_PAUSE_MS = 30_000L
        private const val FIRST_CONFIRM_MS = 5_000L
        private const val LONGEST_CONFIRM_MS = 60_000L
        private const val REFUSAL_HOLDS_MS = 2 * 60_000L
        private const val NOT_REFUSED = -1L
        private const val MAX_RESTARTS = 2
        private val NO_RANGES = DownloadFailure.Unexpected("no ranges, and every connection broke before the end")
        private const val LOOK_EVERY_BYTES = 16L shl 20
        private const val MOST_UNSYNCED_BYTES = 128L shl 20
        private const val STORE_EVERY_MS = 30_000L

        /** An engine with threads and connections of its own, so that it cannot starve the rest of the app. */
        fun create(base: OkHttpClient = OkHttpClient()): DownloadEngine {
            val client = base.newBuilder()
                .dispatcher(
                    Dispatcher().apply {
                        maxRequests = MAX_CONCURRENT_CALLS
                        maxRequestsPerHost = MAX_CONCURRENT_CALLS
                    },
                )
                // Force HTTP/1.1: under HTTP/2, all chunk requests multiplex over one TCP connection,
                // sharing one congestion window. HTTP/1.1 gives one TCP per request — OPPO CDN throttles
                // ~0.5 MiB/s per connection, so per-chunk parallelism scales aggregate throughput.
                .protocols(listOf(Protocol.HTTP_1_1))
                // OkHttp evaluates this header itself, and a number it cannot hold would end the app.
                .addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val isAbsurd = response.header("Retry-After").orEmpty().run { length > 9 && all(Char::isDigit) }
                    if (isAbsurd) response.newBuilder().removeHeader("Retry-After").build() else response
                }
                .connectionPool(ConnectionPool(MAX_CONCURRENT_CALLS * 2, 5, TimeUnit.MINUTES))
                .connectTimeout(15, TimeUnit.SECONDS)
                // Also limits the TLS handshake and the wait for an answer. A new connection continues
                // where a silent one stopped, so there is no need to be patient with it.
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            // Links have a queue of their own, so that they never wait behind the ranges that need them.
            val linkClient = client.newBuilder().dispatcher(Dispatcher())
                .readTimeout(20, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS).build()
            val threads = AtomicInteger()
            // Each worker occupies a thread while it reads. The number of workers is limited, so the threads need not be.
            val workers = Executors.newCachedThreadPool { task ->
                Thread(task, "OFD-download-${threads.incrementAndGet()}").apply { isDaemon = true }
            }.asCoroutineDispatcher()
            return DownloadEngine(client, linkClient, workers)
        }

        private fun connectionsFor(size: Long): Int = when {
            size < 16L shl 20 -> 1
            size < 128L shl 20 -> 4
            size < 1L shl 30 -> 16
            else -> MAX_CONNECTIONS
        }
    }
}

/** The server did not answer a range request with the range. */
private class HttpException(val trouble: RequestTrouble.Http) : IOException("HTTP ${trouble.code}")

private class LinkException(val problem: LinkProblem) : IOException(problem.technicalDetail())

private class StalledException(val lastError: IOException?) : Exception()

/** What this error means for the whole download, or null when it helps to wait. */
private fun IOException.finalFailure(): DownloadFailure? =
    if (this is LinkException && !problem.isTransient) DownloadFailure.BadLink(problem) else null

private fun IOException.retryAfterMs(): Long {
    val trouble = when (this) {
        is HttpException -> trouble
        is LinkException -> (problem as? LinkProblem.Request)?.trouble
        else -> null
    }
    return ((trouble as? RequestTrouble.Http)?.retryAfterSeconds ?: 0) * 1000
}

private fun IOException.describe(): String = when (this) {
    is HttpException -> trouble.technicalDetail()
    is LinkException -> problem.technicalDetail()
    else -> toTrouble().technicalDetail()
}
