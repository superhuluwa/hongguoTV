// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.Detail
import com.hongguotv.core.SeasonSnapshot
import com.hongguotv.core.Series
import com.hongguotv.core.seasonLabels
import com.hongguotv.core.seriesTitleWithoutSeason
import kotlin.math.abs

/** 手机选集：竖屏从底部展开，横屏全屏从右侧滑入；两者共用分季与点播。 */
class PhoneEpisodeSheet(
    private val activity: Activity,
    data: Detail,
    current: Int,
    private val landscape: Boolean,
    private val loadSeason: (Series, (Detail?) -> Unit) -> Unit,
    private val onSelect: (Detail, Int) -> Unit,
    private val onDismiss: () -> Unit,
    private var previewAspectRatio: Float? = null,
    private val onPanelEdgeChanged: (Int) -> Unit = {},
    private val onAnimationProgress: (Float) -> Unit = {},
    private val availableEpisodes: Set<Int>? = null,
) {
    private data class Selection(val detail: Detail, val index: Int)

    private var playingDetail = data
    private var playingIndex = current
    private var browsedSeasonId = data.series.id
    private var seasons = emptyList<Series>()
    private var labels = emptyMap<String, String>()
    private val seasonDetails = mutableMapOf<String, Detail>()
    private val loadingSeasons = mutableSetOf<String>()
    private lateinit var seriesTitle: TextView
    private lateinit var seasonBadge: TextView
    private lateinit var seasonScroll: HorizontalScrollView
    private lateinit var seasonStrip: SeasonButtonStrip
    private lateinit var episodeStatus: TextView
    private lateinit var episodeGrid: EpisodeGrid

    private fun dp(v: Int): Int {
        return PhoneUi.dp(activity, v)
    }

    private fun text(size: Float, color: Int = PRIMARY_TEXT): TextView {
        return PhoneUi.text(activity, "", size, color)
    }

    private fun choiceBackground(fill: Int, radius: Int): RippleDrawable {
        return RippleDrawable(
            ColorStateList.valueOf(PRESS_OVERLAY),
            PortraitStyle.shape(activity, fill, radius),
            PortraitStyle.shape(activity, Color.WHITE, radius),
        )
    }

    private val dialog = object : Dialog(activity) {
        override fun dismiss() = requestDismiss()
        fun dismissImmediately() = super.dismiss()
    }
    private var content: FrameLayout? = null
    private var panel: View? = null
    private var backdrop: View? = null
    private var motion: ValueAnimator? = null
    private var motionProgress = 0f
    private var entranceStarted = false
    private var closing = false
    private var pendingSelection: Selection? = null

    fun show() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setOnDismissListener {
            closing = true
            cancelMotion()
            val selected = pendingSelection
            pendingSelection = null
            content = null; panel = null; backdrop = null
            onDismiss()
            // 先完成收起和位置恢复，再切集，避免重建播放器打断动画。
            if (selected != null) onSelect(selected.detail, selected.index)
        }
        dialog.setContentView(build())
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setWindowAnimations(0)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            decorView.setPadding(0, 0, 0, 0)
            if (landscape && Build.VERSION.SDK_INT >= 28) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            // 背景只由内容遮罩控制，避免系统调暗与自绘遮罩叠加。
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(-1, -1)
            if (landscape) {
                val controller = WindowCompat.getInsetsController(this, decorView)
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        // 面板登记到统一弹窗栈，播放控制条据此判断弹窗状态
        TvDialog.register(dialog)
    }

    /** 页面退出或旧弹框替换时立即清理，不让动画继续持有旧播放器。 */
    fun dismiss() {
        pendingSelection = null
        closing = true
        cancelMotion()
        applyMotion(0f)
        if (dialog.isShowing) dialog.dismissImmediately()
    }

    private fun requestDismiss(selection: Selection? = null) {
        if (!dialog.isShowing || closing) return
        if (activity.isFinishing || activity.isDestroyed) { dismiss(); return }
        closing = true
        pendingSelection = selection
        if (panel?.isLaidOut == true) {
            animateMotion(0f)
        } else {
            cancelMotion()
            applyMotion(0f)
            dialog.dismissImmediately()
        }
    }

    private fun cancelMotion() {
        val previous = motion
        motion = null
        previous?.cancel()
    }

    private fun animateMotion(target: Float) {
        cancelMotion()
        if (motionProgress == target) {
            applyMotion(target)
            if (target == 0f) dialog.dismissImmediately()
            return
        }
        val animator = ValueAnimator.ofFloat(motionProgress, target)
        motion = animator
        animator.duration = (300 * abs(target - motionProgress)).toLong().coerceAtLeast(1L)
        animator.interpolator = PathInterpolator(0.22f, 0f, 0.2f, 1f)
        animator.addUpdateListener { applyMotion(it.animatedValue as Float) }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (motion !== animation) return
                motion = null
                if (target == 0f) dialog.dismissImmediately()
            }
        })
        animator.start()
    }

    private fun applyMotion(progress: Float) {
        motionProgress = progress.coerceIn(0f, 1f)
        panel?.let {
            if (landscape) it.translationX = it.width * (1f - motionProgress)
            else it.translationY = it.height * (1f - motionProgress)
        }
        backdrop?.alpha = motionProgress
        // 弹框和视频使用同一个动画进度，避免先后启动产生错位。
        onAnimationProgress(motionProgress)
    }

    fun updatePreviewAspectRatio(aspectRatio: Float?) {
        if (previewAspectRatio == aspectRatio) return
        previewAspectRatio = aspectRatio
        backdrop?.setBackgroundColor(backdropColor())
        content?.requestLayout()
    }

    // 预览视频保持原亮度；普通选集只保留轻量遮罩。
    private fun backdropColor(): Int {
        return if (landscape || previewAspectRatio != null) Color.TRANSPARENT else Color.argb(82, 0, 0, 0)
    }

    private fun build(): View {
        val root = FrameLayout(activity)
        val scrim = View(activity).apply {
            setBackgroundColor(backdropColor())
            alpha = 0f
            contentDescription = "关闭选集"
            setOnClickListener { requestDismiss() }
        }
        backdrop = scrim
        root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        content = root
        val sheet = SheetPanel().apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(PANEL_SURFACE)
                val corner = dp(if (landscape) 20 else 24).toFloat()
                cornerRadii = if (landscape) floatArrayOf(corner, corner, 0f, 0f, 0f, 0f, corner, corner)
                    else floatArrayOf(corner, corner, corner, corner, 0f, 0f, 0f, 0f)
            }
            isClickable = true
        }
        panel = sheet
        ViewCompat.setAccessibilityPaneTitle(sheet, "选集")
        val horizontalPadding = dp(if (landscape) 12 else 16)
        val alignmentInset = dp(CELL_GAP / 2)
        PhoneInsets.listen(root) { topInset, bottomInset, _ ->
            sheet.topInset = topInset
            sheet.drawerSideInset = if (landscape) PhoneInsets.sideIndicator else 0
            val topPadding = if (landscape) dp(16) + topInset else dp(20)
            sheet.setPadding(horizontalPadding, topPadding, horizontalPadding + sheet.drawerSideInset, dp(8) + bottomInset)
            sheet.requestLayout()
        }
        sheet.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            val location = IntArray(2)
            root.getLocationOnScreen(location)
            onPanelEdgeChanged(if (landscape) location[0] + view.left else location[1] + view.top)
            applyMotion(motionProgress)
            if (!entranceStarted && !closing) {
                entranceStarted = true
                animateMotion(1f)
            }
        }

        sheet.addView(buildHeader(), PhoneUi.lp(-2).apply {
            marginStart = alignmentInset
            marginEnd = alignmentInset
        })

        val seasonLine = PhoneUi.row(activity)
        seasonScroll = HorizontalScrollView(activity).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            addView(seasonLine, FrameLayout.LayoutParams(-2, -2))
        }
        seasonStrip = SeasonButtonStrip(seasonScroll, seasonLine, ::seasonButton)
        sheet.addView(seasonScroll, PhoneUi.lp().apply {
            marginStart = alignmentInset
            marginEnd = alignmentInset
            topMargin = dp(8)
        })
        sheet.addView(View(activity).apply { setBackgroundColor(DIVIDER_COLOR) }, PhoneUi.lp(-1, dp(1)).apply {
            marginStart = alignmentInset
            marginEnd = alignmentInset
            topMargin = dp(8)
        })

        episodeGrid = EpisodeGrid()
        episodeStatus = text(13f, SECONDARY_TEXT).apply {
            gravity = Gravity.CENTER
            setOnClickListener { seasons.firstOrNull { it.id == browsedSeasonId }?.let(::browseSeason) }
        }
        val episodeBody = FrameLayout(activity).apply {
            addView(episodeGrid, FrameLayout.LayoutParams(-1, -2))
            addView(episodeStatus, FrameLayout.LayoutParams(-1, -2))
        }
        sheet.addView(episodeBody, PhoneUi.lp().apply { topMargin = dp(12) })
        root.addView(sheet, if (landscape) FrameLayout.LayoutParams(-2, -1, Gravity.RIGHT)
            else FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        updatePlayback(playingDetail, playingIndex)
        return root
    }

    private fun buildHeader(): View {
        seriesTitle = text(if (landscape) 20f else 22f).apply {
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this, true)
        }
        seasonBadge = text(12f, SEASON_ACCENT).apply {
            gravity = Gravity.CENTER
            maxWidth = dp(112)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = PortraitStyle.shape(activity, SEASON_SURFACE, 8)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        return PhoneUi.row(activity).apply {
            isBaselineAligned = false
            minimumHeight = dp(32)
            addView(seriesTitle, LinearLayout.LayoutParams(-2, -2, 1f))
            addView(seasonBadge, PhoneUi.lp(-2).apply { marginStart = dp(8) })
        }
    }

    /** 分季回填及自动切集更新当前集，不覆盖用户正在浏览的季。 */
    fun updatePlayback(data: Detail, index: Int) {
        if (closing) return
        playingDetail = data
        playingIndex = index
        var locate = seasons.isEmpty()
        val rows = if (availableEpisodes != null) listOf(data.series) else SeasonSnapshot.ordered(listOf(data.series) + data.sameName)
        if (rows != seasons) {
            seasons = rows
            labels = seasonLabels(rows)
            if (rows.none { it.id == browsedSeasonId }) {
                browsedSeasonId = data.series.id
                locate = true
            }
            renderSeasonHeader(revealSelection = locate)
        }
        renderEpisodes(locate)
    }

    private fun seasonButton(season: Series): TextView {
        return text(14f).apply {
            tag = season.id
            layoutParams = PhoneUi.lp(-2).apply { marginEnd = dp(8) }
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(64)
            maxWidth = dp(152)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isFocusable = true
            setOnClickListener { seasons.firstOrNull { it.id == tag }?.let(::browseSeason) }
        }
    }

    private fun renderSeasonHeader(revealSelection: Boolean) {
        val season = seasons.first { it.id == browsedSeasonId }
        seriesTitle.text = seriesTitleWithoutSeason(season.title)
        seasonBadge.text = labels.getValue(season.id)
        val wasVisible = seasonScroll.visibility == View.VISIBLE
        seasonScroll.visibility = if (seasons.size > 1) View.VISIBLE else View.GONE
        if (seasons.size <= 1) return
        val buttons = seasonStrip.update(seasons, browsedSeasonId) { button, season ->
            val selected = season.id == browsedSeasonId
            button.text = labels.getValue(season.id)
            button.isSelected = selected
            button.setTextColor(if (selected) SEASON_ACCENT else SECONDARY_TEXT)
            button.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            button.background = InsetDrawable(
                choiceBackground(if (selected) SEASON_SURFACE else Color.TRANSPARENT, 18),
                0, dp(6), 0, dp(6),
            )
            button.setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        if (!wasVisible || revealSelection) OneShotPreDrawListener.add(seasonScroll) {
            buttons.firstOrNull { it.isSelected }?.let { button ->
                // 布局完成后按按钮中心定位，首尾位置由滚动容器限制在有效范围内。
                val viewportWidth = seasonScroll.width - seasonScroll.paddingLeft - seasonScroll.paddingRight
                seasonScroll.scrollTo(button.left + button.width / 2 - viewportWidth / 2, 0)
            }
        }
    }

    private fun browseSeason(season: Series) {
        if (closing) return
        browsedSeasonId = season.id
        renderSeasonHeader(revealSelection = true)
        val shouldLoad = season.id != playingDetail.series.id && season.id !in seasonDetails && loadingSeasons.add(season.id)
        renderEpisodes(locate = true)
        if (shouldLoad) loadSeason(season) { loaded ->
            if (!closing) {
                loadingSeasons.remove(season.id)
                if (loaded != null) seasonDetails[season.id] = loaded
                if (browsedSeasonId == season.id) renderEpisodes(locate = true)
            }
        }
    }

    private fun browsedDetail(): Detail? {
        return if (browsedSeasonId == playingDetail.series.id) playingDetail else seasonDetails[browsedSeasonId]
    }

    private fun renderEpisodes(locate: Boolean) {
        val data = browsedDetail()
        val count = data?.episodes?.size ?: 0
        val loading = browsedSeasonId in loadingSeasons
        episodeStatus.text = when {
            loading -> "正在加载分集…"
            data == null -> "分集加载失败，点此重试"
            data.series.upcoming -> "待上线"
            else -> "暂无剧集"
        }
        episodeStatus.isClickable = data == null && !loading
        episodeStatus.setTextColor(if (episodeStatus.isClickable) SEASON_ACCENT else SECONDARY_TEXT)
        episodeStatus.minHeight = maxOf(dp(64), episodeGrid.height)
        episodeStatus.visibility = if (count == 0) View.VISIBLE else View.GONE
        episodeGrid.visibility = if (count > 0) View.VISIBLE else View.GONE
        episodeGrid.showEpisodes(count, if (data?.series?.id == playingDetail.series.id) playingIndex else -1, locate)
    }

    private fun selectEpisode(index: Int) {
        val data = browsedDetail() ?: return
        val alreadyPlaying = data.series.id == playingDetail.series.id && index == playingIndex
        requestDismiss(if (alreadyPlaying) null else Selection(data, index))
    }

    private inner class SheetPanel : LinearLayout(activity) {
        var topInset = 0
        var drawerSideInset = 0

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (landscape) {
                val windowWidth = MeasureSpec.getSize(widthMeasureSpec)
                // 常用尺寸约占三分之一，宽而不撑满；窄屏也至少保留一半以上给视频。
                val drawerWidth = ((windowWidth / 3).coerceIn(dp(248), dp(328)) + drawerSideInset)
                    .coerceAtMost((windowWidth * .45f).toInt())
                super.onMeasure(MeasureSpec.makeMeasureSpec(drawerWidth, MeasureSpec.EXACTLY), heightMeasureSpec)
                return
            }
            val availableHeight = MeasureSpec.getSize(heightMeasureSpec)
            val maxHeight = (availableHeight * .7f).toInt().coerceAtLeast(1)
            val ratio = previewAspectRatio
            val height = if (ratio != null) {
                val previewHeight = (MeasureSpec.getSize(widthMeasureSpec) / ratio).toInt()
                val minHeight = (dp(if (seasons.size > 1) 244 else 200) + paddingBottom).coerceAtMost(maxHeight)
                (availableHeight - topInset - dp(16) - previewHeight).coerceIn(minHeight, maxHeight)
            } else maxHeight
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }

    private inner class EpisodeGrid : RecyclerView(activity) {
        private val spans = GridLayoutManager(activity, 1)
        private val cells = EpisodeCells()
        private var locateOnMeasure = false

        init {
            layoutManager = spans
            adapter = cells
            itemAnimator = null
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val fittingColumns = (width / dp(MIN_CELL_WIDTH + CELL_GAP)).coerceAtLeast(1)
            val columns = if (landscape) fittingColumns else minOf(PORTRAIT_COLUMNS, fittingColumns)
            if (columns != spans.spanCount) {
                spans.spanCount = columns
                locateOnMeasure = true
            }
            val height = MeasureSpec.getSize(heightMeasureSpec)
            if (locateOnMeasure && cells.count > 0 && height > 0) {
                locateOnMeasure = false
                // 只保留放得下的前序行，确保当前集不会被横屏或预览区挤出可见范围。
                val precedingRows = (height / (dp(CELL_HEIGHT) + dp(CELL_GAP)) - 1).coerceIn(0, 2)
                val anchor = (cells.playing - precedingRows * spans.spanCount).coerceAtLeast(0)
                spans.scrollToPositionWithOffset(anchor, 0)
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        fun showEpisodes(count: Int, playing: Int, locate: Boolean) {
            if (cells.count != count || cells.playing != playing) {
                cells.count = count
                cells.playing = playing
                cells.notifyDataSetChanged()
            }
            if (locate) {
                locateOnMeasure = true
                requestLayout()
            }
        }
    }

    private class EpisodeCell(view: View, val label: TextView, val icon: ImageView) : RecyclerView.ViewHolder(view)

    private inner class EpisodeCells : RecyclerView.Adapter<EpisodeCell>() {
        var count = 0
        var playing = -1

        override fun getItemCount(): Int {
            return count
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EpisodeCell {
            val cell = FrameLayout(activity).apply {
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(-1, dp(CELL_HEIGHT)).apply {
                    marginStart = dp(CELL_GAP / 2)
                    marginEnd = dp(CELL_GAP / 2)
                    bottomMargin = dp(CELL_GAP)
                }
            }
            val label = text(16f).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val icon = ImageView(activity).apply {
                setImageResource(R.drawable.ic_episode_playing)
                setColorFilter(ON_ACCENT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            cell.addView(label, FrameLayout.LayoutParams(-1, -1))
            cell.addView(icon, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(4)
                marginEnd = dp(4)
            })
            val holder = EpisodeCell(cell, label, icon)
            cell.setOnClickListener {
                val index = holder.bindingAdapterPosition
                if (index != RecyclerView.NO_POSITION) selectEpisode(index)
            }
            return holder
        }

        override fun onBindViewHolder(holder: EpisodeCell, position: Int) {
            val selected = position == playing
            val available = availableEpisodes?.contains(position) != false
            holder.icon.visibility = if (selected) View.VISIBLE else View.GONE
            holder.label.text = (position + 1).toString()
            holder.label.setTextColor(if (selected) ON_ACCENT else PRIMARY_TEXT)
            holder.label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            holder.itemView.apply {
                background = choiceBackground(if (selected) SEASON_ACCENT else CELL_SURFACE, 12)
                isEnabled = available
                isSelected = selected
                alpha = if (available) 1f else .3f
                contentDescription = "第${position + 1}集" + if (!available) "，尚未缓存" else if (selected) "，当前播放" else ""
            }
        }
    }

    private companion object {
        const val PORTRAIT_COLUMNS = 5
        const val MIN_CELL_WIDTH = 48
        const val CELL_HEIGHT = 48
        const val CELL_GAP = 8

        val PANEL_SURFACE = 0xFF18181C.toInt()
        val CELL_SURFACE = 0xFF29292F.toInt()
        val DIVIDER_COLOR = 0xFF333339.toInt()
        val PRIMARY_TEXT = 0xFFF6F4F5.toInt()
        val SECONDARY_TEXT = 0xFFB7B5C0.toInt()
        val SEASON_SURFACE = 0xFF3B282B.toInt()
        val SEASON_ACCENT = 0xFFFF9388.toInt()
        val ON_ACCENT = 0xFF351719.toInt()
        val PRESS_OVERLAY = 0x22FFFFFF
    }
}
