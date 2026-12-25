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
import java.io.Closeable
import java.io.File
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
    /** False only when the document is certainly gone. */
    fun exists(): Boolean
    /** True for a document that is certainly empty. */
    fun isEmpty(): Boolean
    /** False when the document is still there afterwards. */
    fun delete(): Boolean
}

/** Writes at any position, from many threads at once. Each error it reports is final, see [DownloadFailedException]. */
internal interface TargetWriter : Closeable {
    /** How many bytes the document could hold if it had to hold [wanted], or null when the storage does not say. */
    fun room(wanted: Long): Long?
    fun isStorageFull(): Boolean
    fun truncate()
    fun write(bytes: ByteArray, count: Int, position: Long)
    /** Returns when everything written so far has reached the storage. */
    fun sync()
}

/** A document from the system's file picker. */
internal class DocumentTarget(context: Context, private val uri: Uri) : DownloadTarget {
    private val resolver = context.contentResolver
    private val storage = context.getSystemService(StorageManager::class.java)

    override fun secure() {
        try {
            resolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            throw storageFailure(StorageTrouble.NO_ACCESS, "keep access", e)
        }
        openForWriting().close()
    }

    override fun name(): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) else null
        }
    } catch (_: Exception) {
        null
    }

    override fun openForWriting(): TargetWriter = try {
        val document = resolver.openFileDescriptor(uri, "rw") ?: throw FileNotFoundException("no file descriptor")
        DocumentWriter(document, storage)
    } catch (e: Exception) {
        // Providers are other people's code and may throw anything.
        throw storageFailure(StorageTrouble.NO_ACCESS, "open", e)
    }

    override fun openForReading(): InputStream = try {
        resolver.openInputStream(uri) ?: throw FileNotFoundException("no input stream")
    } catch (e: RuntimeException) {
        throw IOException(e)
    }

    override fun exists(): Boolean = opens() ?: true

    /** Null when nobody can say whether there is a document. */
    private fun opens(): Boolean? = try {
        resolver.openFileDescriptor(uri, "r")?.close()
        true
    } catch (_: FileNotFoundException) {
        if (isOnAbsentDrive()) null else false
    } catch (_: Exception) {
        // This includes the loss of access, which follows when the user deletes the file, but also when it is moved.
        null
    }

    /** Files on a drive that is not plugged in look as if they had been deleted. */
    private fun isOnAbsentDrive(): Boolean {
        if (uri.authority != "com.android.externalstorage.documents") return false
        val drive = DocumentsContract.getDocumentId(uri).substringBefore(':')
        // The phone's own storage has a name there, all others a serial number.
        return drive != "primary" && drive != "home" && storage.storageVolumes.none {
            it.uuid.equals(drive, ignoreCase = true) && it.state == Environment.MEDIA_MOUNTED
        }
    }

    override fun isEmpty(): Boolean = try {
        resolver.openFileDescriptor(uri, "r")?.use { it.statSize } == 0L
    } catch (_: Exception) {
        false
    }

    override fun delete(): Boolean {
        val claimed = try {
            resolver.delete(uri, null, null) > 0
        } catch (_: Exception) {
            false
        } || try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: Exception) {
            false
        }
        // The document has the last word. When it is gone, the app's access to it may be gone as well, and then only
        // the provider's answer is left.
        return opens()?.not() ?: claimed
    }
}

private class DocumentWriter(
    private val document: ParcelFileDescriptor,
    private val storage: StorageManager,
) : TargetWriter {
    private val file = document.fileDescriptor

    override fun room(wanted: Long): Long? = try {
        // Overwriting gives back what the document takes up now.
        val held = Os.fstat(file).st_blocks * STAT_BLOCK_BYTES
        var free = freeBytes()
        if (free != null && free + held < wanted && clearCaches(wanted - held)) free = freeBytes()
        free?.plus(held)
    } catch (_: ErrnoException) {
        null
    }

    override fun isStorageFull(): Boolean = try {
        freeBytes()?.let { it < FULL_BELOW_BYTES } == true
    } catch (_: ErrnoException) {
        false
    }

    /** Null for storage that reports no size at all, such as a cloud provider's. */
    private fun freeBytes(): Long? = Os.fstatvfs(file).run { if (f_blocks > 0) f_bavail * f_frsize else null }

    /** Asks Android to drop cached files of other apps until [bytes] are free. Works on internal storage only. */
    private fun clearCaches(bytes: Long): Boolean = try {
        val path = File("/proc/self/fd/${document.fd}").canonicalFile
        storage.allocateBytes(storage.getUuidForPath(path), bytes)
        true
    } catch (_: Exception) {
        false
    }

    override fun truncate() = systemCall("truncate") {
        // Some providers cannot shorten a file. A new one does not need it.
        if (Os.fstat(file).st_size > 0) Os.ftruncate(file, 0)
    }

    override fun write(bytes: ByteArray, count: Int, position: Long) = systemCall("write") {
        var written = 0
        while (written < count) {
            val step = Os.pwrite(file, bytes, written, count - written, position + written)
            if (step <= 0) throw IOException("wrote $step bytes")
            written += step
        }
    }

    override fun sync() = systemCall("sync") {
        try {
            Os.fsync(file)
        } catch (e: ErrnoException) {
            // Some providers serve files that cannot be synced. Anything else means that data may be lost.
            if (e.errno != OsConstants.EINVAL && e.errno != OsConstants.ENOSYS && e.errno != OsConstants.EOPNOTSUPP) throw e
        }
    }

    override fun close() = try {
        document.close()
    } catch (_: IOException) {
        // Whatever matters was synced before.
    }

    private inline fun systemCall(name: String, call: () -> Unit) = try {
        call()
    } catch (e: ErrnoException) {
        throw storageFailure(
            when (e.errno) {
                OsConstants.ENOSPC, OsConstants.EDQUOT -> StorageTrouble.FULL
                OsConstants.EFBIG -> StorageTrouble.FILE_TOO_LARGE
                else -> StorageTrouble.OTHER
            },
            name, e,
        )
    } catch (e: IOException) {
        throw storageFailure(StorageTrouble.OTHER, name, e)
    }

    private companion object {
        /** The unit of st_blocks, whatever the file system uses itself. */
        const val STAT_BLOCK_BYTES = 512L
        const val FULL_BELOW_BYTES = 1L shl 20
    }
}

/** Only the system's own messages go into the detail. Those of a provider can contain the names of the user's folders. */
private fun storageFailure(trouble: StorageTrouble, step: String, cause: Exception): DownloadFailedException {
    val reason = if (cause is ErrnoException) cause.message else cause::class.simpleName
    return DownloadFailedException(DownloadFailure.Storage(trouble, "$step: $reason"), cause)
}
