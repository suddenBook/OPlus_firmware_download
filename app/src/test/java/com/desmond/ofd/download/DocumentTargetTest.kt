package com.desmond.ofd.download

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.OsConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowStorageManager
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [DocumentTargetTest.CacheClearing::class])
class DocumentTargetTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: Documents
    private lateinit var file: File
    private lateinit var target: DocumentTarget
    private val uri = DocumentsContract.buildDocumentUri(AUTHORITY, "firmware.zip")

    @Before fun setUp() {
        ShadowFileSystem.reset()
        CacheClearing.asked = 0
        CacheClearing.freed = null
        file = temporary.newFile("firmware.zip")
        provider = Robolectric.setupContentProvider(Documents::class.java, AUTHORITY)
        provider.file = file
        target = DocumentTarget(context, uri)
    }

    @Test fun writes_every_byte_where_it_belongs_even_when_the_system_takes_only_part_of_a_write() {
        ShadowFileSystem.largestWrite = 3
        target.openForWriting().use {
            it.write("world!??".toByteArray(), count = 6, position = 6)
            it.write("hello ".toByteArray(), count = 6, position = 0)
            it.sync()
        }
        assertEquals("hello world!", file.readText())
    }

    @Test fun opening_for_writing_keeps_the_old_content_until_it_is_truncated() {
        file.writeText("old content")
        target.openForWriting().use {
            assertEquals("old content", file.readText())
            it.truncate()
        }
        assertEquals(0L, file.length())
    }

    @Test fun a_full_storage_a_file_size_limit_and_other_errors_are_told_apart() {
        val expected = mapOf(
            OsConstants.ENOSPC to StorageTrouble.FULL,
            OsConstants.EDQUOT to StorageTrouble.FULL,
            OsConstants.EFBIG to StorageTrouble.FILE_TOO_LARGE,
            OsConstants.EROFS to StorageTrouble.OTHER,
            OsConstants.EIO to StorageTrouble.OTHER,
        )
        for ((errno, trouble) in expected) {
            ShadowFileSystem.errors["pwrite"] = errno
            ShadowFileSystem.errors["fsync"] = errno
            target.openForWriting().use { writer ->
                assertEquals(trouble, storageTrouble { writer.write(ByteArray(1), 1, 0) })
                assertEquals(trouble, storageTrouble { writer.sync() })
            }
        }
    }

    @Test fun a_provider_that_cannot_sync_does_not_spoil_a_complete_file() {
        for (errno in listOf(OsConstants.EINVAL, OsConstants.ENOSYS, OsConstants.EOPNOTSUPP)) {
            ShadowFileSystem.errors["fsync"] = errno
            target.openForWriting().use { it.sync() }
        }
    }

    @Test fun room_counts_what_overwriting_the_document_gives_back() {
        ShadowFileSystem.freeBytes = 10 * MIB
        ShadowFileSystem.heldBytes = 30 * MIB
        target.openForWriting().use { assertEquals(40 * MIB, it.room(wanted = 35 * MIB)) }
        assertEquals("nothing is cleared while there is room", 0L, CacheClearing.asked)
    }

    @Test fun other_apps_caches_are_cleared_only_when_that_is_what_it_takes() {
        ShadowFileSystem.freeBytes = 10 * MIB
        CacheClearing.freed = { ShadowFileSystem.freeBytes = 50 * MIB }
        target.openForWriting().use { assertEquals(50 * MIB, it.room(wanted = 35 * MIB)) }
        assertEquals(35 * MIB, CacheClearing.asked)
    }

    @Test fun a_storage_that_cannot_be_cleared_reports_what_it_has() {
        ShadowFileSystem.freeBytes = 10 * MIB
        CacheClearing.freed = { throw IOException("nothing to clear") }
        target.openForWriting().use { assertEquals(10 * MIB, it.room(wanted = 35 * MIB)) }
    }

    @Test fun a_provider_that_knows_no_volume_size_does_not_count_as_full() {
        ShadowFileSystem.freeBytes = 0
        target.openForWriting().use { assertTrue(it.isStorageFull()) }
        ShadowFileSystem.volumeBlocks = 0
        target.openForWriting().use {
            assertNull(it.room(wanted = MIB))
            assertFalse(it.isStorageFull())
        }
        ShadowFileSystem.errors["fstatvfs"] = OsConstants.ENOSYS
        target.openForWriting().use {
            assertNull(it.room(wanted = MIB))
            assertFalse(it.isStorageFull())
        }
    }

    @Test fun securing_a_document_keeps_the_access_and_leaves_the_content_alone() {
        file.writeText("old content")
        target.secure()
        val kept = context.contentResolver.persistedUriPermissions.single()
        assertTrue(kept.isReadPermission && kept.isWritePermission)
        assertEquals("old content", file.readText())
    }

    @Test fun a_document_that_cannot_be_written_is_reported_as_no_access() {
        provider.onOpen = { throw FileNotFoundException("read-only provider") }
        assertEquals(StorageTrouble.NO_ACCESS, storageTrouble { target.secure() })
        provider.onOpen = { throw IllegalStateException("provider bug") }
        assertEquals(StorageTrouble.NO_ACCESS, storageTrouble { target.secure() })
    }

    @Test fun reading_back_returns_the_content_and_reports_a_broken_provider_as_a_read_error() {
        file.writeText("content")
        assertArrayEquals("content".toByteArray(), target.openForReading().use { it.readBytes() })
        provider.onOpen = { throw IllegalStateException("provider bug") }
        assertThrows(IOException::class.java) { target.openForReading() }
    }

    @Test fun deleting_goes_by_whether_the_document_is_gone() {
        assertTrue(target.delete())
        assertFalse(file.exists())
        assertFalse(target.exists())
        assertTrue("already gone is as good as deleted", target.delete())
    }

    @Test fun a_provider_that_only_claims_to_delete_is_not_believed() {
        provider.onDelete = {}
        assertFalse(target.delete())
        assertTrue(target.exists())
    }

    @Test fun losing_access_through_the_deletion_counts_as_deleted() {
        provider.onDelete = {
            file.delete()
            provider.onOpen = { throw SecurityException("access to a deleted document is revoked") }
        }
        assertTrue(target.delete())
    }

    @Test fun a_file_that_the_app_cannot_reach_any_more_is_not_taken_for_deleted() {
        target.secure()
        // The user has moved or renamed it, so it still exists, and is still incomplete.
        provider.onOpen = { throw SecurityException("no access") }
        provider.onDelete = { throw SecurityException("no access") }
        context.contentResolver.releasePersistableUriPermission(uri, READ_WRITE)
        assertTrue(target.exists())
        assertFalse(target.delete())
    }

    @Test fun a_document_that_may_neither_be_opened_nor_deleted_is_not_called_deleted() {
        target.secure()
        provider.onDelete = { throw SecurityException("no access") }
        provider.onOpen = { throw SecurityException("no access") }
        assertFalse(target.delete())
        assertTrue(target.exists())
        assertFalse(target.isEmpty())
    }

    @Test fun a_file_on_a_drive_that_is_not_plugged_in_is_not_taken_for_deleted() {
        fun documentOn(drive: String) =
            DocumentTarget(context, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "$drive:firmware.zip"))
        Robolectric.setupContentProvider(Documents::class.java, "com.android.externalstorage.documents").file = file
        file.delete()
        assertTrue(documentOn("1234-ABCD").exists())
        assertFalse(documentOn("1234-ABCD").delete())
        assertFalse("the phone's own storage is always there", documentOn("primary").exists())
    }

    @Test fun reads_the_name_the_document_really_has() {
        provider.displayName = "firmware (1).zip"
        assertEquals("firmware (1).zip", target.name())
        provider.displayName = null
        assertNull(target.name())
    }

    @Test fun a_new_document_works_with_a_provider_that_cannot_shorten_files() {
        ShadowFileSystem.errors["ftruncate"] = OsConstants.ENOSYS
        target.openForWriting().use {
            it.truncate()
            it.write("new".toByteArray(), 3, 0)
        }
        assertEquals("new", file.readText())
        target.openForWriting().use { assertEquals(StorageTrouble.OTHER, storageTrouble { it.truncate() }) }
    }

    @Test fun a_failure_never_mentions_the_users_folders() {
        provider.onOpen = { throw FileNotFoundException("Missing file for primary:Private/x.zip") }
        val failure = assertThrows(DownloadFailedException::class.java) { target.openForWriting() }.failure
        assertFalse("Private" in failure.detail)
        assertTrue("FileNotFoundException" in failure.detail)
    }

    @Test fun only_a_document_without_content_is_empty() {
        assertTrue(target.isEmpty())
        file.writeText("x")
        assertFalse(target.isEmpty())
    }

    private fun storageTrouble(block: () -> Unit): StorageTrouble {
        val failure = assertThrows(DownloadFailedException::class.java) { block() }.failure
        return (failure as DownloadFailure.Storage).trouble
    }

    /** A documents provider with one file. */
    class Documents : ContentProvider() {
        lateinit var file: File
        var displayName: String? = null
        var onOpen: () -> Unit = {}
        var onDelete: () -> Unit = { if (!file.delete()) throw FileNotFoundException("no such document") }

        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            onOpen()
            if (!file.exists()) throw FileNotFoundException(uri.toString())
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method == "android:deleteDocument") onDelete()
            return null
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int =
            throw UnsupportedOperationException("Delete not supported")
        override fun getType(uri: Uri) = "application/zip"
        override fun query(uri: Uri, a: Array<String>?, b: String?, c: Array<String>?, d: String?) =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { displayName?.let { addRow(arrayOf(it)) } }
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun update(uri: Uri, values: ContentValues?, a: String?, b: Array<String>?) = 0
    }

    @Implements(StorageManager::class)
    class CacheClearing : ShadowStorageManager() {
        @Implementation fun getUuidForPath(@Suppress("unused") path: File): UUID = StorageManager.UUID_DEFAULT
        @Implementation fun allocateBytes(@Suppress("unused") volume: UUID, bytes: Long) {
            asked = bytes
            freed?.invoke()
        }

        companion object {
            var asked = 0L
            var freed: (() -> Unit)? = null
        }
    }

    private companion object {
        const val AUTHORITY = "com.desmond.ofd.test.documents"
        const val MIB = 1L shl 20
        const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
