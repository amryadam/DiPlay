package com.shilapi.xcertplay

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-w600dp-h700dp")
class MonjaroCallSettingsVisibilityTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<DiPlayActivity>? = null

    @Before
    fun setUp() {
        resetBuild()
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        CarPlayBackgroundSession.clear()
        resetBuild()
    }

    private fun resetBuild() {
        ShadowBuild.setProduct("robolectric")
        ShadowBuild.setDevice("robolectric")
        ShadowBuild.setModel("robolectric")
    }

    @Test
    fun carCallLinkDropSwitchIsAbsentOnOtherCars() {
        val screen = openAdvancedSettings()
        val labels = switches(screen).mapNotNull { it.contentDescription?.toString() }

        assertTrue(
            "Sanity check: car_music_link_drop should render in this section",
            labels.contains(screen.getString(R.string.settings_car_music_link_drop)),
        )
        assertFalse(
            "settings_monjaro_car_call_link_drop must be hidden on non-Monjaro cars",
            labels.contains(screen.getString(R.string.settings_monjaro_car_call_link_drop)),
        )
        assertFalse(
            "settings_monjaro_call_mode must be hidden on non-Monjaro cars",
            labels.contains(screen.getString(R.string.settings_monjaro_call_mode)),
        )
    }

    @Test
    fun carCallLinkDropSwitchIsShownOnMonjaroKx11() {
        ShadowBuild.setProduct("kx11_high")
        val screen = openAdvancedSettings()
        val labels = switches(screen).mapNotNull { it.contentDescription?.toString() }

        assertTrue(labels.contains(screen.getString(R.string.settings_monjaro_car_call_link_drop)))
        assertTrue(labels.contains(screen.getString(R.string.settings_monjaro_call_mode)))
    }

    private fun openAdvancedSettings(): DiPlayActivity {
        val built = Robolectric.buildActivity(
            DiPlayActivity::class.java,
            Intent(context, DiPlayActivity::class.java).putExtra("page", "settings"),
        ).setup()
        controller = built
        val screen = built.get()
        ReflectionHelpers.setField(screen, "settingsCategory", SettingsCategory.ADVANCED)
        ReflectionHelpers.callInstanceMethod<Unit>(screen, "render")
        return screen
    }

    private fun switches(screen: DiPlayActivity): List<Switch> =
        descendants(screen.window.decorView).filterIsInstance<Switch>().toList()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                yieldAll(descendants(view.getChildAt(index)))
            }
        }
    }
}
