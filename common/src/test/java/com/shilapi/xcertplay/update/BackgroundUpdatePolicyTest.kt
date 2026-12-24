package com.shilapi.xcertplay.update

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundUpdatePolicyTest {
    @Test fun anInactiveStoredSessionIsBusy() {
        assertTrue(BackgroundUpdatePolicy.connectionBusy(hasSession = true, active = false))
    }

    @Test fun aStableActiveSessionAllowsTheSmallMetadataCheck() {
        assertFalse(BackgroundUpdatePolicy.connectionBusy(hasSession = true, active = true))
    }

    @Test fun havingNoSessionDoesNotBlockTheCheck() {
        assertFalse(BackgroundUpdatePolicy.connectionBusy(hasSession = false, active = false))
    }

    @Test fun aReleaseIsDownloadedOnceAndOnlyWhenTheDriverAllowsIt() {
        val release = UpdateRelease("v0.2.23-monjaro.2", "DiPlay.apk", "https://example.com/a", "https://example.com/s")
        fun due(enabled: Boolean = true, found: UpdateRelease? = release, ready: File? = null, rejected: Boolean = false) =
            BackgroundUpdatePolicy.downloadDue(enabled, found, ready, rejected)

        assertTrue(due())
        assertFalse(due(enabled = false))
        assertFalse(due(found = null))
        assertFalse(due(ready = File("DiPlay.apk")))
        assertFalse(due(rejected = true))
    }
}
