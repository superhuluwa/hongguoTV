// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.hongguotv.core.PlaybackSwipe.RateHint
import java.util.Locale

internal data class PlaybackTimeline(val line: View, val times: View?)

/** Visual feedback only. Nothing here is a touch target or a focus stop. */
internal class PlaybackGestureHud(private val layer: FrameLayout, private val activity: Activity) {
    private fun dp(value: Int) = PhoneUi.dp(activity, value)
    private val lineLocation = IntArray(2)
    private val layerLocation = IntArray(2)
    private var timeline: PlaybackTimeline? = null
    private var currentHint: RateHint? = null
    private var observer: ViewTreeObserver? = null
    private val place = ViewTreeObserver.OnPreDrawListener { positionRate(); true }

    private val pill = GradientDrawable().apply { cornerRadius = dp(999).toFloat() }
    private val glyph = RateGlyph()
    private val hintText = label("", 13.5f).apply { letterSpacing = .01f }
    private val hint = PhoneUi.row(activity).apply {
        gravity = Gravity.CENTER
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = pill
        addView(glyph, LinearLayout.LayoutParams(dp(13), dp(13)).apply { rightMargin = dp(6) })
        addView(hintText)
        visibility = View.GONE
    }
    private val status = label("", 14.5f).apply {
        setShadowLayer(dp(8).toFloat(), 0f, dp(1).toFloat(), Color.argb(140, 0, 0, 0))
        fontFeatureSettings = "tnum"
        visibility = View.GONE
    }
    private val adjustment = label("", 13f).apply {
        setPadding(dp(18), dp(8), dp(18), dp(8))
        setTypeface(null, Typeface.BOLD)
        background = GradientDrawable().apply {
            setColor(Color.argb(158, 0, 0, 0)); cornerRadius = dp(999).toFloat()
        }
        alpha = 0f
        visibility = View.GONE
    }

    init {
        layer.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
        layer.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
        layer.addView(adjustment, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        layer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = observePosition()
            override fun onViewDetachedFromWindow(v: View) = stopObserving()
        })
    }

    private fun label(value: String, size: Float) = PhoneUi.text(activity, value, size, Color.WHITE).apply {
        setSingleLine(true)
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(anchor: PlaybackTimeline?, kind: RateHint?, holdSpeed: Float?) {
        timeline = anchor
        if (kind != currentHint) {
            currentHint = kind
            if (kind != null) {
                val hot = kind == RateHint.LOCK_ON_RELEASE || kind == RateHint.UNLOCK_ON_RELEASE
                val ink = if (hot) Color.rgb(22, 22, 26) else Color.WHITE
                pill.setColor(if (hot) Color.argb(240, 228, 228, 228) else Color.argb(219, 34, 34, 38))
                pill.setStroke(dp(1), Color.argb(20, 255, 255, 255))
                hintText.setTextColor(ink)
                hintText.text = when (kind) {
                    RateHint.HOLD -> "上滑锁定倍速"
                    RateHint.LOCK_ON_RELEASE -> "松手锁定倍速"
                    RateHint.LOCKED -> "已锁定 2.0 倍速"
                    RateHint.UNLOCK -> "下滑退出倍速"
                    RateHint.UNLOCK_ON_RELEASE -> "松手退出倍速"
                }
                glyph.update(kind, ink)
            }
        }
        if (holdSpeed != null) {
            val text = String.format(Locale.ROOT, "▶  %.1f 倍速快进中", holdSpeed)
            if (status.text != text) status.text = text
        }
        hint.visibility = if (kind != null && anchor != null) View.VISIBLE else View.GONE
        status.visibility = if (holdSpeed != null && anchor != null) View.VISIBLE else View.GONE
        observePosition()
    }

    fun showAdjustment(text: String?) {
        if (text == null) {
            adjustment.animate().cancel()
            adjustment.alpha = 0f
            adjustment.visibility = View.GONE
        } else {
            if (adjustment.text != text) adjustment.text = text
            if (adjustment.visibility != View.VISIBLE) {
                adjustment.visibility = View.VISIBLE
                adjustment.animate().alpha(1f).setDuration(140L).start()
            }
        }
    }

    private fun observePosition() {
        if (!layer.isAttachedToWindow || (hint.visibility != View.VISIBLE && status.visibility != View.VISIBLE)) {
            stopObserving()
        } else if (observer?.isAlive != true) {
            observer = layer.viewTreeObserver.also { it.addOnPreDrawListener(place) }
        }
    }

    private fun stopObserving() {
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(place)
        observer = null
    }

    private fun positionRate() {
        val (line, times) = timeline ?: return
        if (!line.isShown || line.width == 0 || layer.height == 0) return
        layer.getLocationInWindow(layerLocation)
        line.getLocationInWindow(lineLocation)
        val lineY = lineLocation[1] - layerLocation[1] + line.height / 2f
        val timesY = times?.takeIf { it.isShown }?.let {
            it.getLocationInWindow(lineLocation)
            (lineLocation[1] - layerLocation[1]).toFloat()
        } ?: lineY
        if (hint.visibility == View.VISIBLE) {
            hint.translationX = (layer.width - hint.width) / 2f
            hint.translationY = (minOf(lineY, timesY) - dp(9) - hint.height).coerceAtLeast(0f)
        }
        if (status.visibility == View.VISIBLE) {
            status.translationX = (layer.width - status.width) / 2f
            status.translationY = (lineY + dp(11)).coerceAtMost((layer.height - status.height).coerceAtLeast(0).toFloat())
        }
    }

    /** A 13dp chevron or lock, drawn in the same color as the capsule text. */
    private inner class RateGlyph : View(activity) {
        private var kind = RateHint.HOLD
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 1.8f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val chevron = Path()

        fun update(value: RateHint, ink: Int) {
            kind = value; paint.color = ink; invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.save()
            canvas.scale(width / 13f, height / 13f)
            paint.style = Paint.Style.STROKE
            when (kind) {
                RateHint.LOCKED, RateHint.UNLOCK_ON_RELEASE -> {
                    canvas.drawRoundRect(3.6f, 1f, 9.4f, 8f, 2.7f, 2.7f, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawRoundRect(.7f, 5.3f, 12.3f, 12.8f, 2.2f, 2.2f, paint)
                }
                else -> {
                    val down = kind == RateHint.UNLOCK
                    chevron.rewind()
                    chevron.moveTo(1.8f, if (down) 4f else 9f)
                    chevron.lineTo(6.5f, if (down) 9f else 4f)
                    chevron.lineTo(11.2f, if (down) 4f else 9f)
                    canvas.drawPath(chevron, paint)
                }
            }
            canvas.restore()
        }
    }
}
