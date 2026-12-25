package com.desmond.ofd.download

import kotlinx.coroutines.delay
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Serves [TestFirmware] from memory, and gets into any trouble the test asks for. It has a gate in front, like OPPO's. */
internal class FakeCdn(private val size: Long = TestFirmware.SIZE) {
    val requests = ConcurrentLinkedQueue<Request>()

    /** How many links the gate has handed out. Each has its number for a name, beginning with /1.zip. */
    val links = AtomicInteger()

    /** Answers in place of the gate, unless it returns null. An exception breaks the connection. */
    @Volatile var interceptGate: (Request) -> Response? = { null }

    /** The parts of the file that were asked for. The one-byte requests that check a link do not count. */
    val ranges: List<LongRange> get() = requests.mapNotNull { it.range() }.filter { it != PROBE }

    /** How much of the file left the server. */
    val served = AtomicLong()

    /** Runs before a request is answered. An exception breaks the connection. */
    @Volatile var beforeAnswer: (Call) -> Unit = {}

    /** Answers in place of the server, unless it returns null. An exception breaks the connection. */
    @Volatile var intercept: (Request) -> Response? = { null }

    /** Runs before each piece of a body, given its position. An exception breaks the connection. */
    @Volatile var beforePiece: (position: Long, call: Call) -> Unit = { _, _ -> }
    @Volatile var checksum: String? = TestFirmware.md5
    @Volatile var tag: (Request) -> String? = { null }
    @Volatile var supportsRanges = true
    var statesLength = true

    val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        beforeAnswer(chain.call())
        if (request.url.toString() == GATE) {
            interceptGate(request) ?: redirect(request, "https://cdn.test/${links.incrementAndGet()}.zip")
        } else intercept(request) ?: serve(request, chain.call())
    }.build()

    fun redirect(request: Request, target: String): Response =
        error(request, 302).newBuilder().header("Location", target).build()

    /** The gate reports its errors with HTTP 200 and a short body. */
    fun gateError(request: Request, code: Int): Response = error(request, 200).newBuilder()
        .body("""{"errMsg":"error","responseCode":$code}""".toResponseBody()).build()

    fun error(request: Request, code: Int, retryAfter: Int? = null): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Test")
            .apply { if (retryAfter != null) header("Retry-After", retryAfter.toString()) }
            .body(ResponseBody.EMPTY).build()

    private fun serve(request: Request, call: Call): Response {
        val range = request.range().takeIf { supportsRanges }
        val part = range ?: (0 until size)
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (range == null) 200 else 206).message("OK")
            .apply {
                if (range != null) header("Content-Range", "bytes ${part.first}-${part.last}/$size")
                checksum?.let { header("x-amz-meta-filemd5", it) }
                tag(request)?.let { header("ETag", it) }
            }
            .body(body(part, call)).build()
    }

    private fun body(part: LongRange, call: Call) = object : ResponseBody() {
        private val length = part.last - part.first + 1
        private val source = object : Source {
            private val block = ByteArray(8 * 1024)
            private var position = part.first
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (call.isCanceled()) throw IOException("Socket closed")
                if (part != PROBE) beforePiece(position, call)
                val count = minOf(byteCount, part.last + 1 - position, block.size.toLong()).toInt()
                if (count == 0) return -1L
                TestFirmware.fill(block, count, position)
                sink.write(block, 0, count)
                position += count
                served.addAndGet(count.toLong())
                return count.toLong()
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        override fun contentType() = null
        override fun contentLength() = if (statesLength) length else -1L
        override fun source() = source
    }

    companion object {
        const val GATE = "https://component-ota-cn.allawntech.com/downloadCheck?id=test"
        private val PROBE = 0L..0L

        fun Request.range(): LongRange? = header("Range")?.removePrefix("bytes=")?.split('-')
            ?.let { (start, end) -> start.toLong()..end.toLong() }

        /** A connection that has gone silent. Only closing it ends the wait. */
        fun hang(call: Call): Nothing {
            while (!call.isCanceled()) Thread.sleep(2)
            throw IOException("Socket closed")
        }
    }
}

