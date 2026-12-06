// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import kotlin.math.abs
import kotlin.math.hypot

/** One touch stream plus the playback page's independent speed lock. Distances are in dp. */
class PlaybackSwipe {
    enum class Phase { IDLE, PENDING, HORIZONTAL, VERTICAL, RATE_HOLD, RATE_UNLOCK }
    enum class Action { NONE, TAP, SEEK, PREVIOUS, NEXT }
    enum class RateHint { HOLD, LOCK_ON_RELEASE, LOCKED, UNLOCK, UNLOCK_ON_RELEASE }
    data class Release(val action: Action, val restoreSpeed: Float? = null)

    var phase = Phase.IDLE
        private set
    var dx = 0f
        private set
    var dy = 0f
        private set
    var seekArmed = false
        private set
    var locked = false
        private set
    var hintExpiresAt: Long? = null
        private set

    private var pressedAt = 0L
    private var anchorX = 0f
    private var anchorY = 0f
    private var speedBefore = 1f
    private var rateIntent: RateHint? = null

    fun begin(now: Long) {
        phase = Phase.PENDING
        pressedAt = now
        dx = 0f; dy = 0f
        anchorX = 0f; anchorY = 0f
        seekArmed = false
        rateIntent = null
        hintExpiresAt = null
    }

    /** Only a pending stroke or an uncommitted episode drag can become a hold. */
    fun hold(now: Long, playing: Boolean, speed: Float, canTakeVertical: Boolean): Boolean {
        if (!playing || now - pressedAt < HOLD_MS) return false
        if (phase == Phase.VERTICAL && canTakeVertical && abs(dy) < EPISODE_DP) {
            anchorX += dx; anchorY += dy
            dx = 0f; dy = 0f
        } else if (phase != Phase.PENDING) return false
        if (!locked) speedBefore = speed
        phase = Phase.RATE_HOLD
        return true
    }

    /** Returns the speed to restore if a hold hands off to a horizontal seek. */
    fun move(x: Float, y: Float, allowSeek: Boolean = true): Float? {
        if (phase == Phase.IDLE) return null
        dx = x - anchorX; dy = y - anchorY
        val ax = abs(dx); val ay = abs(dy)
        if (phase == Phase.RATE_HOLD) {
            if (ay >= RATE_DP && ay >= ax) {
                rateIntent = when {
                    dy < 0 && !locked -> RateHint.LOCK_ON_RELEASE
                    dy > 0 && locked -> RateHint.UNLOCK_ON_RELEASE
                    else -> null
                }
            } else if (ay < RATE_BACK_DP ||
                (dy > 0 && rateIntent == RateHint.LOCK_ON_RELEASE) ||
                (dy < 0 && rateIntent == RateHint.UNLOCK_ON_RELEASE)) {
                rateIntent = null
            }
            if (allowSeek && ax > HOLD_CANCEL_DP && ax > ay * 1.5f) {
                phase = Phase.HORIZONTAL
                anchorX = x; anchorY = y
                dx = 0f; dy = 0f
                rateIntent = null
                return speedBefore.takeUnless { locked }
            }
            return null
        }
        if (phase == Phase.PENDING && hypot(dx, dy) > AXIS_DP) {
            phase = when {
                locked && ay >= ax -> Phase.RATE_UNLOCK
                ay > ax -> Phase.VERTICAL
                else -> Phase.HORIZONTAL
            }
        }
        if (phase == Phase.HORIZONTAL && allowSeek && ax > AXIS_DP) seekArmed = true
        return null
    }

    fun hintAt(now: Long): RateHint? = when (phase) {
        Phase.RATE_HOLD -> rateIntent ?: if (locked) RateHint.UNLOCK else RateHint.HOLD
        Phase.RATE_UNLOCK -> when {
            abs(dy) >= UNLOCK_DP -> RateHint.UNLOCK_ON_RELEASE
            abs(dy) < RATE_BACK_DP -> RateHint.LOCKED
            else -> RateHint.UNLOCK
        }
        else -> RateHint.LOCKED.takeIf { locked && hintExpiresAt?.let { now < it } == true }
    }

    /** The adapter supplies the release sample via [move]; only release can commit. */
    fun release(now: Long): Release {
        val was = phase
        phase = Phase.IDLE
        return when (was) {
            Phase.PENDING -> Release(Action.TAP.takeIf { hypot(dx, dy) < 10f && now - pressedAt < 300 } ?: Action.NONE)
            Phase.HORIZONTAL -> Release(if (seekArmed) Action.SEEK else Action.NONE)
            Phase.VERTICAL -> Release(when {
                dy <= -EPISODE_DP -> Action.NEXT
                dy >= EPISODE_DP -> Action.PREVIOUS
                else -> Action.NONE
            })
            Phase.RATE_HOLD -> when {
                !locked && rateIntent == RateHint.LOCK_ON_RELEASE -> {
                    locked = true
                    confirmLock(now)
                }
                locked && rateIntent == RateHint.UNLOCK_ON_RELEASE -> unlock()
                locked -> confirmLock(now)
                else -> Release(Action.NONE, speedBefore)
            }
            Phase.RATE_UNLOCK -> if (abs(dy) >= UNLOCK_DP) unlock() else confirmLock(now)
            Phase.IDLE -> Release(Action.NONE)
        }
    }

    private fun confirmLock(now: Long): Release {
        hintExpiresAt = now + LOCKED_HINT_MS
        return Release(Action.NONE)
    }

    private fun unlock(): Release {
        locked = false
        hintExpiresAt = null
        // An explicit unlock at a manually selected 2x still needs a visible speed change.
        return Release(Action.NONE, speedBefore.takeUnless { abs(it - BOOST_SPEED) < .01f } ?: 1f)
    }

    /** Touch cancellation keeps a committed lock; leaving the episode/skin resets it. */
    fun cancel(resetLock: Boolean = false): Float? {
        val restore = (phase == Phase.RATE_HOLD && !locked) || (locked && resetLock)
        phase = Phase.IDLE
        rateIntent = null
        hintExpiresAt = null
        seekArmed = false
        if (resetLock) locked = false
        return speedBefore.takeIf { restore }
    }

    companion object {
        const val HOLD_MS = 480L
        const val LOCKED_HINT_MS = 2200L
        const val BOOST_SPEED = 2f
        private const val AXIS_DP = 12f
        private const val EPISODE_DP = 56f
        private const val RATE_DP = 16f
        private const val RATE_BACK_DP = 8f
        private const val HOLD_CANCEL_DP = 24f
        private const val UNLOCK_DP = 24f

        fun seekTarget(start: Long, duration: Long, dxDp: Float): Long =
            (start + (dxDp * 125.0).toLong()).coerceIn(0L, (duration - 500L).coerceAtLeast(0L))
    }
}

/** A press on the track is distinct from a stage hold: only this grab reveals its preview. */
class PlaybackTrackGrab(private val downAt: Long, private val downXDp: Float) {
    private var active = true

    fun shouldGrab(now: Long, xDp: Float) = active && (now - downAt >= HOLD_MS || abs(xDp - downXDp) > 8f)

    fun ratioAt(x: Float, width: Int) = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)

    /** Preview samples never consume the grab. Only a valid release returns a commit ratio. */
    fun release(x: Float, width: Int): Float? {
        if (!active) return null
        active = false
        return if (width > 0) ratioAt(x, width) else null
    }

    fun cancel() { active = false }

    companion object { const val HOLD_MS = 180L }
}
