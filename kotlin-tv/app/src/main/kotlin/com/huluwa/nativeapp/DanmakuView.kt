// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import com.hongguotv.core.Danmaku
import com.hongguotv.core.DanmakuEmoji
import com.hongguotv.core.DanmakuLoader
import com.hongguotv.core.DanmakuPrefs

/**
 * Lightweight rolling-comment overlay. Playback advances a continuous animation clock: a
 * comment enters when playback crosses its anchor and drifts left at a fixed speed. Episode
 * transitions retain visible comments until they leave the screen; pauses and speed changes
 * still follow playback. Comments are assigned
 * to the first track whose previous comment has fully entered; when every track is busy the
 * comment is dropped, matching common danmaku behavior. Identical rendered text appears
 * only once on screen, even when the source supplies distinct comment IDs or emoji codes.
 */
class DanmakuView(context: Context, textSizeSp: Float = 20f, crossMs: Long = 9_000L) : View(context) {
    private data class Active(
        val startMs: Long,
        val text: String,
        val width: Float,
        val track: Int,
        val carriedOver: Boolean = false,
    )

    private val active = ArrayList<Active>()
    var loader: DanmakuLoader? = null
        private set
    private var positionProvider: () -> Long = { 0L }
    private var needMore: (Long) -> Unit = {}
    private var lastPumpAt = 0L
    private var lastEmit = -1L
    private var emitFromMs = 0L
    // 滑动读取最近几秒，已经处理的弹幕不重复发射，允许网络晚到的数据补显。
    private val emitted = HashSet<String>()
    // 连续动画坐标独立于逐集播放坐标，下一集从零开始时屏上弹幕不会倒退。
    private var animationPositionMs = 0L
    private var episodeTransitionPending = false
    private var running = false
    private var dirty = false
    private var pxPerMs = 0f
    private var tracks = 1
    private var trackHeight = 0f
    private val baseTextSize = textSizeSp * resources.displayMetrics.scaledDensity
    private val baseCrossMs = crossMs
    private var currentCrossMs = crossMs
    private var maxTracks = Int.MAX_VALUE
    /** 命中屏蔽词的弹幕直接丢弃，不再参与轨道分配。 */
    private var blocked: (String) -> Boolean = { false }
    private val gapPx = 24 * resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = baseTextSize
        setShadowLayer(textSize / 6f, 0f, 0f, Color.BLACK)
    }

    init {
        isFocusable = false
        visibility = GONE
    }

    /**
     * Applies the user's rendering preferences. Layout-affecting changes (font size, row cap)
     * clear on-screen comments; opacity and speed apply to what is already flying.
     */
    fun applyPrefs(opacityPct: Int, font: Int, speed: Int, rows: Int) {
        val oldTextSize = paint.textSize
        val oldMaxTracks = maxTracks
        paint.alpha = DanmakuPrefs.opacity(opacityPct) * 255 / 100
        paint.textSize = baseTextSize * DanmakuPrefs.fontScale(font)
        paint.setShadowLayer(paint.textSize / 6f, 0f, 0f, Color.BLACK)
        currentCrossMs = (baseCrossMs * DanmakuPrefs.speedScale(speed)).toLong().coerceAtLeast(1)
        maxTracks = DanmakuPrefs.rows(rows)
        relayout()
        if (paint.textSize != oldTextSize || maxTracks != oldMaxTracks) {
            active.clear()
            dirty = true
        }
        invalidate()
    }

    private fun relayout() {
        if (width <= 0 || height <= 0 || currentCrossMs <= 0) return
        pxPerMs = width.toFloat() / currentCrossMs
        trackHeight = paint.textSize * 1.5f
        tracks = (height / trackHeight).toInt().coerceAtLeast(1).coerceAtMost(maxTracks)
    }

    /**
     * [position] reports playback milliseconds; [needMore] is raised on the UI thread about once
     * a second while playback advances — the host should schedule [DanmakuLoader.loadUpTo] off-thread.
     */
    fun bind(loader: DanmakuLoader, position: () -> Long, needMore: (Long) -> Unit = {}) {
        unbind(preserveActive = episodeTransitionPending)
        episodeTransitionPending = false
        this.loader = loader
        positionProvider = position
        this.needMore = needMore
        lastEmit = position().coerceAtLeast(0)
        emitFromMs = lastEmit
        lastPumpAt = 0L
        running = true
        dirty = true
        visibility = VISIBLE
        postOnAnimation(frame)
    }

    fun setBlockedFilter(filter: (String) -> Boolean) {
        blocked = filter
        active.removeAll { blocked(it.text) }
        dirty = true
        invalidate()
    }

    /** 切集时只停止旧集弹幕供给，冻结屏上位置，等新集绑定后继续滚完。 */
    fun unbind(preserveActive: Boolean = false) {
        running = false
        removeCallbacks(frame)
        loader = null
        needMore = {}
        episodeTransitionPending = preserveActive
        if (preserveActive) {
            active.removeAll { x(it) + it.width < 0 }
            for (index in active.indices) active[index] = active[index].copy(carriedOver = true)
        } else {
            active.clear()
            animationPositionMs = 0L
            visibility = GONE
        }
        lastEmit = -1L
        emitFromMs = 0L
        emitted.clear()
    }

    /** Playback jumped; only this episode's comments belong to the old position. */
    fun seekTo(positionMs: Long) {
        // 下一集跳片头或定位进度时，上集已经显示的弹幕仍应完整播完。
        active.removeAll { !it.carriedOver }
        lastEmit = positionMs.coerceAtLeast(0)
        emitFromMs = lastEmit
        emitted.clear()
        dirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        relayout()
        active.clear()
        lastEmit = -1L
        emitFromMs = positionProvider().coerceAtLeast(0)
        emitted.clear()
    }

    private val frame = object : Runnable {
        override fun run() {
            if (!running) return
            step()
            postOnAnimation(this)
        }
    }

    private fun x(item: Active) = width - (animationPositionMs - item.startMs) * pxPerMs

    private fun step() {
        val loader = loader ?: return
        if (width == 0) return
        val position = positionProvider().coerceAtLeast(0)
        if (lastEmit < 0) lastEmit = position
        if (position < lastEmit - SEEK_TOLERANCE_MS || position - lastEmit > SEEK_FORWARD_MS) {
            seekTo(position)
        }
        if (position > lastEmit) animationPositionMs += position - lastEmit
        // Release expired comments before checking duplicate text and available tracks.
        if (active.removeAll { x(it) + it.width < 0 }) dirty = true
        if (position > lastEmit) {
            val from = maxOf(emitFromMs, position - LATE_ARRIVAL_MS)
            for (comment in loader.between(from, position)) {
                val key = if (comment.id.isNotEmpty()) "id:${comment.id}" else "anonymous:${comment.offsetMs}:${comment.text}"
                if (emitted.add(key)) emit(comment, position)
            }
            lastEmit = position
            dirty = true
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (position > 0 && now - lastPumpAt > 1_000) {
            lastPumpAt = now
            needMore(position)
        }
        if (dirty) {
            dirty = false
            invalidate()
        }
    }

    private fun emit(comment: Danmaku, position: Long) {
        if (pxPerMs <= 0f) return
        if (blocked(comment.text)) return
        // Expand emoji codes once here: measure and draw must see the same text.
        val text = DanmakuEmoji.display(comment.text).trim()
        // Different IDs can carry the same visible text; keep just one while it is on screen.
        if (text.isEmpty() || active.any { it.text == text }) return
        val textWidth = paint.measureText(text)
        val widthF = width.toFloat()
        for (track in 0 until tracks) {
            val last = active.lastOrNull { it.track == track }
            if (last == null || x(last) + last.width < widthF - gapPx) {
                val startMs = animationPositionMs - (position - comment.offsetMs)
                active.add(Active(startMs, text, textWidth, track))
                return
            }
        }
        // Every track is busy; drop the comment rather than overlapping.
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (active.isEmpty()) return
        val widthF = width.toFloat()
        for (item in active) {
            val x = x(item)
            if (x > widthF || x + item.width < 0) continue
            canvas.drawText(item.text, x, item.track * trackHeight + paint.textSize, paint)
        }
    }

    companion object {
        private const val LATE_ARRIVAL_MS = 5_000L
        private const val SEEK_TOLERANCE_MS = 250L
        private const val SEEK_FORWARD_MS = 1_000L
    }
}
