// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.Detail
import com.hongguotv.core.SeasonSnapshot
import com.hongguotv.core.Series
import com.hongguotv.core.seasonLabels
import kotlin.math.abs

/** 手机选集：竖屏从底部展开，横屏全屏从右侧滑入；两者共用分季与点播。 */
class PhoneEpisodeSheet(
    private val activity: Activity,
    data: Detail,
    current: Int,
    private val landscape: Boolean,
    private val autoNext: Boolean,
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
    private lateinit var playingLabel: TextView
    private lateinit var overview: TextView
    private lateinit var seasonScroll: HorizontalScrollView
    private lateinit var seasonStrip: SeasonButtonStrip
    private lateinit var episodeStatus: TextView
    private lateinit var episodeGrid: EpisodeGrid
    private val muted = Color.rgb(178, 170, 176)
    private val seasonAccent = Color.rgb(255, 145, 135)

    private fun dp(v: Int): Int {
        return PhoneUi.dp(activity, v)
    }

    private fun text(v: String, size: Float, color: Int = Color.WHITE): TextView {
        return PhoneUi.text(activity, v, size, color)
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
        val root = FrameLayout(activity).apply { setOnClickListener { requestDismiss() } }
        backdrop = View(activity).apply {
            setBackgroundColor(backdropColor())
            alpha = 0f
        }
        root.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        content = root
        val sheet = SheetPanel().apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF171717.toInt())
                val corner = dp(22).toFloat()
                cornerRadii = if (landscape) floatArrayOf(corner, corner, 0f, 0f, 0f, 0f, corner, corner)
                    else floatArrayOf(corner, corner, corner, corner, 0f, 0f, 0f, 0f)
            }
            isClickable = true
        }
        panel = sheet
        PhoneInsets.listen(root) { topInset, bottomInset, _ ->
            sheet.topInset = topInset
            sheet.drawerSideInset = if (landscape) PhoneInsets.sideIndicator else 0
            val topPadding = dp(10) + if (landscape) topInset else 0
            sheet.setPadding(dp(18), topPadding, dp(18) + sheet.drawerSideInset, dp(8) + bottomInset)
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

        overview = text("", 12f, muted).apply { maxLines = 1 }
        sheet.addView(buildHeader(), PhoneUi.lp())

        val seasonLine = PhoneUi.row(activity)
        seasonScroll = HorizontalScrollView(activity).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            addView(seasonLine, FrameLayout.LayoutParams(-2, -1))
        }
        seasonStrip = SeasonButtonStrip(seasonScroll, seasonLine, ::seasonButton)
        sheet.addView(seasonScroll, PhoneUi.lp(-1, dp(40)).apply { topMargin = dp(8) })
        sheet.addView(View(activity).apply { setBackgroundColor(0xFF302E30.toInt()) },
            PhoneUi.lp(-1, dp(1)).apply { topMargin = dp(9) })
        val episodeHeader = PhoneUi.row(activity)
        episodeHeader.addView(text("剧集", 13f), LinearLayout.LayoutParams(0, -2, 1f))
        if (!landscape) episodeHeader.addView(overview, PhoneUi.lp(-2))
        sheet.addView(episodeHeader, PhoneUi.lp(-1, dp(28)))

        episodeGrid = EpisodeGrid()
        episodeStatus = text("", 13f, muted).apply {
            gravity = Gravity.CENTER
            setOnClickListener { seasons.firstOrNull { it.id == browsedSeasonId }?.let(::browseSeason) }
        }
        val episodeBody = FrameLayout(activity).apply {
            addView(episodeGrid, FrameLayout.LayoutParams(-1, -2))
            addView(episodeStatus, FrameLayout.LayoutParams(-1, -2))
        }
        sheet.addView(episodeBody, PhoneUi.lp())
        root.addView(sheet, if (landscape) FrameLayout.LayoutParams(-2, -1, Gravity.RIGHT)
            else FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        updatePlayback(playingDetail, playingIndex)
        return root
    }

    private fun buildHeader(): View {
        val heading = text("选集", 20f).apply { setTypeface(null, Typeface.BOLD) }
        val titleRow = PhoneUi.row(activity)
        if (!landscape) titleRow.addView(heading, PhoneUi.lp(-2))
        seriesTitle = text("", 15f, 0xFFD8D2D5.toInt()).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleRow.addView(seriesTitle, LinearLayout.LayoutParams(-2, -2, 1f).apply {
            if (!landscape) marginStart = dp(8)
        })
        if (landscape) titleRow.addView(overview, PhoneUi.lp(-2).apply { marginStart = dp(8) })
        playingLabel = text("", 12f, muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setCompoundDrawablesRelativeWithIntrinsicBounds(
                activity.getDrawable(R.drawable.ic_episode_playing)?.mutate()?.apply { setTint(seasonAccent) },
                null, null, null)
            compoundDrawablePadding = dp(6)
            if (landscape) {
                background = TvStyle.shape(activity, 0xFF222020.toInt(), radius = 6)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
        }
        val titles = PhoneUi.column(activity).apply {
            addView(titleRow, PhoneUi.lp(-2))
            addView(playingLabel, PhoneUi.lp(-2).apply { topMargin = dp(5) })
        }
        val header = FrameLayout(activity).apply {
            addView(if (landscape) heading else titles, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL).apply {
                if (!landscape) marginEnd = dp(48)
            })
            addView(text("✕", 17f).apply {
                gravity = Gravity.CENTER
                contentDescription = "关闭选集"
                background = InsetDrawable(TvStyle.shape(activity, 0xFF252525.toInt(), radius = 16), dp(6))
                setOnClickListener { requestDismiss() }
            }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL))
        }
        if (!landscape) return header
        return PhoneUi.column(activity).apply {
            addView(header, PhoneUi.lp())
            addView(titles, PhoneUi.lp())
        }
    }

    /** 分季回填及自动切集只刷新在播信息，不替用户切换正在浏览的季。 */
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
            renderSeasonTabs()
        }
        val seasonLabel = if (seasons.size > 1) "${labels.getValue(data.series.id)} · " else ""
        playingLabel.text = "正在播放  ${seasonLabel}第${index + 1}集"
        renderEpisodes(locate)
    }

    private fun seasonButton(season: Series): TextView {
        return text("", 14f).apply {
            tag = season.id
            layoutParams = PhoneUi.lp(-2, -1).apply { marginEnd = dp(8) }
            gravity = Gravity.CENTER
            minWidth = dp(74)
            maxWidth = dp(156)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { seasons.firstOrNull { it.id == tag }?.let(::browseSeason) }
        }
    }

    private fun renderSeasonTabs() {
        val wasVisible = seasonScroll.visibility == View.VISIBLE
        seasonScroll.visibility = if (seasons.size > 1) View.VISIBLE else View.GONE
        if (seasons.size <= 1) return
        val buttons = seasonStrip.update(seasons, browsedSeasonId) { button, season ->
            val selected = season.id == browsedSeasonId
            button.text = labels.getValue(season.id)
            button.isSelected = selected
            button.setTextColor(if (selected) seasonAccent else 0xFFD8D2D5.toInt())
            button.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            button.background = if (selected) TvStyle.shape(activity, 0xFF392625.toInt(), 0xFF80504A.toInt(), radius = 9)
                else TvStyle.shape(activity, 0xFF242324.toInt(), radius = 9)
        }
        if (!wasVisible) OneShotPreDrawListener.add(seasonScroll) {
            buttons.firstOrNull { it.isSelected }?.let { it.requestRectangleOnScreen(Rect(0, 0, it.width, it.height), true) }
        }
    }

    private fun browseSeason(season: Series) {
        if (closing) return
        browsedSeasonId = season.id
        renderSeasonTabs()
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
        val season = seasons.first { it.id == browsedSeasonId }
        seriesTitle.text = if (landscape) season.title else "· ${season.title}"
        val count = data?.episodes?.size ?: 0
        val loading = browsedSeasonId in loadingSeasons
        val episodeCount = if (landscape) "· 共${count}集" else "共${count}集"
        overview.text = episodeCount + if (autoNext) " · 自动连播" else ""
        overview.visibility = if (count > 0) View.VISIBLE else View.GONE
        episodeStatus.text = when {
            loading -> "正在加载分集…"
            data == null -> "分集加载失败，点此重试"
            data.series.upcoming -> "待上线"
            else -> "暂无剧集"
        }
        episodeStatus.isClickable = data == null && !loading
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
        private val spans = GridLayoutManager(activity, if (landscape) 1 else PORTRAIT_COLUMNS)
        private val cells = EpisodeCells()
        private var locateOnMeasure = false

        init {
            layoutManager = spans
            adapter = cells
            itemAnimator = null
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (landscape) {
                val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
                val columns = ((width + dp(CELL_GAP)) / (dp(LANDSCAPE_CELL_WIDTH) + dp(CELL_GAP))).coerceAtLeast(1)
                if (columns != spans.spanCount) {
                    spans.spanCount = columns
                    locateOnMeasure = true
                }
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
            val cell = PhoneUi.row(activity).apply {
                gravity = Gravity.CENTER
                layoutParams = RecyclerView.LayoutParams(if (landscape) dp(LANDSCAPE_CELL_WIDTH) else -1, dp(CELL_HEIGHT)).apply {
                    if (!landscape) {
                        marginStart = dp(CELL_GAP / 2)
                        marginEnd = dp(CELL_GAP / 2)
                    }
                    bottomMargin = dp(CELL_GAP)
                }
            }
            val icon = ImageView(activity).apply {
                setImageResource(R.drawable.ic_episode_playing)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val label = text("", 16f)
            cell.addView(icon, PhoneUi.lp(dp(12), dp(12)).apply { marginEnd = dp(4) })
            cell.addView(label, PhoneUi.lp(-2))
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
            holder.label.setTextColor(if (selected) Color.WHITE else 0xFFE5E1E2.toInt())
            holder.label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            holder.itemView.apply {
                background = TvStyle.shape(activity, if (selected) 0xFFCC4338.toInt() else 0xFF292929.toInt(), radius = 9)
                isEnabled = available
                isSelected = selected
                alpha = if (available) 1f else .3f
                contentDescription = "第${position + 1}集" + if (!available) "，尚未缓存" else if (selected) "，当前播放" else ""
            }
        }
    }

    private companion object {
        const val PORTRAIT_COLUMNS = 5
        const val LANDSCAPE_CELL_WIDTH = 54
        const val CELL_HEIGHT = 46
        const val CELL_GAP = 8
    }
}