/** Time that passes only while somebody waits, and then at once. */
internal class FastTime {
    private val now = AtomicLong()
    val pauses = ConcurrentLinkedQueue<Long>()
    fun nowMs(): Long = now.get()
    fun advance(ms: Long) {
        now.addAndGet(ms)
    }

    suspend fun pause(ms: Long) {
        pauses += ms
        val until = now.get() + ms
        delay(1)
        now.updateAndGet { maxOf(it, until) }
    }
}

/** A document in a plain file, on a storage that has the trouble the test asks for. */
internal class FileTarget(val file: File) : DownloadTarget {
    /** Runs before every call that reaches the document. */
    @Volatile var onTouch: () -> Unit = {}
    @Volatile var volume: Long? = 1L
    @Volatile var reserve = 0L
    @Volatile var room: Long? = null
    @Volatile var onRoom: () -> Unit = {}
    @Volatile var spare: () -> Long? = { null }
    @Volatile var canResize = true
    /** The storage takes the room for the whole file as soon as it knows the size. */
    @Volatile var allocates = false
    @Volatile var onResize: (size: Long) -> Unit = {}
    @Volatile var onWrite: (position: Long) -> Unit = {}
    @Volatile var onSync: () -> Unit = {}
    @Volatile var onSecure: () -> Unit = {}
    @Volatile var onClose: () -> Unit = {}
    @Volatile var onRead: (InputStream) -> InputStream = { it }
    @Volatile var onExists: () -> Unit = {}
    @Volatile var deletable = true
    @Volatile var canTellSize = true
    /** False for a provider that cannot tell whether data has reached the storage. */
    @Volatile var canSync = true
    /** The app has lost its access. */
    @Volatile var isOutOfReach = false
    /** The drive is plugged in. */
    @Volatile var isMounted = true
    @Volatile var onStorageCheck: () -> Unit = {}
    val writes = AtomicInteger()

    override fun secure() {
        onTouch()
        onSecure()
    }

    override fun name(): String? {
        onTouch()
        return file.name
    }

    override fun openForWriting(): TargetWriter = object : TargetWriter {
        init {
            onTouch()
            if (isOutOfReach || !isMounted) throw failure(StorageTrouble.GONE)
        }

        private val content = java.io.RandomAccessFile(file, "rw")
        private val output = content.channel
        override val volume get() = this@FileTarget.volume
        override val reserve get() = this@FileTarget.reserve
        override fun room(wanted: Long): Long? {
            onRoom()
            return room
        }
        override fun spare() = this@FileTarget.spare()
        override fun resize(size: Long): Boolean {
            onResize(size)
            if (canResize) content.setLength(size)
            return allocates
        }

        override fun write(bytes: ByteArray, count: Int, position: Long) {
            onWrite(position)
            writes.incrementAndGet()
            val source = java.nio.ByteBuffer.wrap(bytes, 0, count)
            while (source.hasRemaining()) output.write(source, position + source.position())
        }

        override fun sync(): Boolean {
            onSync()
            return canSync
        }
        override fun close() {
            onClose()
            output.close()
        }
    }

    override fun openForReading(): InputStream {
        onTouch()
        if (!isMounted) throw IOException("no drive")
        return onRead(file.inputStream())
    }

    override fun exists(): Boolean {
        onTouch()
        onExists()
        return isOutOfReach || !isMounted || file.exists()
    }

    override fun isStorageThere(): Boolean {
        onTouch()
        onStorageCheck()
        return isMounted
    }

    override fun hasRoomFor(more: Long): Boolean {
        onTouch()
        return (spare() ?: more) >= more
    }

    override fun size(): Long? {
        onTouch()
        return if (isOutOfReach || !isMounted || !canTellSize || !file.exists()) null else file.length()
    }

    override fun delete(): Boolean {
        onTouch()
        return deletable && !isOutOfReach && isMounted && (file.delete() || !file.exists())
    }

    companion object {
        fun failure(trouble: StorageTrouble) = DownloadFailedException(DownloadFailure.Storage(trouble, "test"))
    }
}
