package com.shilapi.xcertplay.update

import android.content.Context
import android.net.Network
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import com.shilapi.xcertplay.CarPlayBackgroundSession
import java.io.File
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BackgroundUpdateWorkerTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val release = UpdateRelease(
        "v0.2.23-monjaro.2", "DiPlay-2.apk", "https://example.com/a", "https://example.com/s")
    private var found: () -> UpdateRelease? = { release }
    private var download: () -> File = { File("DiPlay-2.apk") }
    private var lookups = 0
    private var downloads = 0

    @Before fun install() {
        CarPlayBackgroundSession.clear()
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).versionName = "0.2.23-monjaro.1"
    }

    @After fun clear() {
        UpdateAvailability.clearAllForTest(context)
        ReadyUpdate.discard(context)
        ReadyUpdate.handledByDriver = null
    }

    private fun run(attempt: Int = 0, network: Network? = Mockito.mock(Network::class.java)): Result {
        val parameters = Mockito.mock(WorkerParameters::class.java)
        Mockito.`when`(parameters.runAttemptCount).thenReturn(attempt)
        return BackgroundUpdateWorker(context, parameters, updatesAvailable = true,
            internet = { network },
            lookup = { _, _ -> lookups++; found() },
            fetch = { _, _ -> downloads++; download() },
        ).doWork()
    }

    private fun report() = UpdateAvailability.report(context, System.currentTimeMillis())

    /** A finished download with the checksum file [ReadyUpdate.fetch] keeps beside it. */
    private fun finishedDownload(): File =
        File(context.cacheDir, "update/ready/release-${release.tagName}/${release.apkName}").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(1))
            File(parentFile, UpdateCatalog.CHECKSUMS_FILE).writeText("${UpdateChecksums.sha256Hex(this)}  $name\n")
        }

    @Test fun aNewReleaseIsSavedAndDownloaded() {
        assertEquals(Result.success(), run())

        assertEquals(release, UpdateAvailability.available(context, "0.2.23-monjaro.1"))
        assertEquals(1, downloads)
        assertTrue("lastResult=ready v0.2.23-monjaro.2" in report())
    }

    @Test fun aFailedDownloadIsRetriedWithoutAnotherCheck() {
        download = { throw IOException("connection lost") }
        assertEquals(Result.retry(), run())

        download = { File("DiPlay-2.apk") }
        assertEquals(Result.success(), run(attempt = 1))
        assertEquals(1, lookups)
        assertEquals(2, downloads)
    }

    @Test fun aRefusedReleaseIsNotDownloadedAgain() {
        download = { throw UpdateRejectedException("signed with a different key") }
        assertEquals(Result.success(), run())
        assertEquals(Result.success(), run())

        assertEquals(1, downloads)
        assertTrue("rejected=v0.2.23-monjaro.2" in report())
    }

    @Test fun aFileThatIsDamagedTwiceIsLeftAlone() {
        download = { throw UpdateDamagedException("DiPlay-2.apk") }
        assertEquals(Result.retry(), run())
        assertEquals(Result.success(), run(attempt = 1))
    }

    @Test fun aReadyDownloadIsNotRepeated() {
        finishedDownload()
        assertEquals(Result.success(), run())
        assertEquals(0, downloads)
    }

    @Test fun aWithdrawnReleaseRemovesItsDownload() {
        finishedDownload()
        UpdateAvailability.save(context, release)
        found = { null }
        assertEquals(Result.success(), run())

        assertNull(ReadyUpdate.find(context, release))
        assertNull(UpdateAvailability.available(context, "0.2.23-monjaro.1"))
    }

    @Test fun theDriversChoiceAndOwnDownloadAreRespected() {
        UpdateAvailability.saveAutoDownloadEnabled(context, false)
        assertEquals(Result.success(), run())
        assertEquals(release, UpdateAvailability.available(context, "0.2.23-monjaro.1"))

        UpdateAvailability.saveAutoDownloadEnabled(context, true)
        ReadyUpdate.handledByDriver = release.tagName
        assertEquals(Result.success(), run())
        assertEquals(0, downloads)
    }

    @Test fun withoutInternetItRetriesAndThenWaitsForTheNextCheck() {
        assertEquals(Result.retry(), run(network = null))
        assertEquals(Result.success(), run(attempt = 5, network = null))
        assertEquals(0, lookups)
        assertTrue("no validated network" in report())
    }
}
