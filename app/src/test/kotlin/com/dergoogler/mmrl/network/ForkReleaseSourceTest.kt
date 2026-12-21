package com.dergoogler.mmrl.network

import org.junit.Assert.assertEquals
import org.junit.Test

class ForkReleaseSourceTest {
    @Test fun rejectsDraftsAndInvalidTagsAndSortsVersions() {
        val releases = listOf(
            ForkRelease("v34355"), ForkRelease("v34360", prerelease = true),
            ForkRelease("v99999", draft = true), ForkRelease("v1.2.3"),
            ForkRelease("v34355"), ForkRelease("v999999999999999999"),
        )
        assertEquals(listOf(34360, 34355), ForkReleaseSource.toChangelogs(releases).map { it.versionCode })
    }
}
