// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import androidx.core.graphics.drawable.DrawableCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/** The same video output for phone and TV playback; no media/session policy here. */
@UnstableApi
internal fun playbackVideoView(
    activity: Activity,
    parent: FrameLayout,
    resize: Int = AspectRatioFrameLayout.RESIZE_MODE_FIT,
): PlayerView = (activity.layoutInflater.inflate(R.layout.playback_player_view, parent, false) as PlayerView).apply {
    useController = false
    resizeMode = resize
    isFocusable = false
    setKeepContentOnPlayerReset(true)
    setShutterBackgroundColor(Color.BLACK)
    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
}

/** Shared Hongguo TV video overlay. The host owns visibility, menu actions and player state. */
internal class TvPlaybackChrome(
    private val activity: Activity,
    root: FrameLayout,
    accent: Int,
    onResume: () -> Unit,
    onExit: () -> Unit,
    bindSeekBar: (PlaybackSeekBar) -> Unit,
) {
    private fun dp(value: Int) = PhoneUi.dp(activity, value)
    private val compact = activity.resources.displayMetrics.run { widthPixels / density < 700 }
    private val short = activity.resources.displayMetrics.run { heightPixels / density < 450 }
    private val horizontalInset = dp(if (compact) 20 else 36)
    private val hint = Color.rgb(188, 198, 214)
    private val touchSurface = root as? PlaybackTouchSurface

    val pauseButton = ImageButton(activity).apply {
        setImageResource(R.drawable.ic_pause)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(18), dp(18), dp(18), dp(18))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(150, 11, 15, 24))
            setStroke(dp(1), Color.argb(110, 255, 255, 255))
        }
        contentDescription = "已暂停，点击继续播放"
        isFocusable = false
        isFocusableInTouchMode = false
        setOnClickListener { onResume() }
        visibility = View.GONE
    }.also { root.addView(it, FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER)) }

    val hud = PhoneUi.column(activity).apply {
        setPadding(horizontalInset, dp(14), horizontalInset, dp(if (short) 10 else 14))
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.argb(220, 11, 15, 24), Color.argb(250, 11, 15, 24)))
    }
    val title = PhoneUi.text(activity, "", if (compact) 19f else 23f, Color.WHITE).apply {
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTypeface(null, Typeface.BOLD)
    }
    val exit = PhoneUi.text(activity, "✕ 退出", 13f, hint).apply {
        isFocusable = false; isClickable = true
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = TvVisual.row(activity, false)
        setOnClickListener { onExit() }
        visibility = View.GONE
    }
    private val clearEntry = touchSurface?.clearEntry()
    val header = PhoneUi.column(activity).apply {
        setPadding(horizontalInset, dp(if (short) 12 else 16), horizontalInset, dp(20))
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.argb(215, 11, 15, 24), Color.argb(150, 11, 15, 24), Color.TRANSPARENT))
        addView(PhoneUi.row(activity).apply {
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            clearEntry?.let { addView(it, PhoneUi.lp(-2, -2)) }
            addView(exit, PhoneUi.lp(-2, -2))
            addView(TextClock(activity).apply {
                format12Hour = "HH:mm"; format24Hour = "HH:mm"
                textSize = if (compact) 16f else 18f
                setTextColor(Color.WHITE); includeFontPadding = false; setSingleLine(true)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }, PhoneUi.lp(-2, -2).apply { leftMargin = dp(16) })
        })
        visibility = View.GONE
    }.also { root.addView(it, FrameLayout.LayoutParams(-1, -2, Gravity.TOP)) }

    val state = PhoneUi.text(activity, "", 13f, hint).apply { maxLines = 2 }
    val status = PhoneUi.text(activity, "", 12f, Color.rgb(255, 183, 133)).apply {
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
    }
    private val position = timeLabel(Gravity.START)
    private val duration = timeLabel(Gravity.END)
    val times = PhoneUi.row(activity).apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        addView(position, LinearLayout.LayoutParams(0, -2, 1f))
        addView(duration, LinearLayout.LayoutParams(0, -2, 1f))
    }
    val progress = PlaybackSeekBar(activity, trackColor = Color.argb(70, 255, 255, 255),
        fillColor = if (touchSurface != null) Color.argb(204, 255, 255, 255) else TvStyle.accent,
        thumbRadiusDp = if (touchSurface != null) 2.5f else 4f,
        trackHeightDp = if (touchSurface != null) 2f else 3f).apply { max = 1000 }
    val controls = PhoneUi.column(activity).apply { visibility = View.GONE }
    val spinner = ProgressBar(activity, null, android.R.attr.progressBarStyle).apply {
        DrawableCompat.setTint(indeterminateDrawable, accent)
        visibility = View.GONE
    }

    private fun timeLabel(alignment: Int): TextView = PhoneUi.text(activity, "00:00", 13f, Color.WHITE).apply {
        setSingleLine(true)
        gravity = alignment or Gravity.CENTER_VERTICAL
        fontFeatureSettings = "tnum"
    }

    fun updateTimes(positionMs: Long, durationMs: Long) {
        val current = playbackGestureTime(positionMs)
        val total = playbackGestureTime(durationMs)
        if (position.text != current) position.text = current
        if (duration.text != total) duration.text = total
        touchSurface?.updateGestureTimes(current, total)
    }

    init {
        val details = PhoneUi.row(activity).apply {
            setPadding(0, dp(4), 0, dp(3))
            addView(state, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(14) })
            addView(status, PhoneUi.lp(-2, -2))
        }
        hud.addView(details)
        hud.addView(times, PhoneUi.lp(-1, -2))
        bindSeekBar(progress)
        hud.addView(progress, PhoneUi.lp(-1, dp(38)))
        hud.addView(controls, PhoneUi.lp().apply { topMargin = dp(4) })
        root.addView(spinner, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        root.addView(ScrollView(activity).apply { isVerticalScrollBarEnabled = false; addView(hud) },
            FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        touchSurface?.apply {
            bindClearProgress(progress, times)
            fadeDuringGesture(header, details, controls, pauseButton)
        }
    }
}
