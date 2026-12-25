package com.desmond.ofd.download

import android.system.ErrnoException
import android.system.OsConstants
import android.system.StructStat
import android.system.StructStatVfs
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Resetter
import org.robolectric.shadows.ShadowLinux
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.nio.ByteBuffer

/** Adds the file calls Robolectric lacks. They work on real files, on a volume whose state the test sets. */
@Implements(className = "libcore.io.Linux", isInAndroidSdk = false)
class ShadowFileSystem : ShadowLinux() {

    @Implementation
    protected fun pwriteBytes(fd: FileDescriptor, buffer: Any, offset: Int, count: Int, position: Long): Int {
        failIfAsked("pwrite")
        // Real systems write less than asked for whenever they like.
        val step = minOf(count, largestWrite)
        return FileOutputStream(fd).channel.write(ByteBuffer.wrap(buffer as ByteArray, offset, step), position)
    }

    @Implementation
    protected fun ftruncate(fd: FileDescriptor, length: Long) {
        failIfAsked("ftruncate")
        val channel = FileOutputStream(fd).channel
        // The channel itself only makes a file shorter.
        if (length <= channel.size()) channel.truncate(length).let { return }
        roomToGrow?.let {
            channel.write(ByteBuffer.allocate(1), channel.size() + it - 1)
            throw ErrnoException("ftruncate", OsConstants.ENOSPC)
        }
        channel.write(ByteBuffer.allocate(1), length - 1)
    }

    @Implementation
    protected fun fsync(fd: FileDescriptor) {
        failIfAsked("fsync")
        fd.sync()
    }

    @Implementation
    protected fun fstatvfs(fd: FileDescriptor): StructStatVfs {
        failIfAsked("fstatvfs")
        return StructStatVfs(BLOCK, BLOCK, volumeBlocks, freeBytes / BLOCK, freeBytes / BLOCK, 0, 0, 0, 0, 0, 255)
    }

    @Implementation
    override fun fstat(fd: FileDescriptor?): StructStat = failIfAsked("fstat").let {
        StructStat(0, 0, 0, links(), 0, 0, 0, FileOutputStream(fd!!).channel.size(), 0, 0, 0, BLOCK, heldBytes / 512)
    }

    companion object {
        const val BLOCK = 4096L
        var freeBytes = Long.MAX_VALUE / 2
        var heldBytes = 0L
        /** The names of an open file. It has none once it was deleted. Some providers do not count them. */
        var links: () -> Long = { 1L }
        var volumeBlocks = 1L shl 40
        var largestWrite = Int.MAX_VALUE
        /** For a drive without sparse files that is full before a file has got its size. */
        var roomToGrow: Long? = null
        /** The error each call answers with, by the name of the call. */
        val errors = mutableMapOf<String, Int>()

        private fun failIfAsked(call: String) {
            errors[call]?.let { throw ErrnoException(call, it) }
        }

        @Resetter
        @JvmStatic
        fun reset() {
            freeBytes = Long.MAX_VALUE / 2
            heldBytes = 0L
            links = { 1L }
            volumeBlocks = 1L shl 40
            largestWrite = Int.MAX_VALUE
            roomToGrow = null
            errors.clear()
        }
    }
}
