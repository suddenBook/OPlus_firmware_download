package com.desmond.ofd.download

import com.desmond.ofd.firmware.MIN_FULL_FIRMWARE_BYTES
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import java.io.File
import java.security.MessageDigest

/**
 * A firmware package whose every byte depends on its position. A file that is missing a range, or
 * holds it in the wrong place, therefore differs from it. Zeros would not show either.
 */
internal object TestFirmware {
    const val SIZE = MIN_FULL_FIRMWARE_BYTES
    val md5: String by lazy {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(BLOCK)
        for (position in 0 until SIZE step BLOCK.toLong()) {
            fill(buffer, BLOCK, position)
            digest.update(buffer)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Writes the [count] bytes that belong at [position] to the start of [buffer]. */
    fun fill(buffer: ByteArray, count: Int, position: Long) {
        for (i in 0 until count) {
            val at = position + i
            // Eight neighbours share a word; the odd factor spreads its number over all of them.
            buffer[i] = ((at ushr 3) * -0x61c8864680b583ebL ushr (8 * (at and 7).toInt())).toByte()
        }
    }

    /** Compares every byte, and names the first one that is wrong. */
    fun assertComplete(file: File) {
        assertEquals("file size", SIZE, file.length())
        val expected = ByteArray(BLOCK)
        val actual = ByteArray(BLOCK)
        file.inputStream().use { input ->
            for (position in 0 until SIZE step BLOCK.toLong()) {
                assertEquals(BLOCK, input.readNBytes(actual, 0, BLOCK))
                fill(expected, BLOCK, position)
                val wrong = expected.indices.firstOrNull { expected[it] != actual[it] } ?: continue
                fail("wrong byte at ${position + wrong}")
            }
        }
    }

    private const val BLOCK = 1 shl 20
}
