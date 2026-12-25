package com.desmond.ofd.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SegmentTableTest {

    @Test fun every_byte_is_handed_out_exactly_once_whatever_the_workers_do() {
        repeat(200) { seed ->
            val random = Random(seed)
            val size = random.nextLong(1, 40 * MIB)
            val table = SegmentTable(size, count = random.nextInt(1, 9).coerceAtMost(size.toInt()))
            val covered = mutableListOf<LongRange>()
            val claimed = mutableListOf<SegmentTable.Segment>()
            while (!table.isComplete) {
                // Workers come, write a piece, break off, come back, and take over parts of each other's work.
                if (claimed.isEmpty() || random.nextInt(4) == 0) table.claim()?.let(claimed::add)
                val segment = claimed.randomOrNull(random) ?: continue
                val count = minOf(segment.missing, random.nextLong(1, BUFFER + 1)).toInt()
                if (count > 0) {
                    covered += segment.position until segment.position + count
                    table.advance(segment, count)
                }
                if (segment.missing == 0L || random.nextInt(8) == 0) {
                    claimed -= segment
                    table.release(segment)
                }
            }
            covered.sortBy { it.first }
            assertEquals("seed $seed", 0L, covered.first().first)
            assertEquals("seed $seed", size - 1, covered.last().last)
            covered.zipWithNext().forEach { (a, b) -> assertEquals("seed $seed", a.last + 1, b.first) }
            assertNull(table.claim())
        }
    }

    @Test fun a_later_run_of_the_app_goes_on_from_the_parts_without_losing_or_repeating_a_byte() {
        repeat(200) { seed ->
            val random = Random(seed)
            val size = random.nextLong(1, 40 * MIB)
            var table = SegmentTable(size, count = random.nextInt(1, 9).coerceAtMost(size.toInt()))
            val covered = mutableListOf<LongRange>()
            while (!table.isComplete) {
                val segments = List(random.nextInt(1, 9)) { table.claim() }.filterNotNull()
                for (segment in segments) {
                    val count = minOf(segment.missing, random.nextLong(1, 4 * MIB)).toInt()
                    if (count == 0) continue
                    covered += segment.position until segment.position + count
                    table.advance(segment, count)
                }
                // Some have ended, and others were still at work.
                segments.filter { random.nextBoolean() }.forEach(table::release)
                val parts = table.parts()
                val written = table.written
                table = SegmentTable(parts)
                assertEquals("seed $seed", size to written, table.totalSize to table.written)
                assertEquals("seed $seed", parts, table.parts())
            }
            covered.sortBy { it.first }
            assertEquals("seed $seed", 0L, covered.first().first)
            assertEquals("seed $seed", size - 1, covered.last().last)
            covered.zipWithNext().forEach { (a, b) -> assertEquals("seed $seed", a.last + 1, b.first) }
        }
    }

    @Test fun a_released_segment_continues_where_it_stopped() {
        val table = SegmentTable(totalSize = 100, count = 2)
        val first = table.claim()!!
        table.advance(first, 30)
        table.release(first)
        assertSame(first, table.claim())
        assertEquals(30L, first.position)
        assertEquals(20L, first.missing)
        assertEquals(30L, table.written)
    }

    @Test fun a_part_that_brings_nothing_does_not_keep_the_others_waiting() {
        val table = SegmentTable(totalSize = 30, count = 3)
        // The server refuses whatever it is asked for, and each worker lets go before the next one comes.
        val tried = List(3) { table.claim()!!.also(table::release) }
        assertEquals(listOf(0L, 10L, 20L), tried.map { it.start })
        assertSame("then it is the first one's turn again", tried[0], table.claim())

        table.advance(tried[0], 1)
        table.release(tried[0])
        assertSame("a part that has begun to arrive goes on", tried[0], table.claim())
    }

    @Test fun an_idle_worker_takes_over_half_of_what_the_slowest_one_has_left() {
        val table = SegmentTable(totalSize = 20 * MIB, count = 2)
        val fast = table.claim()!!
        val slow = table.claim()!!
        table.advance(slow, (2 * MIB).toInt())
        table.advance(fast, (10 * MIB).toInt())
        table.release(fast)

        val takenOver = table.claim()!!
        assertEquals(10 * MIB, slow.start)
        assertEquals(4 * MIB, slow.missing)
        assertEquals(slow.end + 1, takenOver.start)
        assertEquals(20 * MIB - 1, takenOver.end)
    }

    @Test fun a_part_that_was_taken_over_and_never_begun_goes_back() {
        val table = SegmentTable(totalSize = 8 * MIB, count = 1)
        val running = table.claim()!!
        val takenOver = table.claim()!!
        assertEquals(4 * MIB, running.missing)
        table.release(takenOver)
        assertEquals("one connection can finish it alone", 8 * MIB, running.missing)

        val again = table.claim()!!
        table.advance(again, 1)
        table.release(again)
        assertEquals("a part with a beginning stays on its own", 4 * MIB, running.missing)
        assertSame(again, table.claim())
    }

    @Test fun parts_go_back_in_any_order() {
        val table = SegmentTable(totalSize = 32 * MIB, count = 1)
        val running = table.claim()!!
        val first = table.claim()!!
        val second = table.claim()!!
        val third = table.claim()!!
        assertEquals(listOf(8 * MIB, 8 * MIB, 8 * MIB, 8 * MIB), listOf(running, first, second, third).map { it.missing })
        listOf(first, third, second).forEach(table::release)
        assertEquals("one connection can finish it alone", 32 * MIB, running.missing)
    }

    @Test fun a_part_does_not_go_back_to_a_worker_that_has_left() {
        val table = SegmentTable(totalSize = 8 * MIB, count = 1)
        val left = table.claim()!!
        val takenOver = table.claim()!!
        table.release(left)
        table.release(takenOver)
        assertEquals(4 * MIB, left.missing)
        assertEquals(4 * MIB, takenOver.missing)
    }

    @Test fun small_rests_stay_with_their_worker() {
        val table = SegmentTable(totalSize = 2 * MIB - 1, count = 1)
        assertNotNull(table.claim())
        assertNull(table.claim())
    }

    @Test fun restarting_makes_the_whole_file_missing_again() {
        val table = SegmentTable(totalSize = 10, count = 1)
        val only = table.claim()!!
        table.advance(only, 10)
        assertTrue(table.isComplete)
        table.restart()
        assertFalse(table.isComplete)
        assertEquals(0L, table.written)
        assertEquals(0L, only.position)
    }

    @Test fun writing_past_the_end_of_a_segment_is_an_error() {
        val table = SegmentTable(totalSize = 10, count = 1)
        assertThrows(IllegalStateException::class.java) { table.advance(table.claim()!!, 11) }
    }

    private companion object {
        const val MIB = 1L shl 20
        /** What a worker writes at most in one go. */
        const val BUFFER = 256L * 1024
    }
}
