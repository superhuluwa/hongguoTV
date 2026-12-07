// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.os.SystemClock
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.media.AudioManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.hongguotv.core.PlaybackSwipe
import com.hongguotv.core.PlaybackTapRouter
import kotlin.math.abs
import kotlin.math.roundToInt

internal object LandscapeGestures {
    const val LEFT = "landscapeGestureLeft"
    const val RIGHT = "landscapeGestureRight"
    const val SEEK = "landscapeGestureSeek"

    enum class Action(val label: String) {
        BRIGHTNESS("调节亮度"), VOLUME("调节音量"), EPISODE("切换剧集"), OFF("关闭")
    }

    fun action(left: Boolean): Action {
        val saved = StartupSettings.string(if (left) LEFT else RIGHT)
        return Action.entries.firstOrNull { it.name == saved } ?: if (left) Action.BRIGHTNESS else Action.VOLUME
    }

    fun setAction(left: Boolean, action: Action) = StartupSettings.set(if (left) LEFT else RIGHT, action.name)
    val seekEnabled get() = StartupSettings.int(SEEK, 1) == 1
    fun toggleSeek() = StartupSettings.set(SEEK, if (seekEnabled) 0 else 1)
}

internal fun MotionEvent.isPlaybackFinger() = isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
    getToolType(0) == MotionEvent.TOOL_TYPE_FINGER

internal fun Activity.isPlaybackLandscape() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

internal fun Activity.hidePlaybackSystemBars() {
    WindowCompat.getInsetsController(window, window.decorView).apply {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }
}

internal fun Activity.resetPlaybackBrightness() {
    val params = window.attributes
    if (params.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
        params.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = params
    }
}

/** Suppress overlays without detaching the video or changing the live UI state. */
internal open class PlaybackVideoLayer(context: Context) : FrameLayout(context) {
    protected var videoOnlyIndicator: View? = null
        set(value) {
            field = value
            value?.visibility = if (videoOnlyChild == null) View.GONE else View.VISIBLE
        }

    private var normalDescendantFocusability = descendantFocusability

    var videoOnlyChild: View? = null
        set(value) {
            if (field === value) return
            val wasClear = field != null
            field = value
            if (!wasClear && value != null) {
                normalDescendantFocusability = descendantFocusability
                descendantFocusability = FOCUS_BLOCK_DESCENDANTS
                findFocus()?.takeUnless { it === this }?.clearFocus()
            } else if (wasClear && value == null) {
                descendantFocusability = normalDescendantFocusability
            }
            videoOnlyIndicator?.visibility = if (value == null) View.GONE else View.VISIBLE
            invalidate()
        }

    protected open fun drawsInVideoOnly(child: View) = videoOnlyChild === child || videoOnlyIndicator === child

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean =
        (videoOnlyChild == null || drawsInVideoOnly(child)) && super.drawChild(canvas, child, drawingTime)

    override fun addChildrenForAccessibility(children: ArrayList<View>) {
        val video = videoOnlyChild
        if (video == null) super.addChildrenForAccessibility(children) else video.addChildrenForAccessibility(children)
    }
}

