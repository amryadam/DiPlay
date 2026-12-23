// SPDX-License-Identifier: AGPL-3.0-only
package com.shilapi.xcertplay

import android.app.AlertDialog
import android.content.Context
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import com.shilapi.xcertplay.host.R
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33], qualifiers = "en", manifest = Config.NONE)
class CarBrandBadgePickerTest {

    @Test fun eachBadgeSendsItsPackagedIconToTheIphone() {
        val activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        activity.setTheme(android.R.style.Theme_Material_NoActionBar)
        fun defaultIconBytes(): ByteArray =
            CarPlayHostActivity::class.java.getDeclaredMethod("defaultAirPlayIconBytes")
                .apply { isAccessible = true }.invoke(activity) as ByteArray
        for (badge in CarBrandBadge.entries) {
            AirPlayPersistence.saveCarBrand(activity, badge.key)
            assertArrayEquals(
                activity.resources.openRawResource(badge.iconRawRes).use { it.readBytes() },
                defaultIconBytes(),
            )
        }
        // Unknown stored keys fall back to the default BYD icon.
        AirPlayPersistence.saveCarBrand(activity, "mystery")
        assertArrayEquals(
            activity.resources.openRawResource(CarBrandBadge.DEFAULT.iconRawRes).use { it.readBytes() },
            defaultIconBytes(),
        )
    }

