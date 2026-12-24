package com.shilapi.xcertplay

import android.app.AlertDialog
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.update.ReadyUpdate
import com.shilapi.xcertplay.update.UpdateAvailability
import com.shilapi.xcertplay.update.UpdateClient
import com.shilapi.xcertplay.update.UpdateRelease
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** What the driver sees after the background worker has downloaded and verified an update. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-w900dp-h600dp-land")
class ReadyUpdateUiTest {
    private val application: Application = RuntimeEnvironment.getApplication()
    private val release = UpdateRelease("v99.0.0-monjaro.2", "DiPlay-2.apk", "https://example.com/a", "https://example.com/s")

    @Before fun enableUpdates() {
        DiPlayActivity.updatesAvailableForNewActivity = true
        UpdateAvailability.save(application, release)
    }

    @After fun clear() {
        DiPlayActivity.updatesAvailableForNewActivity = UpdateClient.UPDATES_AVAILABLE
        UpdateAvailability.clearAllForTest(application)
        ReadyUpdate.discard(application)
    }

    /** Puts a verified download where [ReadyUpdate.fetch] leaves it. */
    private fun downloaded(): File = File(application.cacheDir, "update/ready/release-${release.tagName}/${release.apkName}")
        .apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }

    private fun withHome(test: (DiPlayActivity) -> Unit) {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).setup()
        test(controller.get())
        controller.pause().stop().destroy()
    }

    @Test fun homeSaysUpdateReadyAndOpensInstall() {
        val file = downloaded()
        withHome { activity ->
            assertFalse(shows(activity, activity.getString(R.string.update_available_home)))
            tap(activity, activity.getString(R.string.update_ready_home))

            assertTrue(shows(activity, activity.getString(R.string.update_install, release.tagName)))
            assertFalse(shows(activity, activity.getString(R.string.update_download)))
            assertEquals(file, ReflectionHelpers.getField<File>(activity, "updateFile"))
        }
    }

    @Test fun aDownloadThatFinishedInTheBackgroundShowsWhenHomeReturns() {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java).setup()
        val activity = controller.get()
        assertTrue(shows(activity, activity.getString(R.string.update_available_home)))

        controller.pause().stop()
        downloaded()
        controller.start().resume()

        assertTrue(shows(activity, activity.getString(R.string.update_ready_home)))
        controller.pause().stop().destroy()
    }

    @Test fun aClearedDownloadGoesBackToTheDownloadButton() {
        downloaded()
        withHome { activity ->
            tap(activity, activity.getString(R.string.update_ready_home))
            ReadyUpdate.discard(application)
            tap(activity, activity.getString(R.string.update_install, release.tagName))

            assertTrue(shows(activity, activity.getString(R.string.update_download)))
            assertFalse(shows(activity, activity.getString(R.string.update_install, release.tagName)))
        }
    }

    @Test fun aDamagedDownloadIsNotInstalledAndIsOfferedForDownloadAgain() {
        val file = downloaded()
        File(file.parentFile, "SHA256SUMS.txt").writeText("${"0".repeat(64)}  ${file.name}\n")
        withHome { activity ->
            activity.updateInstallWorker = { it.run() }
            tap(activity, activity.getString(R.string.update_ready_home))
            tap(activity, activity.getString(R.string.update_install, release.tagName))

            assertTrue(shows(activity, activity.getString(R.string.update_download)))
            assertFalse(file.exists())
        }
    }

    @Test fun theDialogOffersToInstallAFinishedDownloadOnce() {
        UpdateAvailability.saveOfferDialogEnabled(application, true)
        downloaded()
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent(application, DiPlayActivity::class.java).putExtra("page", "home")).setup()
        val activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val offer = ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>()
            .single { shadowOf(it).title?.toString() == activity.getString(R.string.update_ready_home) }
        offer.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(shows(activity, activity.getString(R.string.update_install, release.tagName)))
        assertEquals("READY", ReflectionHelpers.getField<Any>(activity, "updateStage").toString())
        assertFalse(UpdateAvailability.shouldPrompt(application, release))
        controller.pause().stop().destroy()
    }

    @Test fun aboutTurnsAutomaticDownloadsOff() = withHome { activity ->
        tap(activity, activity.getString(R.string.update_available_home))
        val title = activity.getString(R.string.settings_update_auto_download)
        val toggle = descendants(activity.window.decorView).filterIsInstance<Switch>()
            .single { it.contentDescription?.toString() == title }
        assertTrue(toggle.isChecked)

        toggle.performClick()

        assertFalse(UpdateAvailability.autoDownloadEnabled(application))
    }

    private fun texts(activity: DiPlayActivity) = descendants(activity.window.decorView).filterIsInstance<TextView>()
    private fun shows(activity: DiPlayActivity, text: String) = texts(activity).any { it.text.toString() == text }
    private fun tap(activity: DiPlayActivity, text: String) {
        texts(activity).single { it.text.toString() == text }.performClick()
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