/** Actual controls get first refusal; only a stroke on the remaining stage reaches the arbiter. */
internal class PlaybackTouchSurface(
    private val activity: Activity,
    private val isClear: () -> Boolean,
    private val canClear: () -> Boolean,
    private val onClearChanged: (Boolean) -> Unit,
) : PlaybackVideoLayer(activity) {
    internal val clear get() = isClear()
    internal val feedbackLayer = FrameLayout(activity).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    private val gestureHud = PlaybackGestureHud(feedbackLayer, activity)
    private var stage: PlaybackTouch? = null
    private var fingerStream = false
    private var blockedStream = false
    private var clearAtDown = false
    private var dimmed = false
    private val fadingControls = ArrayList<View>()
    private val fadedControls = HashSet<View>()
    private var track: PlaybackSeekBar? = null
    private var normalTimes: View? = null
    private var passiveLine: View? = null
    private var passiveTimes: View? = null
    private var currentLabel: android.widget.TextView? = null
    private var durationLabel: android.widget.TextView? = null
    private var clearExit: View? = null
    private val exitLocation = IntArray(2)

    init {
        isMotionEventSplittingEnabled = false
        addView(feedbackLayer, LayoutParams(-1, -1))
    }

    private fun dp(value: Int) = PhoneUi.dp(activity, value)

    fun clearEntry() = PhoneUi.text(activity, "清屏", 13f, Color.WHITE).apply {
        gravity = Gravity.CENTER
        setPadding(dp(8), 0, dp(8), 0)
        minimumHeight = dp(44)
        contentDescription = "进入清屏"
        setOnClickListener { if (!clear && canClear()) onClearChanged(true) }
    }

    fun bindClearProgress(bar: PlaybackSeekBar, times: View?) {
        videoOnlyIndicator?.let(::removeView)
        track = bar
        normalTimes = times
        val rail = PhoneUi.column(activity).apply {
            setPadding(dp(16), dp(3), dp(16), dp(4))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.argb(176, 0, 0, 0)))
        }
        val timeRow = PhoneUi.row(activity).apply { layoutDirection = LAYOUT_DIRECTION_LTR }
        fun timeLabel(alignment: Int) = PhoneUi.text(activity, "00:00", 12f, Color.WHITE).apply {
            gravity = alignment or Gravity.CENTER_VERTICAL
            fontFeatureSettings = "tnum"
            setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
        }
        currentLabel = timeLabel(Gravity.START).also {
            timeRow.addView(it, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        }
        durationLabel = timeLabel(Gravity.END).also {
            timeRow.addView(it, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        }
        passiveTimes = timeRow
        rail.addView(timeRow, PhoneUi.lp(-1, -2))
        passiveLine = bar.passiveIndicator().also { rail.addView(it, PhoneUi.lp(-1, dp(18))) }
        clearExit = PhoneUi.text(activity, "✕", 18f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            background = TvStyle.shape(context, Color.argb(228, 30, 30, 32), radius = 12)
            contentDescription = "退出清屏"
            isFocusable = false
            visibility = INVISIBLE
            setOnClickListener { if (clear) onClearChanged(false) }
        }.also { rail.addView(it, PhoneUi.lp(dp(60), dp(44))) }
        addView(rail, LayoutParams(-1, -2, Gravity.BOTTOM))
        videoOnlyIndicator = rail
        feedbackLayer.bringToFront()
        bar.onScrubStateChanged = { stage?.refreshFeedback() }
    }

    fun updateGestureTimes(current: String, duration: String) {
        currentLabel?.takeIf { it.text != current }?.text = current
        durationLabel?.takeIf { it.text != duration }?.text = duration
    }

    fun fadeDuringGesture(vararg views: View?) { fadingControls.addAll(views.filterNotNull()) }

    fun bindPlaybackTouch(
        activity: Activity,
        seekWindow: () -> PlaybackSeekWindow?,
        onSeek: (Long) -> Unit,
        playing: () -> Boolean,
        speed: () -> Float,
        onSpeed: (Float) -> Unit,
        onTap: () -> Unit,
        onClearTap: () -> Unit,
        onDoubleTap: (() -> Unit)? = null,
        canStart: () -> Boolean = { true },
        pager: PhoneEpisodePager? = null,
        onEpisode: (Int) -> Unit = {},
        episodeHint: (Float) -> String? = { null },
        seekHud: PlaybackSeekTime = PlaybackSeekTime(feedbackLayer),
        coverUrl: () -> String? = { null },
        onPreviewChanged: () -> Unit = {},
        onInteraction: () -> Unit = {},
    ): PlaybackTouch = PlaybackTouch(activity, this, seekWindow, onSeek, playing, speed, onSpeed,
        onTap, onClearTap, onDoubleTap, canStart, pager, onEpisode, episodeHint, seekHud,
        coverUrl, onPreviewChanged, onInteraction).also {
        stage = it
        feedbackLayer.bringToFront()
    }

    fun updateFeedback(hint: PlaybackSwipe.RateHint?, holdSpeed: Float?, preview: PlaybackSeekWindow?): PlaybackTimeline? {
        dimmed = holdSpeed != null || preview != null || track?.scrubbing == true
        val normalControls = !clear && track?.isClickable != false
        fadingControls.forEach { fadeForGesture(it, dimmed && normalControls && it.isShown) }
        clearExit?.let { fadeForGesture(it, dimmed && clear) }
        track?.stagePreviewing = preview != null
        val normal = track?.takeIf { normalControls && it.isShown }
        val showRail = clear || (normal == null && (hint != null || holdSpeed != null || preview != null))
        videoOnlyIndicator?.visibility = if (showRail) VISIBLE else GONE
        clearExit?.visibility = if (clear) VISIBLE else INVISIBLE
        val anchor = normal?.let { PlaybackTimeline(it, normalTimes) }
            ?: passiveLine?.takeIf { showRail }?.let { PlaybackTimeline(it, passiveTimes) }
        gestureHud.show(anchor, hint, holdSpeed)
        return anchor
    }

    private fun fadeForGesture(view: View, hide: Boolean) {
        val changed = if (hide) fadedControls.add(view) else fadedControls.remove(view)
        if (!changed) return
        view.animate().cancel()
        view.animate().alpha(if (hide) 0f else 1f).setDuration(140L).start()
    }

    fun showAdjustment(text: String?) = gestureHud.showAdjustment(text)
    fun cancelTrack() = track?.cancelScrub()

    override fun drawsInVideoOnly(child: View) = child === feedbackLayer || super.drawsInVideoOnly(child)

    override fun addChildrenForAccessibility(children: ArrayList<View>) {
        super.addChildrenForAccessibility(children)
        clearExit?.takeIf { clear && it.isShown }?.let(children::add)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        clear || dimmed || super.dispatchGenericMotionEvent(event)

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
        (clear && event.actionMasked == MotionEvent.ACTION_DOWN && !hitsClearExit(event)) || super.onInterceptTouchEvent(event)

    private fun hitsClearExit(event: MotionEvent): Boolean {
        val exit = clearExit?.takeIf { !dimmed && it.isShown } ?: return false
        exit.getLocationOnScreen(exitLocation)
        val x = event.rawX - exitLocation[0]
        val y = event.rawY - exitLocation[1]
        return x >= 0f && x < exit.width && y >= 0f && y < exit.height
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            stage?.takeIf { it.tracking }?.cancelGesture()
            fingerStream = event.isPlaybackFinger()
            blockedStream = false
            clearAtDown = clear
        }
        if (!blockedStream && ((fingerStream && (action == MotionEvent.ACTION_POINTER_DOWN || event.pointerCount > 1)) ||
                    (action != MotionEvent.ACTION_DOWN && clear != clearAtDown))) {
            blockedStream = true
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            stage?.cancelGesture()
        }
        val handled = blockedStream || super.dispatchTouchEvent(event)
        if (action == MotionEvent.ACTION_DOWN && stage?.tracking != true) stage?.cancelTap()
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) fingerStream = false
        return handled
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (fingerStream || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            stage?.let { it.onTouch(event); return true }
        }
        return clear || super.onTouchEvent(event)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) stage?.cancelGesture()
    }

    override fun onDetachedFromWindow() {
        stage?.cancelGesture(resetLock = true)
        super.onDetachedFromWindow()
    }
}

