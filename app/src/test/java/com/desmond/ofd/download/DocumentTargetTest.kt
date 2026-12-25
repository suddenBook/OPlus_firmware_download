package com.desmond.ofd.download

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.OsConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStorageManager
import org.robolectric.shadows.StorageVolumeBuilder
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
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        CacheClearing.asked = 0
        CacheClearing.freed = null
        file = temporary.newFile("firmware.zip")
        ShadowFileSystem.links = { if (file.exists()) 1 else 0 }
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

    @Test fun opening_for_writing_keeps_the_old_content_until_the_document_gets_its_new_size() {
        file.writeText("old content")
        target.openForWriting().use {
            assertEquals("old content", file.readText())
            it.resize(3)
            assertEquals(3L, file.length())
            it.resize(5L shl 30)
            assertEquals(5L shl 30, file.length())
        }
    }

    @Test fun a_drive_that_cannot_hold_the_file_refuses_its_size_and_the_old_content_stays() {
        file.writeText("old content")
        for ((errno, trouble) in listOf(OsConstants.EFBIG to StorageTrouble.FILE_TOO_LARGE, OsConstants.ENOSPC to StorageTrouble.FULL)) {
            ShadowFileSystem.errors["ftruncate"] = errno
            target.openForWriting().use { assertEquals(trouble, storageTrouble { it.resize(5L shl 30) }) }
        }
        assertEquals("old content", file.readText())
    }

    @Test fun a_full_storage_a_file_size_limit_and_other_errors_are_told_apart() {
        val expected = mapOf(
            OsConstants.ENOSPC to StorageTrouble.FULL,
            OsConstants.EDQUOT to StorageTrouble.FULL,
            OsConstants.EFBIG to StorageTrouble.FILE_TOO_LARGE,
            OsConstants.ENOENT to StorageTrouble.GONE,
            OsConstants.ESTALE to StorageTrouble.GONE,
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
            target.openForWriting().use { assertFalse("but it promises nothing", it.sync()) }
        }
        ShadowFileSystem.errors.clear()
        target.openForWriting().use { assertTrue(it.sync()) }
    }

    @Test fun room_counts_what_overwriting_the_document_gives_back() {
        ShadowFileSystem.freeBytes = PHONE_RESERVE + 10 * MIB
        ShadowFileSystem.heldBytes = 30 * MIB
        target.openForWriting().use { assertEquals(PHONE_RESERVE + 40 * MIB, it.room(wanted = 35 * MIB)) }
        assertEquals("nothing is cleared while there is room", 0L, CacheClearing.asked)
    }

    @Test fun other_apps_caches_are_cleared_only_when_that_is_what_it_takes() {
        ShadowFileSystem.freeBytes = PHONE_RESERVE + 10 * MIB
        CacheClearing.freed = { ShadowFileSystem.freeBytes = PHONE_RESERVE + 50 * MIB }
        target.openForWriting().use { assertEquals(PHONE_RESERVE + 50 * MIB, it.room(wanted = 35 * MIB)) }
        assertEquals("Android adds a reserve of its own", 35 * MIB, CacheClearing.asked)
    }

    @Test fun a_storage_that_cannot_be_cleared_reports_what_it_has() {
        ShadowFileSystem.freeBytes = 10 * MIB
        CacheClearing.freed = { throw IOException("nothing to clear") }
        target.openForWriting().use { assertEquals(10 * MIB, it.room(wanted = 35 * MIB)) }
    }

    @Test fun a_provider_that_knows_no_volume_size_does_not_count_as_full() {
        ShadowFileSystem.freeBytes = 0
        target.openForWriting().use { assertTrue(it.spare()!! < 0) }
        ShadowFileSystem.volumeBlocks = 0
        repeat(2) {
            target.openForWriting().use {
                assertNull(it.room(wanted = MIB))
                assertNull(it.spare())
                assertNull(it.volume)
            }
            ShadowFileSystem.errors["fstatvfs"] = OsConstants.ENOSYS
        }
    }

    @Test fun a_download_leaves_a_reserve_on_the_phone_and_stops_when_others_have_used_up_half_of_it() {
        ShadowFileSystem.freeBytes = 10 * PHONE_RESERVE
        target.openForWriting().use {
            assertEquals(PHONE_RESERVE, it.reserve)
            assertEquals(10 * PHONE_RESERVE - PHONE_RESERVE / 2, it.spare())
        }
    }

    @Test fun a_card_of_its_own_can_be_filled_almost_completely() {
        Robolectric.setupContentProvider(Documents::class.java, "com.android.externalstorage.documents").file = file
        fun reserveOn(drive: String) = documentOn(drive).openForWriting().use { it.reserve }
        assertTrue(reserveOn("1234-ABCD") <= 4 * MIB)
        assertEquals(PHONE_RESERVE, reserveOn("primary"))
        assertEquals(PHONE_RESERVE, reserveOn("home"))
    }

    @Test fun documents_on_the_same_storage_can_be_told_from_those_on_another() {
        fun volume() = target.openForWriting().use { it.volume }
        val first = volume()
        ShadowFileSystem.freeBytes = 7 * MIB
        assertEquals(first, volume())
        ShadowFileSystem.volumeBlocks = 1_000
        assertNotEquals(first, volume())
    }

    @Test fun a_drive_that_is_full_before_the_file_has_its_size_gets_everything_back() {
        for (old in listOf("", "old content")) {
            file.writeText(old)
            ShadowFileSystem.roomToGrow = MIB
            target.openForWriting().use { assertEquals(StorageTrouble.FULL, storageTrouble { it.resize(5L shl 30) }) }
            assertEquals(old, file.readText())
        }
    }

    @Test fun a_document_says_whether_it_has_all_its_room_already() {
        ShadowFileSystem.heldBytes = 2 * MIB
        target.openForWriting().use {
            assertFalse("a sparse file", it.resize(3 * MIB))
            assertTrue(it.resize(2 * MIB))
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

    @Test fun a_document_that_was_there_when_the_download_began_and_is_not_now_was_moved_or_deleted() {
        target.secure()
        file.delete()
        assertEquals(StorageTrouble.GONE, storageTrouble { target.openForWriting() })
        // The access often ends together with the document.
        provider.onOpen = { throw SecurityException("no access") }
        assertEquals(StorageTrouble.GONE, storageTrouble { target.openForWriting() })
        provider.onOpen = { throw IllegalStateException("provider bug") }
        assertEquals("that says nothing about the document", StorageTrouble.NO_ACCESS, storageTrouble { target.openForWriting() })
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

    @Test fun a_deletion_that_worked_although_the_provider_calls_it_failed_counts() {
        // Android's provider does that on a memory card when the file system has run into an error.
        provider.onDelete = {
            file.delete()
            provider.onOpen = { throw SecurityException("access to a deleted document is revoked") }
            throw IllegalStateException("Failed to delete")
        }
        assertTrue(target.delete())
    }

    @Test fun losing_access_through_a_deletion_that_failed_does_not_count_as_deleted() {
        // Android's provider does that when the storage is so full that it cannot even note the deletion.
        provider.onDelete = {
            provider.onOpen = { throw SecurityException("no access") }
            throw IllegalStateException("Failed to delete")
        }
        assertFalse(target.delete())
        assertTrue(file.exists())
    }

    @Test fun a_provider_that_counts_no_links_is_asked_for_the_document_instead() {
        ShadowFileSystem.links = { 0 }
        provider.onDelete = {}
        assertFalse(target.delete())
        provider.onDelete = { file.delete() }
        assertTrue(target.delete())
    }

    @Test fun a_file_that_is_deleted_while_it_is_being_written_is_noticed_with_the_next_sync() {
        target.openForWriting().use {
            it.write("half a file".toByteArray(), 11, 0)
            assertTrue(it.sync())
            file.delete()
            it.write("half a file".toByteArray(), 11, 0)
            assertEquals(StorageTrouble.GONE, storageTrouble { it.sync() })
        }
        file.createNewFile()
        ShadowFileSystem.links = { 0 }
        target.openForWriting().use { assertTrue("a provider that counts no links", it.sync()) }
    }

    @Test fun an_open_file_shows_in_different_ways_that_it_is_deleted_and_not_every_error_means_that() {
        // Older versions of Android ask for the file by its name, which is not there any more.
        for ((errno, isDeleted) in listOf(OsConstants.ENOENT to true, OsConstants.ESTALE to true, OsConstants.EIO to false)) {
            target.openForWriting().use {
                ShadowFileSystem.errors["fstat"] = errno
                if (isDeleted) assertEquals(StorageTrouble.GONE, storageTrouble { it.sync() }) else assertTrue(it.sync())
                ShadowFileSystem.errors.clear()
            }
        }
        provider.onDelete = {
            ShadowFileSystem.errors["fstat"] = OsConstants.EIO
            throw IllegalStateException("Failed to delete")
        }
        assertFalse("the file is still there", target.delete())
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
        Robolectric.setupContentProvider(Documents::class.java, "com.android.externalstorage.documents").file = file
        file.delete()
        assertTrue(documentOn("1234-ABCD").exists())
        assertFalse(documentOn("1234-ABCD").delete())
        assertFalse("the phone's own storage is there", documentOn("primary").exists())
    }

    @Test fun nobody_knows_anything_about_a_file_while_its_storage_is_not_mounted() {
        file.delete()
        assertTrue(target.isStorageThere())
        assertFalse(target.exists())
        // After the phone was switched on, Android takes a moment to mount its own storage.
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_UNMOUNTED)
        assertFalse(target.isStorageThere())
        assertTrue(target.exists())
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        assertFalse("a card that is not in its slot", documentOn("1234-ABCD").isStorageThere())
    }

    @Test fun nobody_knows_anything_either_until_the_provider_has_found_the_storage() {
        val provider = Robolectric.setupContentProvider(Documents::class.java, "com.android.externalstorage.documents")
        provider.file = file
        shadowOf(context.getSystemService(StorageManager::class.java)).addStorageVolume(
            StorageVolumeBuilder("card", temporary.root, "card", Process.myUserHandle(), Environment.MEDIA_MOUNTED)
                .setFsUuid("1234-ABCD").build(),
        )
        for (drive in listOf("1234-ABCD", "primary")) {
            val target = documentOn(drive)
            assertTrue(target.isStorageThere())
            // Android calls a storage mounted some time before that.
            provider.onOpen = { throw FileNotFoundException("No root for $drive") }
            provider.onDelete = provider.onOpen
            assertFalse(target.isStorageThere())
            assertTrue("nobody can say that it is gone", target.exists())
            assertFalse(target.delete())
            provider.onOpen = {}
        }
        file.delete()
        assertTrue(documentOn("1234-ABCD").isStorageThere())
        assertFalse("now it is certain", documentOn("1234-ABCD").exists())
    }

    @Test fun a_waiting_download_can_ask_whether_the_rest_still_fits() {
        ShadowFileSystem.freeBytes = PHONE_RESERVE / 2 + 10 * MIB
        assertTrue(target.hasRoomFor(10 * MIB))
        CacheClearing.freed = { throw IOException("nothing to clear") }
        assertFalse(target.hasRoomFor(11 * MIB))
        CacheClearing.freed = { ShadowFileSystem.freeBytes = PHONE_RESERVE + 20 * MIB }
        assertTrue("Android drops some caches", target.hasRoomFor(20 * MIB))
        assertEquals(20 * MIB, CacheClearing.asked)
        assertEquals("closing after writing would need room itself", setOf("r"), provider.modes.toSet())

        ShadowFileSystem.volumeBlocks = 0
        assertTrue("a storage that does not say", target.hasRoomFor(1L shl 40))
        provider.onOpen = { throw SecurityException("no access") }
        assertTrue("the download itself will find out", target.hasRoomFor(1L shl 40))
    }

    @Test fun reads_the_name_the_document_really_has() {
        provider.displayName = "firmware (1).zip"
        assertEquals("firmware (1).zip", target.name())
        provider.displayName = null
        assertNull(target.name())
    }

    @Test fun a_provider_that_cannot_change_the_size_is_in_the_way_only_when_the_old_file_is_too_long() {
        ShadowFileSystem.errors["ftruncate"] = OsConstants.ENOSYS
        repeat(2) {
            target.openForWriting().use {
                it.resize(3)
                it.write("new".toByteArray(), 3, 0)
            }
            assertEquals("new", file.readText())
        }
        target.openForWriting().use { assertEquals(StorageTrouble.OTHER, storageTrouble { it.resize(2) }) }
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
        assertEquals(1L, target.size())
        file.delete()
        assertNull(target.size())
    }

    private fun documentOn(drive: String) =
        DocumentTarget(context, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "$drive:firmware.zip"))

    private fun storageTrouble(block: () -> Unit): StorageTrouble {
        val failure = assertThrows(DownloadFailedException::class.java) { block() }.failure
        return (failure as DownloadFailure.Storage).trouble
    }

    /** A documents provider with one file. */
    class Documents : ContentProvider() {
        lateinit var file: File
        var displayName: String? = null
        var onOpen: () -> Unit = {}
        val modes = mutableListOf<String>()
        var onDelete: () -> Unit = { if (!file.delete()) throw FileNotFoundException("no such document") }

        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            onOpen()
            modes += mode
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
        const val PHONE_RESERVE = 500 * MIB
        const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
