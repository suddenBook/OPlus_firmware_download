package com.desmond.ofd.download

import android.util.AtomicFile
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * Notes on disk which downloads are under way. When the app is killed, nobody is left to remove a
 * note. So whatever is found at the next start belongs to a file that was never finished. If the
 * note says how far the download had got, it can still be.
 */
internal class DownloadRecords(file: File) {
    private val file = AtomicFile(file)

    @Serializable
    data class Record(
        val id: String,
        val uri: String,
        val fileName: String,
        /** The document holds data of the download. Before that, it is either new and empty or still the old file. */
        val started: Boolean,
        /** Null as long as a later run of the app could not go on with the download. */
        val saved: Saved? = null,
    )

    /** What it takes to go on with a download. The [parts] have certainly reached the storage. */
    @Serializable
    data class Saved(
        val sourceUrl: String,
        val expectedSize: Long,
        val expectedMd5: String?,
        val cdnMd5: String?,
        val etag: String?,
        val parts: List<SegmentTable.Part>,
        val volume: Long?,
        /** The document has all its room, so nothing more has to be free for it. */
        val hasRoom: Boolean,
        /** The first copy was damaged. This is the second one. */
        val repeated: Boolean,
        /** It began on a metered network. */
        val usesAnyNetwork: Boolean,
    )

    @Synchronized
    fun all(): List<Record> = try {
        Json.decodeFromString(FORMAT, file.readFully().decodeToString())
    } catch (_: IOException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    /** Replaces an older record of the same download or of the same document. */
    @Synchronized
    fun put(record: Record) = write(all().filter { it.id != record.id && it.uri != record.uri } + record)

    /** Takes out of a note, if there is one, what it takes to go on with the download. */
    @Synchronized
    fun forgetProgress(id: String) {
        val all = all()
        if (all.any { it.id == id && it.saved != null }) write(all.map { if (it.id == id) it.copy(saved = null) else it })
    }

    @Synchronized
    fun remove(id: String) {
        val all = all()
        if (all.any { it.id == id }) write(all.filter { it.id != id })
    }

    private fun write(records: List<Record>) {
        // Works on a full storage as well, unlike writing an empty list.
        if (records.isEmpty()) return file.delete()
        // A missing note costs a warning later on. That is no reason to stop a download now.
        val output = try {
            file.startWrite()
        } catch (e: IOException) {
            Log.w("OFD-DL", "cannot write the download records", e)
            return
        }
        try {
            output.write(Json.encodeToString(FORMAT, records).encodeToByteArray())
            file.finishWrite(output)
        } catch (e: IOException) {
            file.failWrite(output)
            Log.w("OFD-DL", "cannot write the download records", e)
        }
    }

    private companion object {
        val FORMAT = ListSerializer(Record.serializer())
    }
}
