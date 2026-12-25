package com.desmond.ofd.firmware

import org.junit.Assert.assertEquals
import org.junit.Test

class FirmwareSourceTest {

    @Test fun accepts_firmware_only_from_the_servers_that_carry_it() {
        val accepted = listOf(
            "https://component-ota-cn.allawntech.com/downloadCheck?c=1&p=2",
            "https://component-ota-eu.allawnos.com/downloadCheck?id=test",
            "https://gauss-compotaauto-c-cn.allawnfs.com/component-ota/file.zip?Signature=test",
            "https://android.googleapis.com/packages/ota-api/package/test.zip",
        )
        val refused = listOf(
            // Anyone can rent storage here and put any file there.
            "https://storage.googleapis.com/x/y.zip",
            "https://firebasestorage.googleapis.com/x/y.zip",
            "https://android.googleapis.com.example.org/file.zip",
            "https://evil-allawnfs.com/a/file.zip",
            "http://android.googleapis.com/file.zip",
            // A changelog on a firmware server is not a package.
            "https://gauss-compotacostauto-cn.allawnfs.com/component-ota/26/12/09/changelog.html",
            "/relative/path.zip",
            "",
            null,
        )
        for (url in accepted) assertEquals(url, true, isFirmwareDownloadUrl(url))
        for (url in refused) assertEquals(url, false, isFirmwareDownloadUrl(url))
    }
}
