package com.phonebridge.android

/**
 * Pure layout policy for the PhoneBridge launcher grid.
 *
 * Uses the target display's logical density so compact Flex Window panels keep
 * large, touchable tiles while wider external displays can use more columns.
 */
internal object DesktopGridPolicy {
    fun calculateAppColumns(widthPixels: Int, heightPixels: Int, density: Float): Int {
        if (widthPixels <= 0 || heightPixels <= 0) return 2
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val widthDp = widthPixels / safeDensity
        return when {
            widthPixels > heightPixels && widthDp >= 1500f -> 8
            widthPixels > heightPixels && widthDp >= 1150f -> 7
            widthPixels > heightPixels -> 6
            widthDp >= 900f -> 5
            widthDp >= 600f -> 4
            widthDp >= 360f -> 3
            else -> 2
        }
    }
}
