// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import com.hongguotv.core.PlaybackTrackGrab

/**
 * 播放页进度条：显示进度，也接受鼠标 / 触摸拖动定位。
 *
 * 为什么不用系统 SeekBar：TV 主题下它的 thumb 又小又难瞄，轨道粗细也不受控。
 * 这里轨道只画 4dp，可点区域却有 28dp——鼠标落在轨道上下十来像素都能按住，
 * 拖动时预览目标、松手后跳转。滚轮停在条上按设定步长跳转，滚在画面别处仍是换集，
 * 两种手势靠「指针有没有落在条上」天然分开。
 *
 * 按下先认领进度条，短按只在抬手定位；达到 180ms / 8dp 才绘制拖动预览。
 * 拖动预览期间对 [progress] 的写入会被忽略，避免播放 tick 拉回游标。
 *
 * 轨道粗细与配色可自定义：电视版用主题色粗轨道，手机播放页按第三方参考实现的样式
 * 传白色细线 + 小圆点（[trackColor] / [fillColor] / [thumbRadiusDp] / [trackHeightDp]）。
 */
class PlaybackSeekBar(
    context: Context,
    private val trackColor: Int = TvStyle.surface,
    private val fillColor: Int = TvStyle.accent,
    private val thumbRadiusDp: Float = 5f,
    private val trackHeightDp: Float = 4f,
) : View(context) {

    /** 进度上限，沿用旧 ProgressBar 的 0..max 口径（默认 1000）。 */
    var max: Int = 1000
        set(value) {
            field = value.coerceAtLeast(1)
            current = current.coerceIn(0, field)
            invalidateTrack()
        }

    private var current = 0

    /** 当前进度（0..max）。拖动中写入无效，见类注释。 */
    var progress: Int
        get() = current
        set(value) {
            if(dragging) return
            current = value.coerceIn(0, max)
            invalidateTrack()
        }

    var bufferedProgress: Int = 0
        set(value) {
            field = value.coerceIn(0, max)
            invalidateTrack()
        }

    var onScrubPreview: ((ratio: Float) -> Unit)? = null
    var onScrubCommit: ((ratio: Float) -> Unit)? = null
    var onScrubCancel: (() -> Unit)? = null
    internal var onScrubStateChanged: (() -> Unit)? = null
    var onScrollStep: ((direction: Int) -> Unit)? = null

    val scrubbing: Boolean get() = dragging
    internal val touchActive: Boolean get() = grab != null
    internal var stagePreviewing = false
        set(value) {
            if (field == value) return
            field = value
            invalidateTrack()
        }
    private var dragging = false
    private var progressBeforeScrub = 0
    private var pointerId = -1
    private var grab: PlaybackTrackGrab? = null
    private var lastX = 0f
    private val hold = Runnable {
        if (!isShown || !hasWindowFocus()) cancelScrub()
        else if (touchActive && !dragging) previewAt(lastX)
    }
    private var hovered = false
    private val density = resources.displayMetrics.density
    private val trackHeight = trackHeightDp * density
    private val thumbRadius = thumbRadiusDp * density
    private val thumbHoverRadius = (thumbRadiusDp + 2f) * density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = trackColor }
    private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x70FFFFFF }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
    private val previewTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4DFFFFFF }
    private val previewFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val rect = RectF()
    private var passiveIndicator: View? = null

    private fun invalidateTrack() {
        invalidate()
        passiveIndicator?.takeIf { it.visibility == VISIBLE }?.invalidate()
    }

    /** 清屏线只绘制同一个进度状态，不参与触摸、焦点或无障碍。 */
    internal fun passiveIndicator(): View = object : View(context) {
        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            // Visibility belongs to the enclosing rail, not the shared line.
        }

        override fun onDraw(canvas: Canvas) = drawTrack(canvas, width.toFloat(), height / 2f, thumbRadius, stagePreviewing)
    }.also { passiveIndicator = it }

    init {
        // 可点击才会参与触摸命中；不抢遥控焦点，焦点仍在播放控制条上
        isClickable = true
        isFocusable = false
        isFocusableInTouchMode = false
    }

    override fun onDraw(canvas: Canvas) {
        val thumb = if (hovered) thumbHoverRadius else thumbRadius
        drawTrack(canvas, width.toFloat(), height / 2f, thumb, dragging || stagePreviewing)
    }

    private fun drawTrack(canvas: Canvas, w: Float, cy: Float, thumb: Float, preview: Boolean) {
        val trackHeight = if (preview) 6f * density else trackHeight
        if (w <= trackHeight) return
        val radius = trackHeight / 2f
        rect.set(0f, cy - radius, w, cy + radius)
        canvas.drawRoundRect(rect, radius, radius, if (preview) previewTrackPaint else trackPaint)
        if (bufferedProgress > current) {
            val bufferedRight = (w * bufferedProgress / max).coerceIn(radius, w)
            rect.set(0f, cy - radius, bufferedRight, cy + radius)
            canvas.drawRoundRect(rect, radius, radius, bufferPaint)
        }
        val ratio = (current.toFloat() / max).coerceIn(0f, 1f)
        val fillRight = (w * ratio).coerceIn(radius, w)
        if(ratio > 0f) {
            rect.set(0f, cy - radius, fillRight, cy + radius)
            canvas.drawRoundRect(rect, radius, radius, if (preview) previewFillPaint else fillPaint)
        }
        if (preview) {
            val halfWidth = 2f * density
            val x = fillRight.coerceIn(halfWidth, w - halfWidth)
            rect.set(x - halfWidth, cy - 9f * density, x + halfWidth, cy + 9f * density)
            canvas.drawRoundRect(rect, halfWidth, halfWidth, previewFillPaint)
        } else {
            val r = thumb.coerceAtMost(w / 2f)
            canvas.drawCircle(fillRight.coerceIn(r, w - r), cy, r, thumbPaint)
        }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        if (!enabled) cancelScrub()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !isClickable || !isShown || !hasWindowFocus()) {
            val wasActive = touchActive
            cancelScrub()
            return wasActive
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelScrub()
                pointerId = event.getPointerId(0)
                lastX = event.x
                grab = PlaybackTrackGrab(event.eventTime, lastX / density)
                parent?.requestDisallowInterceptTouchEvent(true)
                postDelayed(hold, (event.eventTime + PlaybackTrackGrab.HOLD_MS - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                return true
            }
            MotionEvent.ACTION_MOVE -> if (touchActive) {
                val index = event.findPointerIndex(pointerId)
                if (index < 0) cancelScrub() else {
                    lastX = event.getX(index)
                    if (dragging || grab?.shouldGrab(event.eventTime, lastX / density) == true) previewAt(lastX)
                }
                return true
            }
            MotionEvent.ACTION_UP -> if (touchActive) {
                val index = event.findPointerIndex(pointerId)
                if (index < 0) cancelScrub() else {
                    val ratio = grab?.release(event.getX(index), width)
                    endScrub()
                    if (ratio != null && isEnabled && isClickable && isShown && hasWindowFocus()) {
                        onScrubCommit?.invoke(ratio)
                        performClick()
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> if (touchActive) {
                cancelScrub()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun cancelScrub() {
        if (!touchActive) return
        val wasDragging = dragging
        if (wasDragging) current = progressBeforeScrub.coerceIn(0, max)
        endScrub()
        if (wasDragging) onScrubCancel?.invoke()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelScrub()
    }

    override fun onDetachedFromWindow() {
        cancelScrub()
        super.onDetachedFromWindow()
    }

    private fun endScrub() {
        val wasDragging = dragging
        removeCallbacks(hold)
        grab?.cancel()
        grab = null
        dragging = false
        pointerId = -1
        parent?.requestDisallowInterceptTouchEvent(false)
        invalidateTrack()
        if (wasDragging) onScrubStateChanged?.invoke()
    }

    private fun previewAt(x: Float) {
        val activeGrab = grab ?: return
        if (!dragging) {
            removeCallbacks(hold)
            progressBeforeScrub = current
            dragging = true
            onScrubStateChanged?.invoke()
        }
        if (grab !== activeGrab) return // A host callback may have canceled the grab.
        val ratio = activeGrab.ratioAt(x, width)
        current = (ratio * max).toInt().coerceIn(0, max)
        invalidateTrack()
        onScrubPreview?.invoke(ratio)
    }

    /** 鼠标滚轮：只在指针停在进度条上时生效，画面其它位置的滚轮仍归换集手势。 */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (isEnabled && isClickable && !touchActive && onScrollStep != null && event.actionMasked == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            val delta = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if(delta != 0f) { onScrollStep?.invoke(if(delta > 0) 1 else -1); return true }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        when(event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER -> if(!hovered) { hovered = true; invalidate() }
            MotionEvent.ACTION_HOVER_EXIT -> if(hovered) { hovered = false; invalidate() }
        }
        return super.onHoverEvent(event)
    }
}
