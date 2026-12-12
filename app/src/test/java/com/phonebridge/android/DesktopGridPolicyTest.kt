package com.phonebridge.android

import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopGridPolicyTest {
    @Test fun compactSquareCoverKeepsTwoTouchFriendlyColumns() {
        assertEquals(2, DesktopGridPolicy.calculateAppColumns(720, 748, 3f))
    }

    @Test fun narrowPortraitPhoneUsesThreeColumns() {
        assertEquals(3, DesktopGridPolicy.calculateAppColumns(1440, 3040, 3f))
    }

    @Test fun mediumPortraitDisplayUsesFourColumns() {
        assertEquals(4, DesktopGridPolicy.calculateAppColumns(1200, 2400, 2f))
    }

    @Test fun widePortraitDisplayUsesFiveColumns() {
        assertEquals(5, DesktopGridPolicy.calculateAppColumns(2000, 3000, 2f))
    }

    @Test fun landscapeDisplayScalesFromSixToEightColumns() {
        assertEquals(6, DesktopGridPolicy.calculateAppColumns(1280, 800, 2f))
        assertEquals(7, DesktopGridPolicy.calculateAppColumns(1920, 1080, 1.6f))
        assertEquals(8, DesktopGridPolicy.calculateAppColumns(2560, 1440, 1.6f))
    }

    @Test fun invalidMetricsAndDensityFallBackSafely() {
        assertEquals(2, DesktopGridPolicy.calculateAppColumns(0, 748, 3f))
        assertEquals(3, DesktopGridPolicy.calculateAppColumns(720, 748, Float.NaN))
        assertEquals(3, DesktopGridPolicy.calculateAppColumns(720, 748, 0f))
    }
}
