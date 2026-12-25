package com.desmond.ofd.download

/**
 * Divides a file among parallel connections and notes which bytes are on disk.
 *
 * The table belongs to the download, not to a connection, so a broken connection or a lost network
 * costs nothing but the bytes still under way. A worker that finds every segment taken gets the
 * second half of the one with the most bytes missing. This way a single slow connection cannot hold
 * up a file whose other parts were finished long ago.
 */
internal class SegmentTable(val totalSize: Long, count: Int) {

    /** A range of the file. Only the worker that claimed it writes to it. */
    class Segment internal constructor(val start: Long, end: Long, internal var takenFrom: Segment? = null) {
        /** Position of the last byte. Moves when another worker takes over a part, or gives it back. */
        @Volatile var end = end
            internal set
        @Volatile var written = 0L
            internal set
        internal var claimed = false
        /** How often a worker has tried since the last byte arrived. */
        internal var attempts = 0

        /** Where the next byte goes. */
        val position get() = start + written
        val missing get() = end - start + 1 - written
    }

    private val segments = (0 until count).mapTo(mutableListOf()) { i ->
        val size = totalSize / count
        Segment(start = i * size, end = if (i == count - 1) totalSize - 1 else (i + 1) * size - 1)
    }

    /** Bytes on disk, over all segments. */
    @Volatile var written = 0L
        private set
    val isComplete get() = written == totalSize

    /**
     * An unfinished segment for a worker without one, or null when there is nothing left to do. One
     * that the server refuses again and again does not keep the others waiting.
     */
    @Synchronized
    fun claim(): Segment? {
        val free = segments.filter { !it.claimed && it.missing > 0 }.minByOrNull { it.attempts }
        val segment = free ?: takeOverHalf() ?: return null
        segment.claimed = true
        segment.attempts++
        return segment
    }

    @Synchronized
    fun release(segment: Segment) {
        segment.claimed = false
        segment.takenFrom?.let(::giveBackTo)
    }

    /**
     * Gives [origin] back what others have taken from it and never begun. As long as it is claimed,
     * its connection still delivers, and that is better than any that does not.
     */
    private fun giveBackTo(origin: Segment) {
        while (origin.claimed) {
            val part = segments.firstOrNull {
                it.takenFrom === origin && !it.claimed && it.written == 0L && it.start == origin.end + 1
            } ?: return
            origin.end = part.end
            segments.remove(part)
            segments.forEach { if (it.takenFrom === part) it.takenFrom = origin }
        }
    }

    /** Notes that [count] more bytes of [segment] are on disk. Returns how many there are now in the whole file. */
    @Synchronized
    fun advance(segment: Segment, count: Int): Long {
        check(count <= segment.missing) { "${count - segment.missing} bytes too many" }
        segment.written += count
        segment.attempts = 0
        written += count
        return written
    }

    /** Forgets all progress, for a server that can only send the file from its start. */
    @Synchronized
    fun restart() {
        segments.forEach { it.written = 0 }
        written = 0
    }

    private fun takeOverHalf(): Segment? {
        val slowest = segments.maxBy { it.missing }
        // The half that stays must be larger than what its worker may be writing at this moment.
        if (slowest.missing < 2 * SMALLEST_TAKEOVER) return null
        val rest = Segment(start = slowest.position + slowest.missing / 2, end = slowest.end, takenFrom = slowest)
        slowest.end = rest.start - 1
        segments.add(segments.indexOf(slowest) + 1, rest)
        return rest
    }

    companion object {
        const val SMALLEST_TAKEOVER = 1L shl 20
    }
}
