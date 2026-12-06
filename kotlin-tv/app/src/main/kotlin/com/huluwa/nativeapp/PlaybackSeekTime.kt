// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 进度条和画面横滑共用的定位 HUD。
 *
 * Web 参考实现把「竖版预览卡 + 大字时间」作为一套组件，横滑时也固定在进度线
 * 上方，而不是跟着手指盖住画面。这里用原生 View 保留同样的层级、间距和定位语义。
 */
internal class PlaybackSeekTime(
    private val root: FrameLayout,
    private val loadCover: ((ImageView, String) -> Unit)? = null,
) {
    private var timeline: PlaybackTimeline? = null
    private var anchorRatio = 0f
    private var lastCover: String? = null
    private val anchorLocation = IntArray(2)
    private val rootLocation = IntArray(2)
    private var observer: ViewTreeObserver? = null
    private val place = ViewTreeObserver.OnPreDrawListener { placeHud(); true }

    private val cover = ImageView(root.context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(Color.rgb(24, 24, 28))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val card = FrameLayout(root.context).apply {
        background = GradientDrawable().apply {
            setColor(Color.argb(140, 0, 0, 0))
            setStroke(dp(1), Color.argb(220, 255, 255, 255))
            cornerRadius = dp(8).toFloat()
        }
        clipToOutline = true
        visibility = View.GONE
        elevation = dp(8).toFloat()
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }.also {
        val inset = dp(1)
        it.addView(cover, FrameLayout.LayoutParams(-1, -1).apply {
            setMargins(inset, inset, inset, inset)
        })
    }

    private val currentText = TextView(root.context).apply {
        setTextColor(Color.WHITE)
        textSize = 15f
        setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        includeFontPadding = false
        setSingleLine(true)
        fontFeatureSettings = "tnum"
    }

    private val durationText = TextView(root.context).apply {
        setTextColor(Color.argb(200, 255, 255, 255))
        textSize = 12.5f
        setTypeface(Typeface.create("sans-serif", Typeface.NORMAL))
        includeFontPadding = false
        setSingleLine(true)
        fontFeatureSettings = "tnum"
    }

    private val timeRow = LinearLayout(root.context).apply {
        gravity = Gravity.CENTER
        orientation = LinearLayout.HORIZONTAL
        addView(currentText, LinearLayout.LayoutParams(-2, -2))
        addView(durationText, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(2) })
    }

    private val hud = LinearLayout(root.context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        addView(card, LinearLayout.LayoutParams(dp(66), dp(100)))
        addView(timeRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        alpha = 1f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * [text] 接受现有宿主使用的「当前 / 总时长」格式；[coverUrl] 复用播放器现有
     * 封面加载器，不在手势层引入新的网络或缓存路径。
     */
    fun show(anchor: View, ratio: Float, text: String, coverUrl: String? = null, times: View? = null) {
        timeline = PlaybackTimeline(anchor, times)
        anchorRatio = ratio.coerceIn(0f, 1f)
        val parts = text.split(" / ", limit = 2)
        val current = parts.firstOrNull().orEmpty()
        val total = parts.getOrNull(1)?.let { " / $it" }.orEmpty()
        if (currentText.text != current) currentText.text = current
        if (durationText.text != total) durationText.text = total
        updateCover(coverUrl)
        if (hud.parent !== root) {
            root.addView(hud, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
        }
        if (observer?.isAlive != true) {
            observer = root.viewTreeObserver.also { it.addOnPreDrawListener(place) }
        }
    }

    fun hide() {
        timeline = null
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(place)
        observer = null
        if (hud.parent === root) root.removeView(hud)
    }

    private fun updateCover(url: String?) {
        val normalized = url?.takeIf { it.isNotBlank() && loadCover != null }
        if (normalized == lastCover) return
        lastCover = normalized
        card.visibility = if (normalized == null) View.GONE else View.VISIBLE
        if (normalized == null) {
            cover.setImageDrawable(null)
            return
        }
        // 清掉上一集的残影；正式图片仍由已有的封面缓存回调填充。
        cover.setImageDrawable(null)
        loadCover?.let { loader -> runCatching { loader(cover, normalized) } }
    }

    private fun dp(value: Int) = (value * root.resources.displayMetrics.density).roundToInt()

    private fun placeHud() {
        val (bar, times) = timeline ?: return
        if (!bar.isShown || root.width == 0 || bar.width == 0 || hud.width == 0 || hud.height == 0) return
        bar.getLocationInWindow(anchorLocation)
        root.getLocationInWindow(rootLocation)
        val center = anchorLocation[0] - rootLocation[0] + bar.width * anchorRatio
        val maxX = (root.width - hud.width).coerceAtLeast(0).toFloat()
        hud.translationX = (center - hud.width / 2f).coerceIn(0f, maxX)

        val lineY = anchorLocation[1] - rootLocation[1] + bar.height / 2f
        val timesY = times?.takeIf { it.isShown }?.let {
            it.getLocationInWindow(anchorLocation)
            (anchorLocation[1] - rootLocation[1]).toFloat()
        } ?: lineY
        hud.translationY = (minOf(lineY, timesY) - dp(12) - hud.height).coerceAtLeast(0f)
    }
}