internal data class PlaybackSeekWindow(val position: Long, val duration: Long)

/** One owner for the whole stage stroke; the track has its own independent grab. */
internal class PlaybackTouch(
    private val activity: Activity,
    private val surface: PlaybackTouchSurface,
    private val seekWindow: () -> PlaybackSeekWindow?,
    private val onSeek: (Long) -> Unit,
    private val playing: () -> Boolean,
    private val speed: () -> Float,
    private val onSpeed: (Float) -> Unit,
    private val onTap: () -> Unit,
    private val onClearTap: () -> Unit,
    private val onDoubleTap: (() -> Unit)?,
    private val canStart: () -> Boolean,
    private val pager: PhoneEpisodePager?,
    private val onEpisode: (Int) -> Unit,
    private val episodeHint: (Float) -> String?,
    private val seekHud: PlaybackSeekTime,
    private val coverUrl: () -> String?,
    private val onPreviewChanged: () -> Unit,
    private val onInteraction: () -> Unit,
) {
    private val stroke = PlaybackSwipe()
    private val density = activity.resources.displayMetrics.density
    private val audio by lazy { activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var allowSeek = false
    private var vertical = LandscapeGestures.Action.OFF
    private var usePager = false
    private var downX = 0f
    private var downY = 0f
    private var initialLevel = 0f
    private var initialSeek: PlaybackSeekWindow? = null
    private var interceptHeld = false
    private val tapRouter = PlaybackTapRouter()
    private val singleTap = Runnable {
        if (tapRouter.consumeSingle() && canStart() && !surface.clear) onTap()
    }
    private val hold = Runnable {
        if (!canStart() || !stroke.hold(SystemClock.uptimeMillis(), playing(), speed(),
                canTakeVertical = vertical == LandscapeGestures.Action.EPISODE)) return@Runnable
        claim()
        pager?.cancelSwipe()
        surface.showAdjustment(null)
        onSpeed(PlaybackSwipe.BOOST_SPEED)
        surface.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        refreshFeedback()
    }
    private val expireHint = Runnable {
        refreshFeedback()
        onInteraction()
    }

    val tracking: Boolean get() = stroke.phase != PlaybackSwipe.Phase.IDLE
    val speedActive: Boolean get() = stroke.locked || stroke.phase == PlaybackSwipe.Phase.RATE_HOLD
    val showingFeedback: Boolean get() = seekPreview != null || stroke.hintAt(SystemClock.uptimeMillis()) != null
    var seekPreview: PlaybackSeekWindow? = null
        private set

    fun onTouch(event: MotionEvent) {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            if (tracking) cancelGesture()
            if (!canStart() || pager?.settling == true) { cancelTap(); return }
            // Keep a qualifying first tap only until this new stroke either claims or taps.
            surface.removeCallbacks(singleTap)
            stroke.begin(event.eventTime)
            surface.removeCallbacks(expireHint)
            val landscape = activity.isPlaybackLandscape()
            allowSeek = !landscape || LandscapeGestures.seekEnabled
            downX = event.rawX
            downY = event.rawY
            usePager = !landscape && !surface.clear && pager != null
            vertical = when {
                landscape -> LandscapeGestures.action(event.x < surface.width / 2f)
                usePager -> LandscapeGestures.Action.EPISODE
                else -> LandscapeGestures.Action.OFF
            }
            initialSeek = if (allowSeek) seekWindow() else null
            surface.postDelayed(hold, (event.eventTime + PlaybackSwipe.HOLD_MS - SystemClock.uptimeMillis()).coerceAtLeast(0L))
            refreshFeedback()
            onInteraction()
            return
        }
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN ||
            action == MotionEvent.ACTION_POINTER_UP) {
            cancelGesture()
            return
        }
        if (!tracking || (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP)) return
        if (!canStart()) { cancelGesture(); return }
        val before = stroke.phase
        val restore = stroke.move((event.rawX - downX) / density, (event.rawY - downY) / density, allowSeek)
        val phase = stroke.phase
        if (before != phase) {
            if (phase != PlaybackSwipe.Phase.PENDING) claim()
            if (phase == PlaybackSwipe.Phase.RATE_UNLOCK || phase == PlaybackSwipe.Phase.HORIZONTAL) surface.removeCallbacks(hold)
            if (before == PlaybackSwipe.Phase.RATE_HOLD && phase == PlaybackSwipe.Phase.HORIZONTAL) {
                initialSeek = seekWindow()
                restore?.let(onSpeed)
                if (!tracking) return
            }
            if (phase == PlaybackSwipe.Phase.VERTICAL) initialLevel = currentLevel()
        }
        if (phase == PlaybackSwipe.Phase.HORIZONTAL && stroke.seekArmed) {
            val base = initialSeek
            val window = seekWindow()
            setPreview(if (base != null && window != null) PlaybackSeekWindow(
                PlaybackSwipe.seekTarget(base.position, window.duration, stroke.dx), window.duration) else null)
        } else if (phase == PlaybackSwipe.Phase.VERTICAL) {
            when (vertical) {
                LandscapeGestures.Action.EPISODE -> {
                    if (usePager) pager?.previewSwipe(stroke.dy * density)
                    surface.showAdjustment(episodeHint(stroke.dy))
                }
                LandscapeGestures.Action.BRIGHTNESS, LandscapeGestures.Action.VOLUME -> adjustLevel(
                    (initialLevel - stroke.dy * density / (surface.height * .65f).coerceAtLeast(1f)).coerceIn(0f, 1f))
                LandscapeGestures.Action.OFF -> Unit
            }
        }
        if (!tracking) return
        if (action == MotionEvent.ACTION_UP) finish(event.eventTime, phase) else refreshFeedback()
    }

    private fun finish(now: Long, phase: PlaybackSwipe.Phase) {
        val result = stroke.release(now)
        val target = seekPreview?.position
        endStroke()
        result.restoreSpeed?.let(onSpeed)
        refreshFeedback()
        if (!canStart()) {
            pager?.cancelSwipe()
            cancelTap()
            return
        }
        stroke.hintExpiresAt?.let {
            surface.postDelayed(expireHint, (it - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        }
        val step = when (result.action) {
            PlaybackSwipe.Action.PREVIOUS -> -1
            PlaybackSwipe.Action.NEXT -> 1
            else -> 0
        }
        if (phase == PlaybackSwipe.Phase.VERTICAL && vertical == LandscapeGestures.Action.EPISODE) {
            if (usePager) pager?.finishSwipe(step) else if (step != 0) onEpisode(step)
        }
        when (result.action) {
            PlaybackSwipe.Action.SEEK -> if (target != null && seekWindow() != null) onSeek(target)
            PlaybackSwipe.Action.TAP -> confirmTap(now)
            else -> cancelTap()
        }
        onInteraction()
    }

    private fun claim() {
        cancelTap()
        if (!interceptHeld) {
            interceptHeld = true
            surface.parent?.requestDisallowInterceptTouchEvent(true)
        }
    }

    private fun confirmTap(now: Long) {
        if (surface.clear || onDoubleTap == null) {
            cancelTap()
            if (surface.clear) onClearTap() else onTap()
        } else {
            when (tapRouter.accept(now)) {
                PlaybackTapRouter.Decision.PENDING_SINGLE -> surface.postDelayed(singleTap, 300L)
                PlaybackTapRouter.Decision.DOUBLE -> {
                    cancelTap()
                    onDoubleTap.invoke()
                }
                PlaybackTapRouter.Decision.SINGLE_THEN_PENDING -> {
                    onTap()
                    surface.postDelayed(singleTap, 300L)
                }
            }
        }
    }

    fun cancelTap() {
        tapRouter.cancel()
        surface.removeCallbacks(singleTap)
    }

    fun cancelGesture(resetLock: Boolean = false) {
        cancelTap()
        surface.removeCallbacks(expireHint)
        val restore = stroke.cancel(resetLock)
        endStroke()
        pager?.cancelSwipe()
        surface.cancelTrack()
        restore?.let(onSpeed)
        refreshFeedback()
    }

    private fun endStroke() {
        surface.removeCallbacks(hold)
        if (interceptHeld) surface.parent?.requestDisallowInterceptTouchEvent(false)
        interceptHeld = false
        initialSeek = null
        surface.showAdjustment(null)
        setPreview(null)
    }

    private fun setPreview(preview: PlaybackSeekWindow?) {
        if (preview == seekPreview) return
        seekPreview = preview
        if (preview == null) seekHud.hide()
        onPreviewChanged()
    }

    fun refreshFeedback() {
        val preview = seekPreview
        val holdSpeed = if (stroke.phase == PlaybackSwipe.Phase.RATE_HOLD) speed() else null
        val anchor = surface.updateFeedback(stroke.hintAt(SystemClock.uptimeMillis()), holdSpeed, preview)
        if (preview != null && anchor != null) {
            seekHud.show(anchor.line, (preview.position.toDouble() / preview.duration).toFloat(),
                "${playbackGestureTime(preview.position)} / ${playbackGestureTime(preview.duration)}", coverUrl(), anchor.times)
        } else if (preview != null) seekHud.hide()
    }

    private fun currentLevel(): Float = when (vertical) {
        LandscapeGestures.Action.BRIGHTNESS -> activity.window.attributes.screenBrightness.takeIf { it >= 0f }
            ?: (Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
        LandscapeGestures.Action.VOLUME -> audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume()
        else -> 0f
    }

    private fun maxVolume() = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private fun adjustLevel(level: Float) {
        when (vertical) {
            LandscapeGestures.Action.BRIGHTNESS -> {
                val params = activity.window.attributes
                val brightness = level.coerceAtLeast(.01f)
                if (params.screenBrightness != brightness) {
                    params.screenBrightness = brightness
                    activity.window.attributes = params
                }
                surface.showAdjustment("亮度 ${(brightness * 100).roundToInt()}%")
            }
            LandscapeGestures.Action.VOLUME -> {
                val max = maxVolume()
                val value = (level * max).roundToInt()
                val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (value != current && !audio.isVolumeFixed) {
                    runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0) }
                }
                surface.showAdjustment("音量 ${(audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()}%")
            }
            else -> Unit
        }
    }
}

internal fun playbackGestureTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0L) / 1000L
    return "%02d:%02d".format(seconds / 60L, seconds % 60L)
}

internal fun playbackEpisodeHint(dy: Float, index: Int, count: Int): String? = when {
    dy > 0f && index <= 0 -> "已经是第一集"
    dy < 0f && index >= count - 1 -> "已经是最后一集"
    abs(dy) <= 24f -> null
    dy < 0f -> "松手看下一集"
    else -> "松手看上一集"
}
