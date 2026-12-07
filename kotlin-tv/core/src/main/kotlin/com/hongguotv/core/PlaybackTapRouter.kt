package com.hongguotv.core

/** Distinguishes a delayed single tap from a second tap in the double-tap window. */
class PlaybackTapRouter(private val doubleTapWindowMillis: Long = DEFAULT_DOUBLE_TAP_WINDOW_MILLIS) {
    enum class Decision { PENDING_SINGLE, DOUBLE, SINGLE_THEN_PENDING }

    private var pendingAt: Long? = null

    fun accept(nowMillis: Long): Decision {
        val previous = pendingAt
        return when {
            previous == null -> {
                pendingAt = nowMillis
                Decision.PENDING_SINGLE
            }
            nowMillis - previous < doubleTapWindowMillis -> {
                pendingAt = null
                Decision.DOUBLE
            }
            else -> {
                pendingAt = nowMillis
                Decision.SINGLE_THEN_PENDING
            }
        }
    }

    fun consumeSingle(): Boolean = if (pendingAt == null) {
        false
    } else {
        pendingAt = null
        true
    }

    fun cancel() {
        pendingAt = null
    }

    companion object {
        const val DEFAULT_DOUBLE_TAP_WINDOW_MILLIS = 320L
    }
}
