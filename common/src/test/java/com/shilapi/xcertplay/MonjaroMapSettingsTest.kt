package com.shilapi.xcertplay

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.display.DisplayManager
import android.os.Looper
import android.provider.Settings
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.util.ReflectionHelpers

/** The driver-screen map's switch and its "display over other apps" permission on the KX11. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-w600dp-h700dp", manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MonjaroMapSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var activity: ActivityController<DiPlayActivity>
    private lateinit var screen: DiPlayActivity
    private lateinit var session: CarPlayController
    private val displays = mutableListOf<Int>()
    private var stopped = false

    @Before fun setUp() {
        for (name in listOf("xcertplay_airplay", "diplay")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        app.getSharedPreferences("diplay", Context.MODE_PRIVATE).edit().putBoolean("notification_asked", true).commit()
        ShadowSettings.setCanDrawOverlays(false)
        PendingReconnect.clear()
        CarPlayBackgroundSession.clear()
        activity = Robolectric.buildActivity(DiPlayActivity::class.java)
        screen = activity.get()
        screen.setTheme(android.R.style.Theme_Material_NoActionBar)
        activity.setup().visible()
        ReflectionHelpers.setField(screen, "setupError", null)
        AirPlayPersistence.saveWirelessEnabled(screen, false)
        repeat(2) { displays += ShadowDisplayManager.addDisplay("w1920dp-h720dp-mdpi") }
        assertEquals(2, displays.last())
        shadowOf(app.getSystemService(DisplayManager::class.java).getDisplay(2)).setName("HDMI")
        ShadowBuild.setProduct("kx11_high")
        session = mock(CarPlayController::class.java)
        CarPlayBackgroundSession.store(session, mock(AndroidMediaSink::class.java), 800, 480,
            this, CarPlaySessionDisplay(800, 480, Surface.ROTATION_0, false, false, 800, 480)) { done ->
            stopped = true
            CarPlayBackgroundSession.clear(session)
            done()
        }
        CarPlayBackgroundSession.active = true
        while (shadowOf(screen).nextStartedActivity != null) Unit
    }

    @After fun tearDown() {
        ShadowAlertDialog.getLatestAlertDialog()?.dismiss()
        ShadowBuild.setProduct("robolectric")
        ShadowSettings.setCanDrawOverlays(false)
        CarPlayBackgroundSession.clear()
        PendingReconnect.clear()
        activity.pause().stop().destroy()
        MonjaroClusterMap.release()
        displays.forEach(ShadowDisplayManager::removeDisplay)
        for (name in listOf("xcertplay_airplay", "diplay")) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun theSettingsSwitchAsksForThePermissionBeforeItTouchesTheSession() {
        open(SettingsCategory.ADVANCED)
        permissionComesFirst { map() }
    }

    @Test fun theSetupGuidesSwitchAsksForThePermissionBeforeItTouchesTheSession() {
        ReflectionHelpers.setField(screen, "page", "setup")
        val step = LinearLayout(screen)
        permissionComesFirst {
            step.removeAllViews()
            ReflectionHelpers.callInstanceMethod<Unit>(screen, "setupFeaturesStep",
                ReflectionHelpers.ClassParameter.from(LinearLayout::class.java, step))
            views(step).filterIsInstance<Switch>().single { it.contentDescription == mapTitle() }
        }
    }

    private fun permissionComesFirst(switch: () -> Switch) {
        val before = ShadowAlertDialog.getLatestAlertDialog()
        switch().performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("no reconnect question", before, ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, shadowOf(screen).nextStartedActivity?.action)
        assertFalse(stopped)
        assertFalse(PendingReconnect.isPending(session))
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(screen))

        // Back without the permission: nothing changed.
        activity.pause().resume()
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(screen))
        assertFalse(switch().isChecked)
        assertFalse(PendingReconnect.isPending(session))

        // Back with it: the map is on for the next connection, and the running session goes on.
        switch().performClick()
        ShadowSettings.setCanDrawOverlays(true)
        activity.pause().resume()
        assertTrue(AirPlayPersistence.loadClusterMapEnabled(screen))
        assertTrue(switch().isChecked)
        assertTrue(PendingReconnect.isPending(session))
        assertFalse(stopped)
    }

    @Test fun thePermissionButtonShowsWhileThePermissionIsMissingAndTurnsTheMapOn() {
        open(SettingsCategory.ADVANCED)
        val title = screen.getString(R.string.settings_monjaro_cluster_map_overlay_grant)
        fun button() = views(screen.window.decorView).filterIsInstance<Button>().firstOrNull { it.text.toString() == title }
        requireNotNull(button()).performClick()
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, shadowOf(screen).nextStartedActivity?.action)
        ShadowSettings.setCanDrawOverlays(true)
        activity.pause().resume()
        assertTrue(AirPlayPersistence.loadClusterMapEnabled(screen))
        assertNull(button())
        // Where the map shows changes the stream, so the choice says when it applies.
        assertTrue(texts().contains(screen.getString(R.string.settings_monjaro_cluster_map_target_note)))
    }

    @Test fun withThePermissionTheSwitchStillAsksBeforeItReconnects() {
        ShadowSettings.setCanDrawOverlays(true)
        AirPlayPersistence.saveClusterMapEnabled(screen, true)
        open(SettingsCategory.ADVANCED)
        map().performClick()
        assertFalse(stopped)
        assertTrue(AirPlayPersistence.loadClusterMapEnabled(screen))
        requireNotNull(ShadowAlertDialog.getLatestAlertDialog()).getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(stopped)
        assertFalse(AirPlayPersistence.loadClusterMapEnabled(screen))
    }

    @Test fun theFingerCountNamesEveryGestureOnTheMonjaroOnly() {
        val all = screen.getString(R.string.settings_monjaro_gesture_fingers_label)
        val quickMenu = screen.getString(R.string.settings_gesture_fingers_label)
        fun shown(label: String) = SettingsCategory.entries.any { category ->
            open(category)
            texts().any { it.contains(label) }
        }
        assertTrue(shown(all))
        assertFalse(shown(quickMenu))
        ShadowBuild.setProduct("robolectric")
        assertTrue(shown(quickMenu))
        assertFalse(shown(all))
    }

    /** Compact, full and RTL pictures of the setup guide's card at 1.5x text size, for a look by eye. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun thePermissionButtonAndHintRenderAtLargeFonts() {
        ReflectionHelpers.setField(screen, "page", "settings")
        for ((name, widthDp, language) in listOf(Triple("compact-ru", 320, "ru-RU"), Triple("full-en", 960, "en-US"),
            Triple("compact-ar-rtl", 320, "ar-SA"))) {
            val locale = Locale.forLanguageTag(language)
            val config = Configuration(screen.resources.configuration).apply {
                fontScale = 1.5f
                setLocale(locale)
                setLayoutDirection(locale)
            }
            @Suppress("DEPRECATION")
            screen.resources.updateConfiguration(config, screen.resources.displayMetrics)
            val page = LinearLayout(screen).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = if (language.startsWith("ar")) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            }
            ReflectionHelpers.callInstanceMethod<Unit>(screen, "setupFeaturesStep",
                ReflectionHelpers.ClassParameter.from(LinearLayout::class.java, page))
            val width = (widthDp * screen.resources.displayMetrics.density).toInt()
            page.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            page.layout(0, 0, width, page.measuredHeight)
            val grant = views(page).filterIsInstance<Button>()
                .single { it.text.toString() == screen.getString(R.string.settings_monjaro_cluster_map_overlay_grant) }
            assertTrue(grant.width in 1..width && grant.height > 0)
            val bitmap = Bitmap.createBitmap(width, page.measuredHeight, Bitmap.Config.ARGB_8888)
            page.draw(Canvas(bitmap))
            val directory = File("build/reports/monjaro-map-permission-ui").apply { mkdirs() }
            FileOutputStream(File(directory, "$name.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    private fun open(category: SettingsCategory) {
        ReflectionHelpers.setField(screen, "page", "settings")
        ReflectionHelpers.setField(screen, "settingsCategory", category)
        ReflectionHelpers.callInstanceMethod<Unit>(screen, "render")
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun mapTitle() = screen.getString(R.string.carplay_map_on_instrument_cluster_experimental)
    private fun map() = views(screen.window.decorView).filterIsInstance<Switch>().single { it.contentDescription == mapTitle() }
    private fun texts() = views(screen.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }.toList()

    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(views(view.getChildAt(index)))
    }
}
