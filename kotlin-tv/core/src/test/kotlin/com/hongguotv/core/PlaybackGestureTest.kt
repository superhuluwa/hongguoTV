// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import com.hongguotv.core.PlaybackSwipe.Action
import com.hongguotv.core.PlaybackSwipe.Phase
import com.hongguotv.core.PlaybackSwipe.RateHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackGestureTest {
    @Test fun `stationary fast taps do not claim a swipe and slow or wide taps do not fire`() {
        val swipe = PlaybackSwipe()
        swipe.begin(100L)
        swipe.move(9f, 0f)
        assertEquals(Phase.PENDING, swipe.phase)
        assertEquals(Action.TAP, swipe.release(399L).action)
        swipe.begin(500L)
        swipe.move(10f, 0f)
        assertEquals(Action.NONE, swipe.release(501L).action)
        swipe.begin(600L)
        assertEquals(Action.NONE, swipe.release(900L).action)
    }

    @Test fun `axis locks outside twelve dp but horizontal seek needs twelve dp on x`() {
        val swipe = PlaybackSwipe()
        swipe.begin(0L)
        swipe.move(12f, 0f)
        assertEquals(Phase.PENDING, swipe.phase)
        swipe.move(9f, 9f)
        assertEquals(Phase.HORIZONTAL, swipe.phase)
        assertFalse(swipe.seekArmed)
        swipe.move(-13f, 60f)
        assertEquals(Phase.HORIZONTAL, swipe.phase)
        assertTrue(swipe.seekArmed)
        assertFalse(swipe.hold(480L, true, 1f, true))
        assertEquals(Action.SEEK, swipe.release(500L).action)

        swipe.begin(600L)
        swipe.move(2f, -13f)
        swipe.move(60f, -55f)
        assertEquals(Phase.VERTICAL, swipe.phase)
        assertFalse(swipe.seekArmed)
        assertEquals(Action.NONE, swipe.release(650L).action)
    }

    @Test fun `episode swipe commits only from the final sample at fifty six dp`() {
        for ((direction, action) in listOf(-1f to Action.NEXT, 1f to Action.PREVIOUS)) {
            val swipe = PlaybackSwipe()
            swipe.begin(0L)
            swipe.move(0f, direction * 55f)
            assertEquals(Action.NONE, swipe.release(200L).action)
            swipe.begin(500L)
            swipe.move(0f, direction * 30f)
            swipe.move(0f, direction * 56f) // Final sample can cross the threshold without another MOVE.
            assertEquals(action, swipe.release(700L).action)
            assertEquals(Action.NONE, swipe.release(701L).action)
        }
    }

    @Test fun `seek uses signed final movement and clamps to the playable duration`() {
        val swipe = PlaybackSwipe()
        swipe.begin(0L)
        swipe.move(20f, 0f)
        swipe.move(100f, 0f)
        assertEquals(42_500L, PlaybackSwipe.seekTarget(30_000L, 60_000L, swipe.dx))
        assertEquals(Action.SEEK, swipe.release(50L).action)
        assertEquals(Action.NONE, swipe.release(51L).action)
        assertEquals(17_500L, PlaybackSwipe.seekTarget(30_000L, 60_000L, -100f))
        assertEquals(0L, PlaybackSwipe.seekTarget(500L, 10_000L, -300f))
        assertEquals(9_500L, PlaybackSwipe.seekTarget(9_000L, 10_000L, 300f))
        assertEquals(0L, PlaybackSwipe.seekTarget(100L, 400L, 100f))
    }

    @Test fun `disabled landscape seek neither arms a horizontal stroke nor takes over a hold`() {
        val swipe = PlaybackSwipe()
        swipe.begin(0L)
        swipe.move(40f, 0f, allowSeek = false)
        assertEquals(Phase.HORIZONTAL, swipe.phase)
        assertFalse(swipe.seekArmed)
        assertEquals(Action.NONE, swipe.release(50L).action)

        swipe.begin(100L)
        assertTrue(swipe.hold(580L, true, 1.25f, false))
        assertNull(swipe.move(40f, 0f, allowSeek = false))
        assertEquals(Phase.RATE_HOLD, swipe.phase)
        assertEquals(1.25f, swipe.release(600L).restoreSpeed)
    }

    @Test fun `hold requires four hundred eighty ms and actual playback then restores original speed`() {
        val swipe = PlaybackSwipe()
        swipe.begin(100L)
        assertFalse(swipe.hold(579L, true, 1.5f, true))
        assertFalse(swipe.hold(580L, false, 1.5f, true))
        assertTrue(swipe.hold(580L, true, 1.5f, true))
        assertEquals(RateHint.HOLD, swipe.hintAt(3_000L))
        assertEquals(PlaybackSwipe.Release(Action.NONE, 1.5f), swipe.release(3_001L))
        assertFalse(swipe.locked)
        assertNull(swipe.hintAt(3_001L))
    }

    @Test fun `hold takes over a small episode drag but not a committed drag or brightness and volume`() {
        val swipe = PlaybackSwipe()
        swipe.begin(0L)
        swipe.move(3f, -55f)
        assertFalse(swipe.hold(480L, true, 1.25f, false))
        assertTrue(swipe.hold(480L, true, 1.25f, true))
        assertEquals(0f, swipe.dy, 0f)
        swipe.move(3f, -70f)
        assertEquals(RateHint.HOLD, swipe.hintAt(490L))
        swipe.move(3f, -71f)
        assertEquals(RateHint.LOCK_ON_RELEASE, swipe.hintAt(491L))
        assertEquals(1.25f, swipe.cancel())
        assertFalse(swipe.locked)

        swipe.begin(500L)
        swipe.move(0f, -56f)
        assertFalse(swipe.hold(980L, true, 1f, true))
        assertEquals(Action.NEXT, swipe.release(1_000L).action)
    }

    @Test fun `horizontal takeover restores speed once and restarts seek distance from the handoff`() {
        val swipe = PlaybackSwipe()
        swipe.begin(0L)
        assertTrue(swipe.hold(480L, true, .75f, true))
        assertNull(swipe.move(24f, 0f))
        assertEquals(Phase.RATE_HOLD, swipe.phase)
        assertEquals(.75f, swipe.move(25f, 0f))
        assertEquals(Phase.HORIZONTAL, swipe.phase)
        assertEquals(0f, swipe.dx, 0f)
        assertNull(swipe.hintAt(500L))
        swipe.move(37f, 0f)
        assertFalse(swipe.seekArmed)
        swipe.move(38f, 0f)
        assertTrue(swipe.seekArmed)
        assertEquals(PlaybackSwipe.Release(Action.SEEK), swipe.release(520L))
    }

    @Test fun `lock confirmation uses hysteresis and can be withdrawn without locking`() {
        val swipe = PlaybackSwipe()
        swipe.begin(0L)
        assertTrue(swipe.hold(480L, true, 1.25f, true))
        swipe.move(0f, -15f)
        assertEquals(RateHint.HOLD, swipe.hintAt(490L))
        swipe.move(0f, -16f)
        assertEquals(RateHint.LOCK_ON_RELEASE, swipe.hintAt(491L))
        swipe.move(0f, -8f)
        assertEquals(RateHint.LOCK_ON_RELEASE, swipe.hintAt(492L))
        swipe.move(0f, -7f)
        assertEquals(RateHint.HOLD, swipe.hintAt(493L))
        assertEquals(1.25f, swipe.release(494L).restoreSpeed)
        assertFalse(swipe.locked)
    }

    @Test fun `lock feedback expires in twenty two hundred ms without unlocking and quick vertical unlock takes priority`() {
        val swipe = PlaybackSwipe()
        lock(swipe, 1.25f)
        assertEquals(2_700L, swipe.hintExpiresAt)
        assertEquals(RateHint.LOCKED, swipe.hintAt(2_699L))
        assertNull(swipe.hintAt(2_700L))
        assertTrue(swipe.locked)

        swipe.begin(3_000L)
        swipe.move(0f, 23f)
        assertEquals(Phase.RATE_UNLOCK, swipe.phase)
        assertEquals(RateHint.UNLOCK, swipe.hintAt(3_010L))
        assertEquals(PlaybackSwipe.Release(Action.NONE), swipe.release(3_020L))
        assertTrue(swipe.locked)

        swipe.begin(3_100L)
        swipe.move(0f, 24f)
        assertEquals(RateHint.UNLOCK_ON_RELEASE, swipe.hintAt(3_110L))
        assertEquals(PlaybackSwipe.Release(Action.NONE, 1.25f), swipe.release(3_120L))
        assertFalse(swipe.locked)
        assertNull(swipe.hintAt(3_120L))
    }

    @Test fun `a hold while locked offers downward release to restore the prelock speed`() {
        val swipe = PlaybackSwipe()
        lock(swipe, 1.5f)
        swipe.begin(1_000L)
        assertTrue(swipe.hold(1_480L, true, 2f, true))
        assertEquals(RateHint.UNLOCK, swipe.hintAt(1_480L))
        swipe.move(0f, 16f)
        assertEquals(RateHint.UNLOCK_ON_RELEASE, swipe.hintAt(1_490L))
        assertEquals(1.5f, swipe.release(1_500L).restoreSpeed)
        assertFalse(swipe.locked)
    }

    @Test fun `cancel drops an in-flight seek and keeps only a committed speed lock`() {
        val swipe = PlaybackSwipe()
        swipe.begin(0L)
        swipe.move(80f, 0f)
        assertTrue(swipe.seekArmed)
        assertNull(swipe.cancel())
        assertFalse(swipe.seekArmed)
        assertEquals(Action.NONE, swipe.release(100L).action)

        lock(swipe, 1.25f, since = 200L)
        swipe.begin(800L)
        swipe.move(0f, 56f)
        assertEquals(Phase.RATE_UNLOCK, swipe.phase)
        assertNull(swipe.cancel())
        assertEquals(Action.NONE, swipe.release(850L).action)
        assertTrue(swipe.locked)
        assertNull(swipe.hintAt(850L))
        assertEquals(1.25f, swipe.cancel(resetLock = true))
        assertFalse(swipe.locked)
        assertNull(swipe.cancel(resetLock = true))
    }

    @Test fun `explicit unlock from selected two x returns to one but teardown preserves the selected speed`() {
        val swipe = PlaybackSwipe()
        lock(swipe, 2f)
        swipe.begin(1_000L)
        swipe.move(0f, 24f)
        assertEquals(1f, swipe.release(1_020L).restoreSpeed)

        lock(swipe, 2f, since = 2_000L)
        assertEquals(2f, swipe.cancel(resetLock = true))
    }

    @Test fun `track grabs at one hundred eighty ms or beyond eight dp on either side`() {
        val grab = PlaybackTrackGrab(100L, 40f)
        assertFalse(grab.shouldGrab(279L, 40f))
        assertTrue(grab.shouldGrab(280L, 40f))
        assertFalse(grab.shouldGrab(105L, 48f))
        assertFalse(grab.shouldGrab(105L, 32f))
        assertTrue(grab.shouldGrab(105L, 48.1f))
        assertTrue(grab.shouldGrab(105L, 31.9f))
    }

    @Test fun `short track tap submits the up coordinate once without requesting a preview`() {
        val grab = PlaybackTrackGrab(100L, 40f)
        assertFalse(grab.shouldGrab(179L, 45f))
        assertEquals(.45f, grab.release(45f, 100))
        assertNull(grab.release(70f, 100))
        assertFalse(grab.shouldGrab(500L, 40f))
    }

    @Test fun `track preview does not consume release and cancellation prevents commit`() {
        val grab = PlaybackTrackGrab(0L, 40f)
        assertTrue(grab.shouldGrab(100L, 60f))
        assertEquals(.6f, grab.ratioAt(60f, 100), 0f)
        assertEquals(1f, grab.release(110f, 100))

        val canceled = PlaybackTrackGrab(0L, 40f)
        assertEquals(0f, canceled.ratioAt(-10f, 100), 0f)
        canceled.cancel()
        assertNull(canceled.release(70f, 100))
        assertFalse(canceled.shouldGrab(300L, 60f))
        assertNull(PlaybackTrackGrab(0L, 0f).release(0f, 0))
    }

    private fun lock(swipe: PlaybackSwipe, speed: Float, since: Long = 0L) {
        swipe.begin(since)
        assertTrue(swipe.hold(since + 480L, true, speed, true))
        swipe.move(0f, -16f)
        assertEquals(PlaybackSwipe.Release(Action.NONE), swipe.release(since + 500L))
        assertTrue(swipe.locked)
    }
}
