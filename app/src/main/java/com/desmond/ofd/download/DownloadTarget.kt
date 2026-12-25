package com.desmond.ofd.download

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStatVfs
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** The document a download is written to. Every call may block, so none belongs on the main thread. */
internal interface DownloadTarget {
    /** Makes sure the document can be written, also after the screen that picked it is gone. */
    fun secure()
    /** The name it really has. The user may have changed the suggested one, and the system adds a number to a taken one. */
    fun name(): String?
    fun openForWriting(): TargetWriter
    /** Throws a plain [IOException] when the document cannot be read. */
    fun openForReading(): InputStream
    /** False while the storage that holds the document is not there. Then nobody can say anything about the document. */
    fun isStorageThere(): Boolean
    /** Whether [more] bytes can be written before a download has to stop. Also true when the storage does not say. */
    fun hasRoomFor(more: Long): Boolean
    /** False only when the document is certainly gone. */
    fun exists(): Boolean
    /** Null when the document cannot be read. */
    fun size(): Long?
    /** True for a document that is certainly empty. */
    fun isEmpty(): Boolean = size() == 0L
    /** False when the document is still there afterwards. */
    fun delete(): Boolean
}

/** Writes at any position, from many threads at once. Each error it reports is final, see [DownloadFailedException]. */
internal interface TargetWriter : Closeable {
    /** Equal for documents that share their free space. Null when the storage does not say how large it is. */
    val volume: Long?
    /** What a download has to leave free for others when it begins. */
    val reserve: Long
    /** How many bytes the document could hold if it had to hold [wanted], or null when the storage does not say. */
    fun room(wanted: Long): Long?
    /**
     * How much the storage can still take before a download has to stop, or null when it does not say. What was written
     * since the last [sync] may not have been counted yet.
     */
    fun spare(): Long?
    /**
     * Gives the document its final size. A drive that cannot hold such a file refuses that right away, while it accepts
     * the data of one that is too large for quite some time. The old content is lost with this call, unless it fails.
     * Returns whether the document has all its room now, so that writing to it takes nothing more from the storage.
     */
    fun resize(size: Long): Boolean
    fun write(bytes: ByteArray, count: Int, position: Long)
    /** Returns when everything written so far has reached the storage, or false when the storage cannot tell. */
    fun sync(): Boolean
}

/**
 * What stays free on the phone's own storage. Below this, Android warns of low storage and also keeps apps from
 * allocating more. With nothing left at all, its own download provider crashes and takes the app with it.
 */
private const val PHONE_RESERVE_BYTES = 500L shl 20

/** Nothing else depends on the room on a memory card or a USB drive. */
private const val DRIVE_RESERVE_BYTES = 2L shl 20

/** A document from the system's file picker. */
internal class DocumentTarget(context: Context, private val uri: Uri) : DownloadTarget {
    private val resolver = context.contentResolver
    private val storage = context.getSystemService(StorageManager::class.java)
    private val reserve get() = if (drive() == null) PHONE_RESERVE_BYTES else DRIVE_RESERVE_BYTES

    override fun secure() {
        try {
            resolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            throw storageFailure(StorageTrouble.NO_ACCESS, "keep access", e)
        }
        openForWriting(refusal = StorageTrouble.NO_ACCESS).close()
    }

