package com.shilapi.xcertplay.update

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.shilapi.xcertplay.DiPlayActivity
import com.shilapi.xcertplay.host.R
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w900dp-h600dp-land")
class UpdatesDisabledTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @After fun tearDown() {
        DiPlayActivity.updatesAvailableForNewActivity = UpdateClient.UPDATES_AVAILABLE
        UpdateAvailability.clearAllForTest(context)
    }

    @Test fun updatesAvailableConstantIsOffByDefault() {
        assertFalse(UpdateClient.UPDATES_AVAILABLE)
    }

    @Test fun fetchTextAndDownloadNeverOpenConnectionsWhileUpdatesAreOff() {
        val opened = AtomicBoolean(false)
        try {
            UpdateClient.fetchText(
                url = "https://example.com/releases",
                accept = "application/vnd.github+json",
                userAgent = "DiPlay/test",
                openConnection = {
                    opened.set(true)
                    throw AssertionError("openConnection must not be called")
                },
            )
            throw AssertionError("expected IOException")
        } catch (_: IOException) {
            assertFalse(opened.get())
        }

        val destination = File(temporaryFolder.root, "update/DiPlay.apk")
        try {
            UpdateClient.download(
                url = "https://example.com/DiPlay.apk",
                destination = destination,
                openConnection = {
                    opened.set(true)
                    throw AssertionError("openConnection must not be called")
                },
            ) { _, _ -> }
            throw AssertionError("expected IOException")
        } catch (_: IOException) {
            assertFalse(opened.get())
            assertFalse(destination.exists())
        }
    }

    @Test fun releaseLookupReturnsNullWithoutOpeningAConnectionWhileUpdatesAreOff() {
        val opened = AtomicBoolean(false)
        val release = UpdateReleaseLookup.latest(
            installedVersion = "0.2.23",
            userAgent = "DiPlay/0.2.23",
            openConnection = {
                opened.set(true)
                throw AssertionError("openConnection must not be called")
            },
        )
        assertNull(release)
        assertFalse(opened.get())
    }

    @Test fun schedulerCancelsExistingWorkAndSchedulesNothingWhileUpdatesAreOff() {
        val manager = Mockito.mock(WorkManager::class.java)

        BackgroundUpdateScheduler.schedule(context, workManager = { manager })

        val calls = Mockito.mockingDetails(manager).invocations.map {
            it.method.name to it.arguments.firstOrNull()
        }
        assertEquals(
            listOf(
                "cancelUniqueWork" to BackgroundUpdateScheduler.PERIODIC_WORK,
                "cancelUniqueWork" to BackgroundUpdateScheduler.OPEN_WORK,
            ),
            calls,
        )
    }

    @Test fun schedulerEnqueuesBothWorksWhenFlagIsInjectedOn() {
        val manager = Mockito.mock(WorkManager::class.java)

        BackgroundUpdateScheduler.schedule(context, updatesAvailable = true, workManager = { manager })

        val calls = Mockito.mockingDetails(manager).invocations.map {
            it.method.name to it.arguments.firstOrNull()
        }
        assertEquals(
            listOf(
                "enqueueUniquePeriodicWork" to BackgroundUpdateScheduler.PERIODIC_WORK,
                "enqueueUniqueWork" to BackgroundUpdateScheduler.OPEN_WORK,
            ),
            calls,
        )
    }

    @Test fun backgroundWorkerSucceedsImmediatelyWithoutFetchingWhileUpdatesAreOff() {
        val worker = BackgroundUpdateWorker(context, Mockito.mock(WorkerParameters::class.java))

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        val report = UpdateAvailability.report(context, 10_000_000L)
        assertTrue(report.contains("lastSuccess=never"))
        assertTrue(report.contains("lastResult=none"))
    }

    @Test fun homeAndAboutHideAllUpdateUiAndIgnoreManualCheckOrDownloadWhileUpdatesAreOff() {
        val release = UpdateRelease(
            tagName = "v99.0.0",
            apkName = "DiPlay-v99.0.0.apk",
            apkUrl = "https://example.com/DiPlay.apk",
            checksumsUrl = "https://example.com/SHA256SUMS.txt",
            releaseNotes = "Upstream release",
        )
        UpdateAvailability.save(context, release)
        UpdateAvailability.saveOfferDialogEnabled(context, true)

        val homeController = Robolectric.buildActivity(
            DiPlayActivity::class.java,
            Intent(context, DiPlayActivity::class.java).putExtra("page", "home"),
        ).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val homeActivity = homeController.get()

        // No Home chip and no update offer dialog.
        assertFalse(
            descendants(homeActivity.window.decorView).filterIsInstance<TextView>()
                .any { it.text == homeActivity.getString(R.string.update_available_home) },
        )
        assertTrue(
            ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>()
                .none { shadowOf(it).title?.toString() == homeActivity.getString(R.string.update_available_home) },
        )

        // Manual check and download hooks are no-ops and never call latestReleaseSupplier.
        val supplierCalls = AtomicInteger(0)
        homeActivity.latestReleaseSupplier = {
            supplierCalls.incrementAndGet()
            release
        }
        ReflectionHelpers.setField(homeActivity, "updateRelease", release)
        ReflectionHelpers.callInstanceMethod<Unit>(homeActivity, "checkForUpdates")
        ReflectionHelpers.callInstanceMethod<Unit>(homeActivity, "downloadUpdate")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, supplierCalls.get())
        homeController.pause().stop().destroy()

        // About hides update row and both update switches.
        val state = Bundle().apply { putString("settings_category", "ABOUT") }
        val aboutController = Robolectric.buildActivity(
            DiPlayActivity::class.java,
            Intent(context, DiPlayActivity::class.java).putExtra("page", "settings"),
        ).create(state).start().resume()
        val aboutActivity = aboutController.get()
        val texts = descendants(aboutActivity.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }.toList()
        val switches = descendants(aboutActivity.window.decorView).filterIsInstance<Switch>().mapNotNull { it.contentDescription?.toString() }.toList()

        assertFalse(aboutActivity.getString(R.string.update_check) in texts)
        assertFalse(aboutActivity.getString(R.string.update_download) in texts)
        assertFalse(aboutActivity.getString(R.string.settings_background_update_checks) in switches)
        assertFalse(aboutActivity.getString(R.string.settings_update_offer_dialog) in switches)
        aboutController.pause().stop().destroy()
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            yieldAll(descendants(view.getChildAt(index)))
        }
    }
}