    @Test fun pickingABadgeKeepsANameTheUserTyped() {
        val activity = newHome()
        AirPlayPersistence.saveCarBrand(activity, CarBrandBadge.DEFAULT.key)
        AirPlayPersistence.saveOemLabel(activity, "Seal")
        brandButton(activity).performClick()
        val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        dialog.listView.performItemClick(
            null,
            CarBrandBadge.DENZA.ordinal,
            dialog.listView.adapter.getItemId(CarBrandBadge.DENZA.ordinal),
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Seal", AirPlayPersistence.loadOemLabel(activity))
        assertEquals(CarBrandBadge.DENZA.key, AirPlayPersistence.loadCarBrand(activity))
    }

    @Test fun savingWithoutChangingTheSelectionKeepsTheCustomImage() {
        val activity = newHome()
        try {
            AirPlayPersistence.saveCarBrand(activity, CarBrandBadge.DEFAULT.key)
            AirPlayPersistence.saveCustomAirPlayIcon(activity, byteArrayOf(1, 2, 3, 4))
            brandButton(activity).performClick()
            val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            // Nothing selected differently; just confirm.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertNotNull(AirPlayPersistence.loadCustomAirPlayIconFile(activity))
            assertEquals(CarBrandBadge.DEFAULT.key, AirPlayPersistence.loadCarBrand(activity))
        } finally {
            AirPlayPersistence.clearCustomAirPlayIcon(activity)
        }
    }

    @Test fun pickingABadgeUpdatesTheDefaultNameWithTheLocalizedBadgeName() {
        val activity = newHome()
        try {
            AirPlayPersistence.saveCarBrand(activity, CarBrandBadge.DEFAULT.key)
            AirPlayPersistence.saveOemLabel(activity, AirPlayPersistence.DEFAULT_OEM_LABEL)
            brandButton(activity).performClick()
            val dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
            dialog.listView.performItemClick(
                null,
                CarBrandBadge.YANGWANG.ordinal,
                dialog.listView.adapter.getItemId(CarBrandBadge.YANGWANG.ordinal),
            )
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(
                activity.getString(R.string.settings_car_brand_yangwang),
                AirPlayPersistence.loadOemLabel(activity),
            )
            assertTrue(AirPlayPersistence.loadCustomAirPlayIconFile(activity) == null)
        } finally {
            AirPlayPersistence.saveOemLabel(activity, AirPlayPersistence.DEFAULT_OEM_LABEL)
        }
    }

    @After fun resetBuild() {
        ShadowBuild.setProduct("robolectric")
        ShadowBuild.setDevice("robolectric")
        ShadowBuild.setModel("robolectric")
    }

    @Test fun monjaroDefaultLabelFlowsThroughCarButtonResetAndBrandPicker() {
        ShadowBuild.setProduct("kx11_high")
        val activity = newHome()
        activity.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        AirPlayPersistence.clearCustomAirPlayIcon(activity)

        // Fresh KX11 install shows "GEELY" and does not show the reset button.
        val initialButtons = carButtons(activity)
        val namePrefix = activity.getString(R.string.car_button_name)
        assertTrue(initialButtons.any { it.text.toString() == "$namePrefix · GEELY" })
        assertNull(resetButton(activity))

        // Picking another badge while still on the default "GEELY" updates to that badge's name.
        brandButton(activity).performClick()
        var dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        dialog.listView.performItemClick(
            null,
            CarBrandBadge.YANGWANG.ordinal,
            dialog.listView.adapter.getItemId(CarBrandBadge.YANGWANG.ordinal),
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            activity.getString(R.string.settings_car_brand_yangwang),
            AirPlayPersistence.loadOemLabel(activity),
        )

        // Picking DEFAULT again sets the label back to "GEELY" via badgeName(DEFAULT).
        brandButton(activity).performClick()
        dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        dialog.listView.performItemClick(
            null,
            CarBrandBadge.DEFAULT.ordinal,
            dialog.listView.adapter.getItemId(CarBrandBadge.DEFAULT.ordinal),
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("GEELY", AirPlayPersistence.loadOemLabel(activity))

        // A custom name shows the reset button, and reset restores "GEELY".
        AirPlayPersistence.saveOemLabel(activity, "Monjaro")
        val reset = resetButton(activity)
        assertNotNull(reset)
        reset!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("GEELY", AirPlayPersistence.loadOemLabel(activity))
        assertNull(resetButton(activity))

        // A driver-typed name stays untouched when picking a badge on KX11.
        AirPlayPersistence.saveOemLabel(activity, "My KX11")
        brandButton(activity).performClick()
        dialog = requireNotNull(ShadowAlertDialog.getLatestAlertDialog())
        dialog.listView.performItemClick(
            null,
            CarBrandBadge.DENZA.ordinal,
            dialog.listView.adapter.getItemId(CarBrandBadge.DENZA.ordinal),
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("My KX11", AirPlayPersistence.loadOemLabel(activity))
    }

    @Test fun theDefaultBadgeIsGeelyOnTheMonjaroAndBydElsewhere() {
        val activity = Robolectric.buildActivity(CarPlayHostActivity::class.java).get()
        activity.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        AirPlayPersistence.clearCustomAirPlayIcon(activity)
        fun raw(id: Int) = activity.resources.openRawResource(id).use { it.readBytes() }
        fun sent() = (CarPlayHostActivity::class.java.getDeclaredMethod("loadAirPlayIcon")
            .apply { isAccessible = true }.invoke(activity) as com.shilapi.xcertplay.airplay.AirPlayIcon)

        assertArrayEquals(raw(R.raw.ic_car_home), sent().data)
        assertEquals("Default (BYD)", activity.getString(CarBrandBadge.DEFAULT.labelRes))

        ShadowBuild.setProduct("kx11_high")
        // Sent as packaged: already the square CarPlay needs, no larger than the iPhone takes.
        assertArrayEquals(raw(R.raw.ic_car_geely), sent().data)
        assertEquals("Default (Geely)", activity.getString(CarBrandBadge.DEFAULT.labelRes))
        assertEquals(R.raw.ic_car_denza, CarBrandBadge.DENZA.iconRawRes)
        assertTrue(brandButton(newHome()).text.endsWith("Default (Geely)"))
    }

    @Test fun nonMonjaroCarButtonResetUsesBydDefault() {
        val activity = newHome()
        activity.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        AirPlayPersistence.clearCustomAirPlayIcon(activity)

        val namePrefix = activity.getString(R.string.car_button_name)
        assertTrue(carButtons(activity).any { it.text.toString() == "$namePrefix · BYD" })
        assertNull(resetButton(activity))

        AirPlayPersistence.saveOemLabel(activity, "Custom")
        val reset = resetButton(activity)
        assertNotNull(reset)
        reset!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("BYD", AirPlayPersistence.loadOemLabel(activity))
        assertFalse(carButtons(activity).any { it.text.toString() == activity.getString(R.string.settings_car_brand_reset) })
    }

    private fun newHome(): DiPlayActivity {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        activity.setTheme(android.R.style.Theme_Material_NoActionBar)
        return activity
    }

    private fun carButtons(activity: DiPlayActivity): List<Button> {
        val controls = LinearLayout(activity)
        DiPlayActivity::class.java.getDeclaredMethod("carButtonControls", LinearLayout::class.java)
            .apply { isAccessible = true }.invoke(activity, controls)
        return (0 until controls.childCount)
            .map { controls.getChildAt(it) }
            .filterIsInstance<Button>()
    }

    private fun brandButton(activity: DiPlayActivity): Button {
        val title = activity.getString(R.string.settings_car_brand_title)
        return carButtons(activity).single { it.text.startsWith(title) }
    }

    private fun resetButton(activity: DiPlayActivity): Button? {
        val title = activity.getString(R.string.settings_car_brand_reset)
        return carButtons(activity).firstOrNull { it.text.toString() == title }
    }
}
