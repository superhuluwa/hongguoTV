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
import java.util.ArrayDeque
import kotlin.random.Random

/**
 * 弹幕随播放进度滚动，暂停与倍速变化沿用播放时钟。
 * 新到弹幕优先入场，拥挤时转入补充队列，在新弹幕空档随机补入。
 * 补充队列只在积压超出上限时丢弃最旧部分，避免固定超时把两波之间的供给清空。
 * 同屏及队列中的相同文字只保留一条，切集时只保留已经在屏上滚动的弹幕。
 */
class DanmakuView(context: Context, textSizeSp: Float = 20f, crossMs: Long = 9_000L) : View(context) {
    private data class Active(
        val startMs: Long,
        val text: String,
        val width: Float,
        val track: Int,
        val carriedOver: Boolean = false,
    )

    private data class Pending(val comment: Danmaku, val text: String, val width: Float, val queuedAtMs: Long)

    private val active = ArrayList<Active>()
    private val incoming = ArrayDeque<Pending>()
    private val pending = ArrayList<Pending>()
    private var freshLaunched = 0
    private var queuedLaunched = 0
    private var droppedQueued = 0
    private var nextLaunchMs = 0L
    private var nextTrack = 0
    var loader: DanmakuLoader? = null
        private set
    private var positionProvider: () -> Long = { 0L }
    private var needMore: (Long) -> Unit = {}
    private var lastPumpAt = 0L
    private var lastStatusAt = 0L
    private var lastEmit = -1L
    private var emitFromMs = 0L
    private var lastBuffered = -1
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
            incoming.clear()
            pending.clear()
            nextLaunchMs = animationPositionMs
            nextTrack = 0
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
        lastStatusAt = 0L
        freshLaunched = 0
        queuedLaunched = 0
        droppedQueued = 0
        running = true
        dirty = true
        visibility = VISIBLE
        postOnAnimation(frame)
    }

    fun setBlockedFilter(filter: (String) -> Boolean) {
        blocked = filter
        active.removeAll { blocked(it.text) }
        incoming.removeAll { blocked(it.comment.text) || blocked(it.text) }
        pending.removeAll { blocked(it.comment.text) || blocked(it.text) }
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
        incoming.clear()
        pending.clear()
        nextLaunchMs = animationPositionMs
        nextTrack = 0
        lastEmit = -1L
        emitFromMs = 0L
        emitted.clear()
        lastBuffered = -1
    }

    /** Playback jumped; only this episode's comments belong to the old position. */
    fun seekTo(positionMs: Long) {
        // 下一集跳片头或定位进度时，上集已经显示的弹幕仍应完整播完。
        active.removeAll { !it.carriedOver }
        incoming.clear()
        pending.clear()
        nextLaunchMs = animationPositionMs
        nextTrack = 0
        lastEmit = positionMs.coerceAtLeast(0)
        emitFromMs = lastEmit
        emitted.clear()
        lastBuffered = -1
        dirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        relayout()
        active.clear()
        incoming.clear()
        pending.clear()
        nextLaunchMs = animationPositionMs
        nextTrack = 0
        lastEmit = -1L
        emitFromMs = positionProvider().coerceAtLeast(0)
        emitted.clear()
        lastBuffered = -1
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
        // 先移除已滚出屏幕的弹幕，再判断文字去重和轨道入口。
        if (active.removeAll { x(it) + it.width < 0 }) dirty = true
        if (position > lastEmit) {
            val buffered = loader.buffered
            // 只有新数据到达时回看最近几秒，避免电视每帧重复处理整批历史弹幕。
            val from = if (buffered != lastBuffered) maxOf(emitFromMs, position - LATE_ARRIVAL_MS) else lastEmit
            lastBuffered = buffered
            for (comment in loader.between(from, position)) {
                val key = if (comment.id.isNotEmpty()) "id:${comment.id}" else "anonymous:${comment.offsetMs}:${comment.text}"
                if (emitted.add(key)) enqueue(comment)
            }
            launchPending()
            lastEmit = position
            dirty = true
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStatusAt >= 5_000L) {
            lastStatusAt = now
            RuntimeLog.add("弹幕显示：positionMs=$position buffered=${loader.buffered} active=${active.size} pending=${incoming.size+pending.size} fresh=${incoming.size} queued=${pending.size} freshSent=$freshLaunched queuedSent=$queuedLaunched discarded=$droppedQueued visibility=$visibility size=${width}x$height")
            freshLaunched = 0
            queuedLaunched = 0
            droppedQueued = 0
        }
        if (position > 0 && now - lastPumpAt > 1_000) {
            lastPumpAt = now
            needMore(position)
        }
        if (dirty) {
            dirty = false
            invalidate()
        }
    }

    private fun enqueue(comment: Danmaku) {
        if (blocked(comment.text)) return
        val text = DanmakuEmoji.display(comment.text).trim()
        if (text.isEmpty() || active.any { it.text == text }) return
        // 相同文字以新到的一条为准，旧队列不能挡住更新的弹幕。
        incoming.removeAll { it.text == text }
        pending.removeAll { it.text == text }
        incoming.addLast(Pending(comment, text, paint.measureText(text), animationPositionMs))
    }

    /** 未能及时入场的新弹幕转入补充队列，保留到有空位时随机补入。 */
    private fun queueWaitingComments() {
        while (incoming.isNotEmpty() && animationPositionMs - incoming.peekFirst().queuedAtMs >= FRESH_PRIORITY_MS) {
            pending.add(incoming.removeFirst())
        }
        val overflow = pending.size - MAX_PENDING
        if (overflow > 0) {
            pending.subList(0, overflow).clear()
            droppedQueued += overflow
        }
    }

    /** 新弹幕始终优先；空档随机补旧弹幕，按实际入场时刻从右侧滚动。 */
    private fun launchPending() {
        queueWaitingComments()
        if ((incoming.isEmpty() && pending.isEmpty()) || pxPerMs <= 0f || animationPositionMs < nextLaunchMs) return
        val widthF = width.toFloat()
        for (offset in 0 until tracks) {
            val track = (nextTrack + offset) % tracks
            val last = active.lastOrNull { it.track == track }
            if (last != null && x(last) + last.width >= widthF - gapPx) continue
            val item = if (incoming.isNotEmpty()) {
                freshLaunched++
                incoming.removeFirst()
            } else {
                queuedLaunched++
                pending.removeAt(Random.nextInt(pending.size))
            }
            active.add(Active(animationPositionMs, item.text, item.width, track))
            // 行间错峰、轮流使用轨道，避免同一批弹幕同时出现又同时滚完。
            nextLaunchMs = animationPositionMs + MIN_LAUNCH_GAP_MS
            nextTrack = (track + 1) % tracks
            return
        }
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
        private const val MAX_PENDING = 180
        private const val FRESH_PRIORITY_MS = 1_000L
        private const val MIN_LAUNCH_GAP_MS = 250L
        private const val LATE_ARRIVAL_MS = 5_000L
        private const val SEEK_TOLERANCE_MS = 250L
        private const val SEEK_FORWARD_MS = 1_000L
    }
}
