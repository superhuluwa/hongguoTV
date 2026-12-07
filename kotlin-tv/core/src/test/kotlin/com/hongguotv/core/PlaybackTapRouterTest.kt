package com.hongguotv.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTapRouterTest {
    @Test fun `first tap waits so a double tap produces one double decision`() {
        val router = PlaybackTapRouter()

        assertEquals(PlaybackTapRouter.Decision.PENDING_SINGLE, router.accept(100L))
        assertEquals(PlaybackTapRouter.Decision.DOUBLE, router.accept(419L))
        assertFalse(router.consumeSingle())
    }

    @Test fun `slow second tap commits the first and leaves the second pending`() {
        val router = PlaybackTapRouter()

        assertEquals(PlaybackTapRouter.Decision.PENDING_SINGLE, router.accept(100L))
        assertEquals(PlaybackTapRouter.Decision.SINGLE_THEN_PENDING, router.accept(420L))
        assertTrue(router.consumeSingle())
        assertFalse(router.consumeSingle())
    }

    @Test fun `cancel drops a pending single tap`() {
        val router = PlaybackTapRouter()

        router.accept(100L)
        router.cancel()

        assertFalse(router.consumeSingle())
    }
}
