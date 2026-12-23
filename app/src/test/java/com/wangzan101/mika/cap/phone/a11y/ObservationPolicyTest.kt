package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObservationPolicyTest {
    @Test
    fun richTreeSkipsScreenshotUnlessForced() {
        assertEquals(
            ObservationPolicy.Strategy.AccessibilityTree,
            ObservationPolicy.decide(ObservationPolicy.MIN_ACTIONABLE_NODES, hasWindow = true),
        )
        assertEquals(
            ObservationPolicy.Strategy.ScreenshotCrop,
            ObservationPolicy.decide(ObservationPolicy.MIN_ACTIONABLE_NODES, hasWindow = true, force = true),
        )
    }

    @Test
    fun poorTreeOrNoWindowScreenshots() {
        assertEquals(
            ObservationPolicy.Strategy.ScreenshotCrop,
            ObservationPolicy.decide(ObservationPolicy.MIN_ACTIONABLE_NODES - 1, hasWindow = true),
        )
        assertEquals(
            ObservationPolicy.Strategy.ScreenshotCrop,
            ObservationPolicy.decide(99, hasWindow = false),
        )
    }

    @Test
    fun tapCacheRoundTripsAndInvalidates() {
        ObservationPolicy.cacheTap("com.example", "  Đăng nhập ", 100, 200)
        assertEquals(100 to 200, ObservationPolicy.cachedTap("com.example", "đăng nhập"))
        assertNull(ObservationPolicy.cachedTap("com.other", "Đăng nhập"))
        ObservationPolicy.invalidateTap("com.example", "Đăng nhập")
        assertNull(ObservationPolicy.cachedTap("com.example", "Đăng nhập"))
    }

    @Test
    fun cachedPointMustStillLieInCurrentBounds() {
        assertTrue(ObservationPolicy.cachedMatches(100 to 200, 50, 150, 150, 250))
        // Layout đổi, điểm cũ nằm ngoài bounds hiện tại: không chạm mù.
        assertFalse(ObservationPolicy.cachedMatches(100 to 200, 300, 150, 400, 250))
    }
}
