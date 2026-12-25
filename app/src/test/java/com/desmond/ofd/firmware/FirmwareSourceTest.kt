package com.desmond.ofd.firmware

import org.junit.Assert.assertEquals
import org.junit.Test

class FirmwareSourceTest {

    @Test fun accepts_firmware_only_from_the_servers_that_carry_it() {
        val accepted = listOf(
            "https://component-ota-eu.allawnos.com/downloadCheck?id=test",
            "https://gauss-compotaauto-c-cn.allawnfs.com/component-ota/file.zip?Signature=test",
            "https://android.googleapis.com/packages/ota-api/package/test.zip",
        )
        val refused = listOf(
            // Anyone can rent storage here and put any file there.
            "https://storage.googleapis.com/x/y.zip",
            "https://firebasestorage.googleapis.com/x/y.zip",
            "https://android.googleapis.com.example.org/file.zip",
            "http://android.googleapis.com/file.zip",
        )
        for (url in accepted) assertEquals(url, true, isFirmwareDownloadUrl(url))
        for (url in refused) assertEquals(url, false, isFirmwareDownloadUrl(url))
    }
}
