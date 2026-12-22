package com.shilapi.xcertplay

import com.shilapi.xcertplay.MonjaroClusterMap.DisplayInfo
import com.shilapi.xcertplay.MonjaroClusterMap.Geometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MonjaroClusterMapTest {

    @Test
    fun hasClusterDisplayRequiresDisplay2AndNoFissionBg() {
        assertTrue(
            MonjaroClusterMap.hasClusterDisplay(
                listOf(
                    DisplayInfo(0, "Built-in Screen"),
                    DisplayInfo(2, "HDMI"),
                ),
            ),
        )
        assertFalse(
            MonjaroClusterMap.hasClusterDisplay(
                listOf(
                    DisplayInfo(0, "Built-in Screen"),
                    DisplayInfo(1, "Secondary"),
                ),
            ),
        )
        assertFalse(
            MonjaroClusterMap.hasClusterDisplay(
                listOf(
                    DisplayInfo(0, "Built-in Screen"),
                    DisplayInfo(2, "HDMI"),
                    DisplayInfo(3, "byd_fission_bg_0"),
                ),
            ),
        )
        assertTrue(
            MonjaroClusterMap.hasClusterDisplay(
                listOf(DisplayInfo(2, null)),
            ),
        )
    }

    @Test
    fun clampHudGeometryUsesStripBoundsAndTopOffset720() {
        // Default G3.2 HUD window: x=0, y=0, w=290, h=190 inside 728x190 strip at y=720.
        assertEquals(
            Geometry(x = 0, y = 720, width = 290, height = 190),
            MonjaroClusterMap.clampHudGeometry(
                x = MonjaroClusterMapSettings.DEFAULT_X,
                y = MonjaroClusterMapSettings.DEFAULT_Y,
                width = MonjaroClusterMapSettings.DEFAULT_W,
                height = MonjaroClusterMapSettings.DEFAULT_H,
            ),
        )

        // Position within strip stays exact with y offset by 720.
        assertEquals(
            Geometry(x = 120, y = 760, width = 200, height = 100),
            MonjaroClusterMap.clampHudGeometry(x = 120, y = 40, width = 200, height = 100),
        )

        // X and Y clamp so the window never spills past 728x190.
        assertEquals(
            Geometry(x = 728 - 290, y = 720 + (190 - 120), width = 290, height = 120),
            MonjaroClusterMap.clampHudGeometry(x = 999, y = 500, width = 290, height = 120),
        )

        // Oversized width and height clamp to full strip and force x=0, y=720.
        assertEquals(
            Geometry(x = 0, y = 720, width = 728, height = 190),
            MonjaroClusterMap.clampHudGeometry(x = 50, y = 50, width = 1000, height = 400),
        )

        // Zero/negative dimensions and offsets clamp to minimum valid values.
        assertEquals(
            Geometry(x = 0, y = 720, width = 1, height = 1),
            MonjaroClusterMap.clampHudGeometry(x = -20, y = -10, width = 0, height = -5),
        )
    }

    @Test
    fun windowGeometrySwitchesBetweenDriverScreenAndHudStrip() {
        assertEquals(
            Geometry(x = 0, y = 0, width = 1920, height = 720),
            MonjaroClusterMap.windowGeometry(hudTarget = false, x = 100, y = 20, width = 290, height = 190),
        )
        assertEquals(
            Geometry(x = 100, y = 740, width = 290, height = 150),
            MonjaroClusterMap.windowGeometry(hudTarget = true, x = 100, y = 20, width = 290, height = 150),
        )
    }

    @Test
    fun broadcastActionMatchesDriverScreenAndHudTargets() {
        assertEquals("hud.AAMAP_SHOWN", MonjaroClusterMap.broadcastAction(shown = true, hudTarget = false))
        assertEquals("hud.AAMAP_END", MonjaroClusterMap.broadcastAction(shown = false, hudTarget = false))
        assertEquals("hud.AAMAP_HUD_SHOWN", MonjaroClusterMap.broadcastAction(shown = true, hudTarget = true))
        assertEquals("hud.AAMAP_HUD_END", MonjaroClusterMap.broadcastAction(shown = false, hudTarget = true))
    }

    @Test
    fun computeHudCropAppliesFillContainZoomAndPan() {
        // 290x190 is narrower than 8:3 (2.6667), so fill expands X and contain shrinks Y.
        val fill = MonjaroClusterMap.computeHudCrop(
            viewWidth = 290,
            viewHeight = 190,
            fitContain = false,
            zoomPercent = 250,
            panXPercent = 0,
            panYPercent = 25,
        )
        assertEquals((1920f / 720f) / (290f / 190f) * 2.5f, fill.scaleX, 0.001f)
        assertEquals(2.5f, fill.scaleY, 0.001f)
        assertEquals(0f, fill.translateX, 0.001f)
        assertEquals(47.5f, fill.translateY, 0.001f)

        val contain = MonjaroClusterMap.computeHudCrop(
            viewWidth = 290,
            viewHeight = 190,
            fitContain = true,
            zoomPercent = 100,
            panXPercent = -10,
            panYPercent = 0,
        )
        assertEquals(1f, contain.scaleX, 0.001f)
        assertEquals((290f / 190f) / (1920f / 720f), contain.scaleY, 0.001f)
        assertEquals(-29f, contain.translateX, 0.001f)
        assertEquals(0f, contain.translateY, 0.001f)

        // Zoom is clamped to 100..400 %.
        val clampedHigh = MonjaroClusterMap.computeHudCrop(728, 190, fitContain = false, zoomPercent = 900, panXPercent = 0, panYPercent = 0)
        assertEquals(4f, clampedHigh.scaleX, 0.001f)
        val clampedLow = MonjaroClusterMap.computeHudCrop(728, 190, fitContain = false, zoomPercent = 20, panXPercent = 0, panYPercent = 0)
        assertEquals(1f, clampedLow.scaleX, 0.001f)
    }

    @Test
    fun shouldEnableClusterMapOnceRunsOnlyOnceOnMonjaroWithOverlayPermission() {
        assertTrue(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = true,
                alreadyApplied = false,
                currentlyEnabled = false,
            ),
        )
        assertFalse(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = false,
                canDrawOverlays = true,
                alreadyApplied = false,
                currentlyEnabled = false,
            ),
        )
        assertFalse(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = false,
                alreadyApplied = false,
                currentlyEnabled = false,
            ),
        )
        assertFalse(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = true,
                alreadyApplied = true,
                currentlyEnabled = false,
            ),
        )
        assertFalse(
            MonjaroClusterMapSettings.shouldEnableClusterMapOnce(
                monjaro = true,
                canDrawOverlays = true,
                alreadyApplied = false,
                currentlyEnabled = true,
            ),
        )
    }
}
