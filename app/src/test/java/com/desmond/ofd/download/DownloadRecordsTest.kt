package com.desmond.ofd.download

import com.desmond.ofd.download.DownloadRecords.Record
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadRecordsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val file by lazy { File(temporary.root, "downloads.json") }

    @Test fun a_later_start_of_the_app_reads_what_an_earlier_one_wrote() {
        val records = DownloadRecords(file)
        assertTrue(records.all().isEmpty())
        records.put(Record("1", "content://docs/a", "a.zip", started = false))
        records.put(Record("2", "content://docs/b", "b \"固件\".zip", started = false))
        records.put(Record("1", "content://docs/a", "a.zip", started = true))
        records.remove("unknown")
        assertEquals(
            listOf(
                Record("2", "content://docs/b", "b \"固件\".zip", started = false),
                Record("1", "content://docs/a", "a.zip", started = true),
            ),
            DownloadRecords(file).all(),
        )
        DownloadRecords(file).remove("2")
        assertEquals(listOf("1"), DownloadRecords(file).all().map { it.id })
    }

    @Test fun a_document_has_only_its_newest_record() {
        val records = DownloadRecords(file)
        records.put(Record("old", "content://docs/a", "a.zip", started = true))
        records.put(Record("new", "content://docs/a", "b.zip", started = false))
        assertEquals(listOf("new"), records.all().map { it.id })
    }

    @Test fun removing_the_last_record_needs_no_free_space() {
        val records = DownloadRecords(file)
        records.put(Record("1", "content://docs/a", "a.zip", started = true))
        records.remove("1")
        // A download may have filled the storage. Deleting a file still works then, and writing one does not.
        assertTrue(temporary.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun a_damaged_file_counts_as_empty_and_is_replaced() {
        file.writeText("[{\"id\":")
        val records = DownloadRecords(file)
        assertTrue(records.all().isEmpty())
        records.put(Record("1", "content://docs/a", "a.zip", started = true))
        assertEquals(1, records.all().size)
    }

    @Test fun a_note_that_cannot_be_written_does_no_harm() {
        val records = DownloadRecords(File("/proc/none/downloads.json"))
        records.put(Record("1", "content://docs/a", "a.zip", started = true))
        records.remove("1")
        assertTrue(records.all().isEmpty())
    }
}
