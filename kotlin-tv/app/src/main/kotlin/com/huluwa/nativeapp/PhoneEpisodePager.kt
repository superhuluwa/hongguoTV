// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/** 手机短剧整屏纵向分页：只保留相邻封面页，当前页始终复用同一个播放器。 */
internal class PhoneEpisodePager(
    context: Context,
    val content: FrameLayout,
    private val preview: (Int) -> View,
    private val onSelect: (Int) -> Boolean,
) : PlaybackVideoLayer(context) {
    private val previous = FrameLayout(context)
    private val next = FrameLayout(context)
    private var selected = -1
    private var count = 0
    private var position = 0f
    private var motion: ValueAnimator? = null
    private var selecting = false
    private var selectionRejected = false
    private var dragging = false
    private var released = false

    init {
        clipChildren = true
        addView(previous, LayoutParams(-1, -1))
        addView(next, LayoutParams(-1, -1))
        addView(content, LayoutParams(-1, -1))
    }

    /** 手势中的切集保留当前滚动位置；选集和自动连播的相邻跳转补上同样的翻页动画。 */
    fun updateEpisode(index: Int, episodeCount: Int) {
        if (released) return
        val oldIndex = selected
        selected = index
        count = episodeCount
        bindPreview(previous, index - 1)
        bindPreview(next, index + 1)
        when {
            oldIndex < 0 -> { position = index.toFloat(); applyPosition() }
            videoOnlyChild != null -> { position = index.toFloat(); applyPosition() }
            selecting || dragging || oldIndex == index -> applyPosition()
            else -> {
                cancelMotion()
                if (abs(index - oldIndex) == 1 && height > 0) {
                    position = oldIndex.toFloat()
                    applyPosition()
                    animateTo(index, selectWhileMoving = false)
                } else {
                    position = index.toFloat()
                    applyPosition()
                }
            }
        }
    }

    private fun bindPreview(container: FrameLayout, index: Int) {
        container.removeAllViews()
        container.visibility = if (index in 0 until count) View.VISIBLE else View.INVISIBLE
        if (index in 0 until count) container.addView(preview(index), LayoutParams(-1, -1))
    }

    private fun applyPosition() {
        content.translationY = (selected - position) * height
        previous.translationY = (selected - 1 - position) * height
        next.translationY = (selected + 1 - position) * height
        // 相邻封面只作翻页预览，不重复暴露按钮给无障碍服务。
        previous.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        next.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun moveTo(value: Float, selectionTarget: Int? = null) {
        position = value
        applyPosition()
        // 拖动只展示相邻页；松手后只接管已确定的目标集，避免来回跨过中线时反复切集。
        if (selectionTarget == null || selectionRejected || selectionTarget !in 0 until count ||
            selectionTarget == selected || position.roundToInt() != selectionTarget) return
        selecting = true
        try {
            selectionRejected = !onSelect(selectionTarget)
        } finally {
            selecting = false
        }
    }

    val settling: Boolean get() = motion != null

    /** The stage owns arbitration; this layer only follows a confirmed episode drag. */
    fun previewSwipe(dy: Float) {
        if (released || settling || height <= 0 || selected < 0 || videoOnlyChild != null) return
        dragging = true
        val raw = (selected - dy / height).coerceIn((selected - 1).toFloat(), (selected + 1).toFloat())
        moveTo(when {
            raw < 0f -> raw * .25f
            raw > count - 1 -> count - 1 + (raw - (count - 1)) * .25f
            else -> raw
        })
    }

    fun finishSwipe(step: Int) {
        if (released || selected < 0 || count == 0) return
        dragging = false
        selectionRejected = false
        animateTo((selected + step).coerceIn(0, count - 1), selectWhileMoving = step != 0)
    }

    /** A hold takeover or system cancel cannot leave the video translated. */
    fun cancelSwipe() {
        if (!dragging) return
        dragging = false
        moveTo(selected.toFloat())
    }

    private fun animateTo(index: Int, selectWhileMoving: Boolean) {
        cancelMotion()
        val target = index.toFloat()
        val selectionTarget = if (selectWhileMoving) index else null
        if (position == target) {
            moveTo(target, selectionTarget)
            return
        }
        val animator = ValueAnimator.ofFloat(position, target)
        motion = animator
        animator.duration = (300 * abs(target - position)).toLong().coerceIn(100L, 350L)
        animator.interpolator = PathInterpolator(.22f, 0f, .2f, 1f)
        animator.addUpdateListener { moveTo(it.animatedValue as Float, selectionTarget) }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (motion !== animation) return
                motion = null
                // 生命周期已退出或切集未获接管时，仍吸附到实际在播的这一集。
                position = selected.toFloat()
                applyPosition()
            }
        })
        animator.start()
    }

    private fun cancelMotion() {
        val previousMotion = motion
        motion = null
        previousMotion?.cancel()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cancelMotion()
        position = selected.coerceAtLeast(0).toFloat()
        applyPosition()
    }

    fun setVideoOnly(clear: Boolean) {
        videoOnlyChild = content.takeIf { clear }
        if (clear) {
            cancelMotion()
            position = selected.coerceAtLeast(0).toFloat()
            applyPosition()
        }
    }

    fun release() {
        released = true
        cancelMotion()
        dragging = false
    }
}