    override fun name(): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) else null
        }
    } catch (_: Exception) {
        null
    }

    override fun openForWriting(): TargetWriter = openForWriting(refusal = StorageTrouble.GONE)

    /** [refusal] is what it means when the provider knows no such document, or none that the app may write. */
    private fun openForWriting(refusal: StorageTrouble): TargetWriter = try {
        val document = resolver.openFileDescriptor(uri, "rw") ?: throw FileNotFoundException("no file descriptor")
        DocumentWriter(document, storage, reserve)
    } catch (e: Exception) {
        // Providers are other people's code and may throw anything.
        val isRefused = e is FileNotFoundException || e is SecurityException
        throw storageFailure(if (isRefused) refusal else StorageTrouble.NO_ACCESS, "open", e)
    }

    override fun openForReading(): InputStream = try {
        resolver.openInputStream(uri) ?: throw FileNotFoundException("no input stream")
    } catch (e: RuntimeException) {
        throw IOException(e)
    }

    override fun isStorageThere(): Boolean {
        val drive = drive()
        val state = if (drive == null) Environment.getExternalStorageState()
        else storage.storageVolumes.find { it.uuid.equals(drive, ignoreCase = true) }?.state
        return state == Environment.MEDIA_MOUNTED && isKnownToProvider()
    }

    /** Android calls a storage mounted some time before its own provider can find anything there. */
    private fun isKnownToProvider(): Boolean = try {
        resolver.openFileDescriptor(uri, "r")?.close()
        true
    } catch (e: FileNotFoundException) {
        e.message?.startsWith("No root for") != true
    } catch (_: Exception) {
        true
    }

    // Opened for reading, because Android's own provider needs some room when a document is closed that was open for
    // writing, and crashes without it.
    override fun hasRoomFor(more: Long): Boolean = try {
        resolver.openFileDescriptor(uri, "r")?.use { DocumentWriter(it, storage, reserve).hasRoomFor(more) } ?: true
    } catch (_: Exception) {
        true
    }

    override fun exists(): Boolean = opens() ?: true

    /** Null when nobody can say whether there is a document. */
    private fun opens(): Boolean? = try {
        resolver.openFileDescriptor(uri, "r")?.close()
        true
    } catch (_: FileNotFoundException) {
        // Files on a storage that is not there look as if they had been deleted.
        if (isStorageThere()) false else null
    } catch (_: Exception) {
        // This includes the loss of access, which follows when the user deletes the file, but also when it is moved.
        null
    }

    /** The serial number of the memory card or USB drive that holds the document. Null for the phone's own storage. */
    private fun drive(): String? {
        if (uri.authority != "com.android.externalstorage.documents") return null
        // The phone's own storage has a name there, all others a serial number.
        return DocumentsContract.getDocumentId(uri).substringBefore(':').takeIf { it != "primary" && it != "home" }
    }

    override fun size(): Long? = try {
        resolver.openFileDescriptor(uri, "r")?.use { it.statSize }
    } catch (_: Exception) {
        null
    }

    override fun delete(): Boolean {
        // The access to the document may end together with it, but an open file still shows what has become of it.
        val open = try {
            resolver.openFileDescriptor(uri, "r")
        } catch (_: Exception) {
            null
        }
        open.use {
            val hadName = open != null && !isDeleted(open.fileDescriptor)
            val claimed = try {
                resolver.delete(uri, null, null) > 0
            } catch (_: Exception) {
                false
            } || try {
                DocumentsContract.deleteDocument(resolver, uri)
            } catch (_: Exception) {
                false
            }
            // If neither the file nor the document can tell, only the provider's answer is left.
            return hadName && isDeleted(open.fileDescriptor) || (opens()?.not() ?: claimed)
        }
    }
}

private class DocumentWriter(
    private val document: ParcelFileDescriptor,
    private val storage: StorageManager,
    override val reserve: Long,
) : TargetWriter {
    private val file = document.fileDescriptor
    /** Not all providers count the names of a file, so a missing one means something only if there was one before. */
    private val hadName = !isDeleted(file)

    // Android shows the same storage under several devices, but always with its real size.
    override val volume: Long? get() = statistics()?.f_blocks

    override fun room(wanted: Long): Long? = try {
        // Overwriting gives back what the document takes up now.
        val held = heldBytes()
        var free = freeBytes()
        if (free != null && free + held < wanted + reserve && clearCaches(wanted - held)) free = freeBytes()
        free?.plus(held)
    } catch (_: ErrnoException) {
        null
    }

    // Other apps go on writing as well. So that this does not end a download which had enough room when it began, it
    // may use up half of the reserve.
    override fun spare(): Long? = freeBytes()?.minus(reserve / 2)

    fun hasRoomFor(more: Long): Boolean {
        val spare = spare() ?: return true
        return spare >= more || clearCaches(more) && (spare() ?: more) >= more
    }

    private fun freeBytes(): Long? = statistics()?.run { f_bavail * f_frsize }

    /** Null for storage that reports no size at all, such as a cloud provider's. */
    private fun statistics(): StructStatVfs? = try {
        Os.fstatvfs(file).takeIf { it.f_blocks > 0 }
    } catch (_: ErrnoException) {
        null
    }

    private fun heldBytes(): Long = Os.fstat(file).st_blocks * STAT_BLOCK_BYTES

    /**
     * Asks Android to drop cached files of other apps until [bytes] are free in addition to its own reserve. Works on
     * internal storage only.
     */
    private fun clearCaches(bytes: Long): Boolean = try {
        val path = File("/proc/self/fd/${document.fd}").canonicalFile
        storage.allocateBytes(storage.getUuidForPath(path), bytes)
        true
    } catch (_: Exception) {
        false
    }

    override fun resize(size: Long): Boolean = systemCall("resize") {
        val oldSize = Os.fstat(file).st_size
        try {
            Os.ftruncate(file, size)
        } catch (e: ErrnoException) {
            // Some providers cannot change the size of a file. That does no harm unless the old one is too long.
            if (troubleOf(e) == StorageTrouble.OTHER && oldSize <= size) return false
            // Where the file takes up its room at once, some of that may have been taken.
            try {
                Os.ftruncate(file, oldSize)
            } catch (_: ErrnoException) {
                // The first error is the one that counts.
            }
            throw e
        }
        heldBytes() >= size
    }

    override fun write(bytes: ByteArray, count: Int, position: Long) = systemCall("write") {
        var written = 0
        while (written < count) {
            val step = Os.pwrite(file, bytes, written, count - written, position + written)
            if (step <= 0) throw IOException("wrote $step bytes")
            written += step
        }
    }

    override fun sync(): Boolean = systemCall("sync") {
        // A deleted file takes data to the end, and then it is lost.
        if (hadName && isDeleted(file)) throw ErrnoException("fstat", OsConstants.ENOENT)
        try {
            Os.fsync(file)
            true
        } catch (e: ErrnoException) {
            // Some providers serve files that cannot be synced. Anything else means that data may be lost.
            if (e.errno != OsConstants.EINVAL && e.errno != OsConstants.ENOSYS && e.errno != OsConstants.EOPNOTSUPP) throw e
            false
        }
    }

    override fun close() = try {
        document.close()
    } catch (_: IOException) {
        // Whatever matters was synced before.
    }

    private inline fun <T> systemCall(name: String, call: () -> T): T = try {
        call()
    } catch (e: ErrnoException) {
        throw storageFailure(troubleOf(e), name, e)
    } catch (e: IOException) {
        throw storageFailure(StorageTrouble.OTHER, name, e)
    }

    private fun troubleOf(error: ErrnoException): StorageTrouble = when (error.errno) {
        OsConstants.ENOSPC, OsConstants.EDQUOT -> StorageTrouble.FULL
        OsConstants.EFBIG -> StorageTrouble.FILE_TOO_LARGE
        OsConstants.ENOENT, OsConstants.ESTALE -> StorageTrouble.GONE
        else -> StorageTrouble.OTHER
    }

    private companion object {
        /** The unit of st_blocks, whatever the file system uses itself. */
        const val STAT_BLOCK_BYTES = 512L
    }
}

/** Whether an open file was deleted, so that it has no name left. Also true if its provider does not count names. */
private fun isDeleted(file: FileDescriptor): Boolean = try {
    Os.fstat(file).st_nlink == 0L
} catch (e: ErrnoException) {
    // Older versions of Android look the file up by its name.
    e.errno == OsConstants.ENOENT || e.errno == OsConstants.ESTALE
}

/** Only the system's own messages go into the detail. Those of a provider can contain the names of the user's folders. */
private fun storageFailure(trouble: StorageTrouble, step: String, cause: Exception): DownloadFailedException {
    val reason = if (cause is ErrnoException) cause.message else cause::class.simpleName
    return DownloadFailedException(DownloadFailure.Storage(trouble, "$step: $reason"), cause)
}
