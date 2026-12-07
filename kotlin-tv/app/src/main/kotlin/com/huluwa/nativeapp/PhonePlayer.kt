// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import androidx.core.graphics.drawable.DrawableCompat
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextClock
import android.widget.TextView
import androidx.media3.common.VideoSize
import com.hongguotv.core.Detail

private class PhonePlaybackHost(private val activity: MainActivity) {
    val episodeIndex get() = activity.phoneEpisodeIndex
    val playbackReady get() = activity.phonePlaybackReady
    val playbackPlaying get() = activity.phonePlaybackPlaying
    val clearScreen get() = activity.playbackClearScreen
    fun setClearScreen(clear: Boolean) = activity.setPlaybackClearScreen(clear)
    fun gestureSeekWindow() = activity.gestureSeekWindow()
    fun gestureSeekTo(position: Long) = activity.gestureSeekTo(position)
    fun isCurrent(ui: PhonePlayer) = activity.currentPhonePlayer === ui
    fun selectEpisode(index: Int) = activity.skipEpisodePhone(index - episodeIndex)
    fun togglePlayback() = activity.togglePlaybackPhone()
    fun retry() = activity.retryPlaybackPhone()
    fun returnToDetail() { activity.returnToDetailPhone() }
    fun showSpeedPicker() { activity.showPhoneSpeedPicker() }
    fun showEpisodePicker() { activity.showPhoneEpisodePicker() }
    fun bindSeekBar(bar: PlaybackSeekBar) = activity.bindPlaybackSeekBar(bar)
    fun playbackSpeed() = activity.phonePlaybackSpeed()
    fun setPlaybackSpeed(speed: Float) = activity.setPhonePlaybackSpeed(speed)
    fun enterFullscreen() {
        activity.enterFullscreenPhone()
        activity.applyPhoneFullscreen(true)
        if (!activity.phonePlayerIsFullscreenSkin()) activity.rebuildPhonePlayerForLayout()
    }
    fun exitFullscreen() = activity.exitFullscreenPhone()
    fun releaseFullscreen() = activity.exitFullscreenPhone(rebuild = false, restoreOrientation = false)
    fun controlsChanged() = activity.scheduleHideHud()
    fun showMore(anchor: View) = activity.showPhoneMoreMenu(anchor)
    fun isFavorite(seriesId: String) = activity.phoneLibrary.favorite(seriesId)
    fun toggleFavorite(episodeCount: Int): Boolean? {
        val series = activity.phoneCurrentSeries ?: return null
        activity.phoneFavoriteMonitor.stop()
        val saved = activity.phoneLibrary.toggle(series)
        if (saved) activity.phoneLibrary.observeFavorite(series.id, episodeCount, System.currentTimeMillis(), acknowledge = true)
        return saved
    }
}

/**
 * 手机播放页，逐项对齐第三方参考实现的播放页（同类 App 的 HongguoPlayer），
 * 同一套类同时负责「竖屏播放」与「横屏全屏」两种皮肤：
 *
 *  - 竖屏皮肤：顶部返回 / 「第 N 集」/ 倍速 / 更多，压在黑色渐变里；
 *    底部剧名 + 「第N集 | 简介」（可展开）/ 白色细线进度条 /
 *    「选集 · 全N集」整行按钮 + 收藏爱心；横向视频下方居中显示「全屏观看」
 *  - 横屏全屏皮肤（第三方参考实现 fullscreen 同款）：顶部标题变成「剧名 · 第N集」；
 *    底部换成一行紧凑控制条（播放/暂停、选集、退出全屏）和独立时间轴。
 *  - 触屏共用舞台手势：轻点播放／暂停，横滑预览进度，长按临时 2×；
 *    竖屏上下滑动切集，横屏竖滑按起手侧应用设置。清屏由独立按钮进入和退出。
 *  - 弹幕层：竖屏从标题栏下沿开始滚；横屏全屏直接顶到标题栏位置，且只在沉浸观看时显示
 *    （见 [attachDanmaku] / [syncDanmakuWithControls]）
 *
 * 方向规则：
 *  - 全屏按钮：强制竖屏 / 跟随系统 → 旋转成横屏并换成横屏全屏皮肤
 *    （见 [PhoneUi.shouldUsePhoneFullscreen]）；强制横屏直接就是 TV 播放器；
 *  - 强制横屏 / 跟随系统且横着拿（非全屏）→ 整个 App 走 TV 模式，本类不参与渲染。
 *
 * 只负责界面和手势，具体取流、进度与业务状态由宿主维护。
 */
class PhonePlayer(
    private val activity: MainActivity,
    private val loadCover: (ImageView, String) -> Unit,
) {
    private val playbackHost = PhonePlaybackHost(activity)

    private fun dp(v: Int) = PhoneUi.dp(activity, v)
    private fun text(v: String, size: Float, color: Int = Color.WHITE) = PhoneUi.text(activity, v, size, color)
    private fun row() = PhoneUi.row(activity)
    private fun column() = PhoneUi.column(activity)

    /** 整页根容器。 */
    private var host: PlaybackVideoLayer? = null
    private var touchSurface: PlaybackTouchSurface? = null
    private var playbackTouch: PlaybackTouch? = null
    private var episodePager: PhoneEpisodePager? = null
    private var episodePlaceholder: View? = null
    private var displayedEpisodeId: String? = null
    private var currentCover = ""
    private var seekHud: PlaybackSeekTime? = null
    private var pointerTaps: GestureDetector? = null
    /** 视频区：PlayerView 与弹幕层放在这里。 */
    private var videoHost: PlaybackVideoLayer? = null
    private var playerView: View? = null
    private var observedVideoFrame: View? = null
    private val videoFrameListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updatePortraitFullscreenButton() }
    private var videoAspectRatio = 0f
    private var episodeSheetTopOnScreen: Int? = null
    private var episodeSheetProgress = 0f
    private var episodePreviewOrigin: RectF? = null
    private var previewDocked = false
    /** 顶部栏 + 底部面板；横屏可按旧的无操作计时收起。 */
    private var controls: FrameLayout? = null
    /** 控件层当前是否隐藏（沉浸模式）。 */
    private var uiHidden = false

    private var topBar: LinearLayout? = null
    private var bottom: LinearLayout? = null
    private var titleText: TextView? = null
    private var speedLabel: TextView? = null
    private var currentTimeClock: TextClock? = null
    private var seriesTitleText: TextView? = null
    private var introText: TextView? = null
    private var introToggle: TextView? = null
    private var episodePickerText: TextView? = null
    private var playPauseButton: ImageView? = null
    private var seekTimes: View? = null
    private var positionText: TextView? = null
    private var durationText: TextView? = null
    private var fsEpisodeButton: TextView? = null
    private var seekBar: PlaybackSeekBar? = null
    private var favoriteButton: ImageView? = null
    private var fullscreenButton: ImageView? = null
    private var portraitFullscreenButton: View? = null
    private var centerPlay: ImageView? = null
    private var buffering: ProgressBar? = null
    private var seekStatus: TextView? = null
    private var errorBlock: View? = null
    private var errorText: TextView? = null

    private var fullscreen = false
    private var introExpanded = false
    private var currentDescription = ""
    private var currentTitle = ""
    private var episodeCount = 0
    private var favorite = false
    /** 最近一次 refresh 的播放态与时间，切换皮肤（旋转）重建控件后用来补一次显示。 */
    private var lastPlayRequested = false
    private var lastPosition = 0L
    private var lastDuration = 0L

    /** 状态栏真实高度（px）：顶部栏让位与弹幕层下移用。 */
    private var topInsetPx = 0

    // ---------------- 对外入口 ----------------

    /** 构建播放页外壳；PlayerView 与弹幕层随后由 MainActivity 放进 [videoHost]。 */
    fun render(root: FrameLayout, data: Detail, fullscreen: Boolean, waitForFirstFrame: Boolean) {
        clearRefs()
        currentTitle = data.series.title
        currentDescription = data.series.description
        currentCover = data.series.cover
        episodeCount = data.episodes.size
        favorite = playbackHost.isFavorite(data.series.id)
        // 全屏皮肤由调用方按当前方向传入：横屏重建后外壳要直接长成横屏那套，
        // 不能再闪一帧竖屏布局
        this.fullscreen = fullscreen
        // 新外壳一律先按「控件可见」起，避免沿用上一次被隐藏的状态
        uiHidden = false
        // 播放页恒黑底：状态栏图标固定白色（暖玉白主题下也不切深色图标）
        androidx.core.view.WindowCompat.getInsetsController(activity.window, root).isAppearanceLightStatusBars = false
        root.setBackgroundColor(Color.BLACK)
        val page = if (TouchControls.isHandheld(activity)) PlaybackTouchSurface(activity,
            isClear = { playbackHost.clearScreen },
            canClear = { playbackHost.playbackReady && episodePlaceholder?.visibility != View.VISIBLE && episodeSheetTopOnScreen == null },
            onClearChanged = playbackHost::setClearScreen,
        ).also { touchSurface = it } else FrameLayout(activity)
        seekHud = PlaybackSeekTime(touchSurface?.feedbackLayer ?: root, loadCover)
        val episodePage = PlaybackVideoLayer(activity)
        host = episodePage
        val pager = PhoneEpisodePager(activity, episodePage,
            preview = { index -> buildEpisodePlaceholder(index, showInfo = true) },
            onSelect = playbackHost::selectEpisode,
        )
        episodePager = pager
        page.addView(pager, FrameLayout.LayoutParams(-1, -1))

        videoHost = PlaybackVideoLayer(activity).apply {
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyEpisodeSheetTransform() }
        }
        episodePage.addView(videoHost, FrameLayout.LayoutParams(-1, -1))

        // 暂停时居中显示的大播放按钮（第三方参考实现同款）
        centerPlay = ImageView(activity).apply {
            setImageResource(R.drawable.ic_play_circle)
            setColorFilter(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.argb(89, 0, 0, 0)); shape = GradientDrawable.OVAL
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { playbackHost.togglePlayback() }
            visibility = View.GONE
        }
        videoHost?.addView(centerPlay, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))

        buffering = ProgressBar(activity).apply {
            DrawableCompat.setTint(indeterminateDrawable, Color.WHITE)
            visibility = View.GONE
        }
        videoHost?.addView(buffering, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
        seekStatus = text("正在定位", 13f).apply {
            translationY = dp(34).toFloat()
            visibility = View.GONE
        }
        videoHost?.addView(seekStatus, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        val error = column().apply {
            background = TvStyle.shape(activity, Color.argb(210, 0, 0, 0), radius = 14)
            setPadding(dp(20), dp(16), dp(20), dp(16))
            visibility = View.GONE
        }
        errorText = text("", 14f).apply { gravity = Gravity.CENTER }
        error.addView(errorText, LinearLayout.LayoutParams(-1, -2))
        error.addView(text("重新播放", 14f, TvStyle.accent).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { playbackHost.retry() }
        }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
        errorBlock = error
        videoHost?.addView(error, FrameLayout.LayoutParams(dp(240), -2, Gravity.CENTER))

        buildControls(if (fullscreen) page else episodePage)
        // 顶栏固定，视频和竖屏信息随整页翻动。
        buildTopBar(page)
        touchSurface?.let { surface ->
            seekBar?.let { surface.bindClearProgress(it, seekTimes) }
            surface.fadeDuringGesture(topBar, portraitFullscreenButton, centerPlay)
            playbackTouch = surface.bindPlaybackTouch(activity, playbackHost::gestureSeekWindow, playbackHost::gestureSeekTo,
                playing = { playbackHost.playbackPlaying }, speed = playbackHost::playbackSpeed,
                onSpeed = playbackHost::setPlaybackSpeed,
                onTap = {
                    if (uiHidden) setUiHidden(false)
                    playbackHost.togglePlayback()
                },
                onClearTap = playbackHost::togglePlayback,
                onDoubleTap = playbackHost::togglePlayback,
                canStart = { playbackHost.isCurrent(this) && activity.hasWindowFocus() &&
                    episodeSheetTopOnScreen == null && errorBlock?.visibility != View.VISIBLE },
                pager = pager,
                onEpisode = { step -> playbackHost.selectEpisode(playbackHost.episodeIndex + step) },
                episodeHint = { dy -> playbackEpisodeHint(dy, playbackHost.episodeIndex, episodeCount) },
                seekHud = checkNotNull(seekHud), coverUrl = { currentCover },
                onPreviewChanged = ::refreshGestureSeekPreview,
                onInteraction = playbackHost::controlsChanged)
        }
        videoHost?.let(::bindPointerTaps)
        page.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateVideoLayout() }
        root.addView(page, FrameLayout.LayoutParams(-1, -1))

        // 系统栏让位：竖屏皮肤顶部栏避开状态栏，底部面板避开手势条，弹幕层跟着顶部栏一起下移。
        // 横屏全屏皮肤把标题与控制条都让到刘海那一侧，所以顶栏只垫左/右安全区，不再垫上下。
        // 回调会多次派发（旋转 / 栏显隐），统一用「基础值 + inset」的幂等写法。
        PhoneInsets.listen(page) { topInset, bottomInset, _ ->
            topInsetPx = topInset
            if (fullscreen) {
                val side = PhoneInsets.sideIndicator
                topBar?.setPadding(dp(4) + side, dp(8), dp(6) + side, dp(16))
                bottom?.setPadding(side, dp(24), side, dp(8) + bottomInset)
            } else {
                topBar?.setPadding(dp(4), dp(8) + topInset, dp(6), dp(24))
                // 竖屏底部面板只让手势条；横屏皮肤的侧边安全区不影响竖屏排版
                bottom?.setPadding(0, dp(34), 0, dp(8) + bottomInset)
            }
            updateVideoLayout()
            videoHost?.findViewWithTag<View>(TAG_DANMAKU)?.let { view ->
                (view.layoutParams as? FrameLayout.LayoutParams)?.topMargin = danmakuTopMargin()
                view.requestLayout()
            }
        }

        updateEpisode(data, waitForFirstFrame)
        applyFullscreenUi()
    }

    /** 把 MainActivity 创建的 PlayerView 放进视频区最底层。 */
    fun attachPlayerView(view: View) {
        playerView = view
        videoHost?.addView(view, 0, FrameLayout.LayoutParams(-1, -1))
        val frame = view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: view
        observedVideoFrame?.removeOnLayoutChangeListener(videoFrameListener)
        observedVideoFrame = frame
        frame.addOnLayoutChangeListener(videoFrameListener)
        updateVideoLayout()
        setClearScreen(playbackHost.clearScreen)
    }

    internal fun setClearScreen(clear: Boolean) {
        cancelPlaybackGesture()
        touchSurface?.videoOnlyChild = episodePager.takeIf { clear }
        episodePager?.setVideoOnly(clear)
        host?.videoOnlyChild = videoHost.takeIf { clear }
        videoHost?.videoOnlyChild = playerView.takeIf { clear }
        applyEpisodeSheetTransform()
        playbackTouch?.refreshFeedback()
    }

    internal fun cancelPlaybackGesture(resetLock: Boolean = false) {
        playbackTouch?.cancelGesture(resetLock)
        seekBar?.cancelScrub()
        seekHud?.hide()
        cancelPointerTap()
    }

    fun updateVideoPosition(size: VideoSize) {
        videoAspectRatio = if (size.height > 0) size.width * size.pixelWidthHeightRatio / size.height else 0f
        updateVideoLayout()
    }

    /** 只有竖屏页面中的横向视频需要在选集面板上方预留播放区域。 */
    fun episodePreviewAspectRatio(): Float? = videoAspectRatio.takeIf { !fullscreen && it > 1f }

    fun setEpisodeSheetTop(topOnScreen: Int?) {
        if (topOnScreen == null || episodeSheetTopOnScreen == null) {
            episodePreviewOrigin = null
            episodeSheetProgress = 0f
        }
        episodeSheetTopOnScreen = topOnScreen
        if (topOnScreen != null) cancelPlaybackGesture()
        updateVideoLayout()
    }

    fun setEpisodeSheetProgress(progress: Float) {
        episodeSheetProgress = progress.coerceIn(0f, 1f)
        applyEpisodeSheetTransform()
    }

    /** 画面在页面中的实际位置，包含留黑边后的尺寸与播放器位移。 */
    private fun videoBoundsOnPage(): RectF? {
        val page = host ?: return null
        val view = playerView ?: return null
        val frame = view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: view
        if (frame.width <= 0 || frame.height <= 0) return null
        val pageLocation = IntArray(2)
        val frameLocation = IntArray(2)
        page.getLocationOnScreen(pageLocation)
        frame.getLocationOnScreen(frameLocation)
        val left = (frameLocation[0] - pageLocation[0]).toFloat()
        val top = (frameLocation[1] - pageLocation[1]).toFloat()
        return RectF(left, top, left + frame.width, top + frame.height)
    }

    private fun applyEpisodeSheetTransform() {
        val page = host ?: return
        val video = videoHost ?: return
        val params = video.layoutParams as FrameLayout.LayoutParams
        val targetWidth = if (params.width > 0) params.width else page.width
        val targetHeight = if (params.height > 0) params.height else page.height
        // 新视口完成布局后再应用位移，避免首帧仍按旧的整屏尺寸绘制造成跳动。
        if (video.width != targetWidth || video.height != targetHeight || video.top != params.topMargin) return
        playerView?.translationY = if (!playbackHost.clearScreen && !previewDocked && episodePreviewAspectRatio() != null) -dp(25).toFloat() else 0f
        val origin = episodePreviewOrigin
        if (previewDocked && origin != null && params.width > 0 && params.height > 0) {
            val remaining = 1f - episodeSheetProgress
            video.pivotX = params.width / 2f
            video.pivotY = 0f
            video.scaleX = 1f + (origin.width() / params.width - 1f) * remaining
            video.scaleY = 1f + (origin.height() / params.height - 1f) * remaining
            video.translationX = (origin.centerX() - page.width / 2f) * remaining
            video.translationY = (origin.top - params.topMargin) * remaining
        } else {
            video.scaleX = 1f; video.scaleY = 1f
            video.translationX = 0f; video.translationY = 0f
        }
        if (previewDocked) controls?.apply {
            alpha = if (uiHidden) 0f else 1f - episodeSheetProgress
            visibility = if (uiHidden || episodeSheetProgress == 1f) View.INVISIBLE else View.VISIBLE
        }
        updatePortraitFullscreenButton()
    }

    /** 横向视频的全屏入口贴着实际画面下沿，竖向视频与选集预览不显示。 */
    private fun updatePortraitFullscreenButton() {
        val button = portraitFullscreenButton ?: return
        val bounds = videoBoundsOnPage()
        if (fullscreen || videoAspectRatio <= 1f || episodeSheetTopOnScreen != null || bounds == null) {
            button.visibility = View.GONE
            return
        }
        val params = button.layoutParams as FrameLayout.LayoutParams
        val top = bounds.bottom.toInt() + dp(12)
        if (params.topMargin != top) {
            params.topMargin = top
            button.layoutParams = params
        }
        button.visibility = View.VISIBLE
    }

    private fun updateVideoLayout() {
        val page = host ?: return
        val video = videoHost ?: return
        val sheetTop = episodeSheetTopOnScreen
        var docked = false
        val params = if (sheetTop != null && episodePreviewAspectRatio() != null && page.width > 0 && page.height > 0) {
            val location = IntArray(2)
            page.getLocationOnScreen(location)
            val videoBottom = (sheetTop - location[1] - dp(8)).coerceIn(1, page.height)
            val availableHeight = (videoBottom - topInsetPx - dp(8)).coerceAtLeast(1)
            val videoHeight = minOf(page.width / videoAspectRatio, availableHeight.toFloat()).toInt().coerceAtLeast(1)
            val videoWidth = (videoHeight * videoAspectRatio).toInt().coerceIn(1, page.width)
            docked = true
            FrameLayout.LayoutParams(videoWidth, videoHeight, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = videoBottom - videoHeight
            }
        } else {
            FrameLayout.LayoutParams(-1, -1)
        }
        if (docked && !previewDocked && episodePreviewOrigin == null) {
            episodePreviewOrigin = videoBoundsOnPage()
        }
        val previous = video.layoutParams as FrameLayout.LayoutParams
        if (previous.width != params.width || previous.height != params.height ||
            previous.gravity != params.gravity || previous.topMargin != params.topMargin) {
            video.layoutParams = params
        }
        if (previewDocked != docked) {
            previewDocked = docked
            listOfNotNull(controls, topBar).forEach { layer ->
                layer.animate().cancel()
                layer.alpha = if (uiHidden) 0f else 1f
                layer.visibility = if (docked) View.INVISIBLE else if (uiHidden) View.GONE else View.VISIBLE
            }
            video.findViewWithTag<View>(TAG_DANMAKU)?.let { view ->
                (view.layoutParams as? FrameLayout.LayoutParams)?.topMargin = danmakuTopMargin()
                view.requestLayout()
            }
        }
        applyEpisodeSheetTransform()
    }

    /**
     * 弹幕层挂在视频区，上沿按皮肤走：
     *  - 竖屏：让出顶部标题栏（第三方参考实现同款），第一行弹幕不被返回键与倍速压住；
     *  - 横屏全屏：直接顶到顶部标题栏的位置（标题栏那一行控件占位），沉浸观看时
     *    控件整层淡出，弹幕就成为画面最上方的那一排。
     */
    fun attachDanmaku(view: View) {
        view.tag = TAG_DANMAKU
        videoHost?.addView(view, if (playerView == null) 0 else 1, FrameLayout.LayoutParams(-1, -1).apply { topMargin = danmakuTopMargin() })
        // 横屏全屏只在沉浸（控件隐藏）时显示弹幕
        if (view.visibility != View.GONE) {
            view.visibility = if (fullscreen && !uiHidden) View.INVISIBLE else View.VISIBLE
        }
    }

    /** 弹幕层上边距（px）：横屏贴着标题栏顶部，竖屏让出标题栏整行。 */
    private fun danmakuTopMargin(): Int = if (fullscreen || previewDocked) 0 else dp(DANMAKU_TOP_DP) + topInsetPx

    /** 屏幕最底部离线状态条（含条上方的原因提示）：压在视频区底部，不挡控件。 */
    fun attachCacheStrip(view: View) {
        videoHost?.addView(view, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    }

    /** 切集 / 详情刷新时更新标题、集号与简介；连续播放保持视频可见，不等待新的首帧回调。 */
    fun updateEpisode(data: Detail, waitForFirstFrame: Boolean = true) {
        cancelPlaybackGesture(resetLock = true)
        currentTitle = data.series.title
        currentDescription = data.series.description
        currentCover = data.series.cover
        episodeCount = data.episodes.size
        val index = playbackHost.episodeIndex
        val number = index + 1
        // 竖屏标题只写集号；横屏全屏按第三方参考实现写成「剧名 · 第N集」
        titleText?.text = if (fullscreen) "$currentTitle · 第 $number 集" else "第 $number 集"
        seriesTitleText?.text = currentTitle
        episodePickerText?.text = "选集 · 全${episodeCount}集"
        fsEpisodeButton?.text = "选集 · 全${episodeCount}集"
        // 文案严格对齐第三方参考实现 HongguoPlayerInfo：「第N集 · 共M集」/「第N集 | 简介」，集号不带空格
        introText?.text = if (currentDescription.isBlank()) "第${number}集 · 共${episodeCount}集"
            else "第${number}集 | $currentDescription"
        introText?.maxLines = if (introExpanded) 4 else 1
        // 简介为空时第三方参考实现不显示「展开」，这里跟着切
        introToggle?.visibility = if (currentDescription.isBlank()) View.GONE else View.VISIBLE
        val episodeId = data.episodes.getOrNull(index)
        if (displayedEpisodeId != episodeId || episodePlaceholder == null) {
            displayedEpisodeId = episodeId
            videoHost?.let { video ->
                episodePlaceholder?.let(video::removeView)
                val placeholder = buildEpisodePlaceholder(index, showInfo = false).apply {
                    visibility = if (waitForFirstFrame) View.VISIBLE else View.GONE
                }
                episodePlaceholder = placeholder
                val index = playerView?.let { video.indexOfChild(it) + 1 } ?: 0
                video.addView(placeholder, index, FrameLayout.LayoutParams(-1, -1))
            }
            lastPosition = 0L; lastDuration = 0L
            seekBar?.progress = 0
            updateTimeText()
            centerPlay?.visibility = View.GONE
            errorBlock?.visibility = View.GONE
            buffering?.visibility = if (waitForFirstFrame) View.VISIBLE else View.GONE
        }
        episodePager?.updateEpisode(index, episodeCount)
    }

    /** 新集首帧到达后才撤掉封面，避免翻页时露出播放器保留的上一集画面。 */
    fun onFirstFrame() {
        episodePlaceholder?.visibility = View.GONE
        buffering?.visibility = View.GONE
    }

    /** 与第三方参考实现分页相同，用封面、集号和滑动提示承接相邻页与首帧等待。 */
    private fun buildEpisodePlaceholder(index: Int, showInfo: Boolean): View {
        val number = index + 1
        val page = FrameLayout(activity).apply { setBackgroundColor(Color.rgb(0x19, 0x1F, 0x1C)) }
        val cover = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        page.addView(cover, FrameLayout.LayoutParams(-1, -1))
        loadCover(cover, currentCover)
        page.addView(View(activity).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(92, 0, 0, 0), Color.argb(158, 0, 0, 0), Color.argb(128, 0, 0, 0)))
        }, FrameLayout.LayoutParams(-1, -1))
        val label = column().apply { gravity = Gravity.CENTER }
        label.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_play_arrow)
            setColorFilter(Color.WHITE)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(97, 0, 0, 0)) }
        }, rowLp(dp(58), dp(58)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        label.addView(text("第${number}集", 22f).apply {
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
        }, rowLp(-1, -2).apply { topMargin = dp(10) })
        label.addView(text("上下滑动切换剧集", 12f, Color.argb(184, 255, 255, 255)).apply {
            gravity = Gravity.CENTER
        }, rowLp(-1, -2).apply { topMargin = dp(10) })
        page.addView(label, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        if (showInfo && !fullscreen) {
            val info = column().apply {
                setPadding(dp(16), dp(34), dp(16), dp(14))
                background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(Color.argb(225, 0, 0, 0), Color.TRANSPARENT))
                visibility = if (uiHidden) View.INVISIBLE else View.VISIBLE
            }
            info.addView(text(currentTitle, 18f).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            }, rowLp(-1, dp(32)))
            info.addView(text(if (currentDescription.isBlank()) "第${number}集 · 共${episodeCount}集"
                else "第${number}集 | $currentDescription", 14f, Color.argb(184, 255, 255, 255)).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
            }, rowLp(-1, dp(32)))
            info.addView(text("选集 · 全${episodeCount}集", 15f).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(16), 0)
                background = TvStyle.shape(activity, Color.rgb(0x15, 0x15, 0x15), radius = 10)
            }, rowLp(-1, dp(44)).apply { topMargin = dp(30); rightMargin = dp(48) })
            page.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            PhoneInsets.listen(page) { _, bottomInset, _ -> info.setPadding(dp(16), dp(34), dp(16), dp(14) + bottomInset) }
        }
        return page
    }

    /** 收藏态变化后刷新爱心图标。 */
    fun setFavorite(value: Boolean) {
        favorite = value
        favoriteButton?.setImageResource(if (favorite) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        favoriteButton?.setColorFilter(if (favorite) 0xFFFF4D67.toInt() else Color.WHITE)
    }

    /** 播放状态变化时立即调用，定时刷新时同步进度。 */
    fun refresh(
        playRequested: Boolean,
        position: Long,
        duration: Long,
        bufferedProgress: Int,
        seekable: Boolean,
        seeking: Boolean,
        bufferingNow: Boolean,
        error: String?,
        speed: String,
    ) {
        lastPlayRequested = playRequested; lastPosition = position; lastDuration = duration
        val newlyFailed = error != null && errorBlock?.visibility != View.VISIBLE
        errorBlock?.visibility = if (error != null) View.VISIBLE else View.GONE
        if (newlyFailed) cancelPlaybackGesture(resetLock = true)
        seekBar?.isEnabled = seekable
        if (!seekable) playbackTouch?.takeIf { it.seekPreview != null }?.cancelGesture()
        seekBar?.bufferedProgress = bufferedProgress
        refreshGestureSeekPreview()
        centerPlay?.visibility = if (!playRequested && !bufferingNow && error == null) View.VISIBLE else View.GONE
        buffering?.visibility = if (bufferingNow && error == null) View.VISIBLE else View.GONE
        seekStatus?.visibility = if (seeking && error == null) View.VISIBLE else View.GONE
        if (error != null) errorText?.text = error
        speedLabel?.text = speed
        playPauseButton?.setImageResource(if (playRequested) R.drawable.ic_pause else R.drawable.ic_play_arrow)
    }

    internal fun previewSeekTime(bar: PlaybackSeekBar, position: Long, duration: Long) {
        if (seekBar !== bar || duration <= 0 || !bar.isShown || uiHidden || playbackHost.clearScreen) return
        updateTimeText(position, duration)
        seekHud?.show(bar, (position.toDouble() / duration).toFloat(),
            "${playbackGestureTime(position)} / ${playbackGestureTime(duration)}", currentCover, seekTimes)
    }

    private fun refreshGestureSeekPreview() {
        val bar = seekBar ?: return
        if (bar.scrubbing) return
        val preview = playbackTouch?.seekPreview
        val position = preview?.position ?: lastPosition
        val duration = preview?.duration ?: lastDuration
        bar.progress = if (duration > 0) (position * 1000 / duration).toInt().coerceIn(0, 1000) else 0
        updateTimeText(position, duration)
    }

    private fun bindSeekBar(bar: PlaybackSeekBar) {
        playbackHost.bindSeekBar(bar)
        seekBar = bar
        val commit = bar.onScrubCommit
        val cancel = bar.onScrubCancel
        bar.onScrubCommit = { ratio ->
            if (seekBar === bar) seekHud?.hide()
            commit?.invoke(ratio)
        }
        bar.onScrubCancel = {
            if (seekBar === bar) seekHud?.hide()
            cancel?.invoke()
        }
    }

    fun showSeekControls(): PlaybackSeekBar? {
        if (uiHidden) setUiHidden(false)
        return seekBar
    }

    /** 倍速或定位的当前手势结束后，只有可见的横屏控件才参与自动收起。 */
    internal fun canAutoHideControls(): Boolean = fullscreen && controls != null && !uiHidden && !playbackHost.clearScreen &&
        seekBar?.touchActive != true && playbackTouch?.tracking != true && playbackTouch?.showingFeedback != true &&
        episodeSheetTopOnScreen == null

    internal fun hideControlsForInactivity() {
        if (canAutoHideControls()) setUiHidden(true)
    }

    fun isFullscreen() = fullscreen

    /** 旋转重建前记下全屏状态；新外壳渲染后恢复，避免方向弹回竖屏。 */
    fun takeFullscreenState(): Boolean {
        val was = fullscreen
        fullscreen = false
        return was
    }

    /** 新外壳渲染后恢复全屏（不重复请求方向 / 系统栏，调用方已经设置）。 */
    fun restoreFullscreenState(wasFullscreen: Boolean) {
        fullscreen = wasFullscreen
        applyFullscreenUi()
    }

    /**
     * 退出播放页：解除全屏并释放引用（方向由 MainActivity 的调用方负责交还）。
     */
    fun release() {
        // 外壳即将被替换或页面正在离开：只恢复系统栏，不重建、也不交还方向。
        // 方向交还交给真正退出全屏的入口（exitFullscreenSkin）或 returnToDetail 处理；
        // 旋转重建同样会走 release，那里绝不能把全屏会话的方向掰回去。
        if (fullscreen) playbackHost.releaseFullscreen()
        fullscreen = false
        clearRefs()
    }

    // ---------------- 控件构建 ----------------

    fun restoreSpeedBeforeEpisodeChange() = cancelPlaybackGesture(resetLock = true)

    @SuppressLint("ClickableViewAccessibility")
    private fun bindPointerTaps(video: View) {
        fun canTap() = videoHost === video && playbackHost.isCurrent(this) && activity.hasWindowFocus() && !playbackHost.clearScreen
        val detector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!canTap()) return false
                setUiHidden(!uiHidden)
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!canTap()) return false
                playbackHost.togglePlayback()
                return true
            }
        })
        pointerTaps = detector
        video.setOnTouchListener { _, event ->
            (touchSurface == null || !event.isPlaybackFinger()) && !playbackHost.clearScreen && detector.onTouchEvent(event)
        }
    }

    private fun cancelPointerTap() {
        val detector = pointerTaps ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { detector.onTouchEvent(cancel) } finally { cancel.recycle() }
    }

    private fun buildControls(page: FrameLayout) {
        val layer = FrameLayout(activity)
        controls = layer
        page.addView(layer, FrameLayout.LayoutParams(-1, -1))
        if (fullscreen) buildFullscreenControls(layer) else buildPortraitControls(layer)
    }

    /** 顶部状态栏：返回 / 标题 / 当前时间（仅横屏）/ 倍速 / 更多，两套皮肤共用。 */
    private fun buildTopBar(layer: FrameLayout) {
        val top = row().apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(178, 0, 0, 0), Color.TRANSPARENT))
            setPadding(dp(4), dp(8), dp(6), dp(24))
        }
        topBar = top
        // 全屏横屏时返回键即「退出全屏」，与第三方参考实现一致
        top.addView(iconButton(R.drawable.ic_back, 26, 44) {
            if (fullscreen) exitFullscreenSkin() else playbackHost.returnToDetail()
        }, rowLp(dp(44), dp(48)))
        titleText = text("", 18f).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        }
        top.addView(titleText, rowLp(0, -2).apply { weight = 1f; leftMargin = dp(2) })
        touchSurface?.clearEntry()?.let { top.addView(it, rowLp(-2, dp(44))) }

        // 横屏时在倍速左侧显示系统时间，由原生时钟自动按分钟刷新。
        currentTimeClock = TextClock(activity).apply {
            format12Hour = "HH:mm"; format24Hour = "HH:mm"
            textSize = 15f
            setTextColor(Color.WHITE)
            includeFontPadding = false
            setSingleLine(true)
            gravity = Gravity.CENTER
            visibility = if (fullscreen) View.VISIBLE else View.GONE
        }
        top.addView(currentTimeClock, rowLp(-2, dp(44)).apply { marginStart = dp(12); marginEnd = dp(8) })

        // 倍速：时钟图标 + 「1×」文字，点击弹出本剧倍速选择器（与第三方参考实现一致）
        val speed = row().apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(10), dp(6))
            setOnClickListener { playbackHost.showSpeedPicker() }
        }
        speed.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_speed); setColorFilter(Color.WHITE)
        }, rowLp(dp(20), dp(20)).apply { rightMargin = dp(6) })
        speedLabel = text("1×", 15f).apply { maxLines = 1 }
        speed.addView(speedLabel, rowLp(-2, -2))
        top.addView(speed, rowLp(-2, dp(44)))
        top.addView(iconButton(R.drawable.ic_more, 22, 44) { playbackHost.showMore(speed) }, rowLp(dp(44), dp(44)))
        layer.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    }

    /** 竖屏皮肤底部：剧集信息 + 进度条 + 选集行（第三方参考实现 HongguoPlayerInfo + 选集按钮）。 */
    private fun buildPortraitControls(layer: FrameLayout) {
        val bottomBar = column().apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(225, 0, 0, 0), Color.TRANSPARENT))
            setPadding(0, dp(34), 0, dp(8))
        }
        bottom = bottomBar

        val info = column().apply { setPadding(dp(16), 0, dp(16), 0) }
        val titleRow = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(2))
            setOnClickListener { playbackHost.showEpisodePicker() }
        }
        seriesTitleText = text("", 18f).apply {
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            // 第三方参考实现 HongguoPlayerInfo：lineHeight 26sp → 行距 = 26 - 18 = 8sp 额外间距
            setLineSpacing(dp(8).toFloat(), 1f)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        // 内容容器随剧名收缩，让箭头紧跟标题；空间不足时由标题权重让出箭头宽度。
        val titleContent = row()
        titleContent.addView(seriesTitleText, rowLp(0, -2).apply { weight = 1f })
        titleContent.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_chevron_right); setColorFilter(Color.WHITE)
        }, rowLp(dp(20), dp(20)).apply { marginStart = dp(2) })
        titleRow.addView(titleContent, rowLp(-2, -2))
        // heightIn(min = 32dp)，内容垂直居中
        info.addView(titleRow, rowLp(-1, dp(32)))

        val introRow = row()
        introText = text("", 14f, Color.argb(184, 255, 255, 255)).apply {
            // 第三方参考实现 HongguoPlayerInfo：lineHeight 22sp → 16sp
            setLineSpacing(dp(8).toFloat(), 1f)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            // padding(vertical = 4dp)
            setPadding(0, dp(4), 0, dp(4))
        }
        introRow.addView(introText, rowLp(0, -2).apply { weight = 1f })
        // 第三方参考实现：只有简介非空才出现「展开 / 收起」按钮
        introToggle = text("展开", 14f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener {
                introExpanded = !introExpanded
                introText?.maxLines = if (introExpanded) 4 else 1
                introToggle?.text = if (introExpanded) "收起" else "展开"
            }
        }
        introToggle?.visibility = if (currentDescription.isBlank()) View.GONE else View.VISIBLE
        introRow.addView(introToggle, rowLp(-2, dp(32)))
        info.addView(introRow, rowLp(-1, -2))
        bottomBar.addView(info, rowLp(-1, -2))

        bottomBar.addView(buildSeekTimeline(), rowLp(-1, -2))

        // 「选集 · 全N集」整行按钮 + 收藏；全屏入口独立放到横向视频下方。
        val actions = row().apply { setPadding(dp(16), dp(2), dp(16), dp(6)) }
        val picker = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            background = TvStyle.shape(activity, Color.rgb(0x15, 0x15, 0x15), radius = 10)
            setPadding(dp(16), 0, dp(12), 0)
            setOnClickListener { playbackHost.showEpisodePicker() }
        }
        episodePickerText = text("选集 · 全${episodeCount}集", 15f).apply { maxLines = 1 }
        picker.addView(episodePickerText, rowLp(0, -2).apply { weight = 1f })
        picker.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_keyboard_arrow_up); setColorFilter(Color.WHITE)
        }, rowLp(dp(22), dp(22)))
        actions.addView(picker, rowLp(0, dp(44)).apply { weight = 1f })

        favoriteButton = ImageView(activity).apply {
            setImageResource(if (favorite) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
            setColorFilter(if (favorite) 0xFFFF4D67.toInt() else Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { toggleFavorite() }
        }
        actions.addView(favoriteButton, rowLp(dp(40), dp(40)).apply { leftMargin = dp(8) })

        bottomBar.addView(actions, rowLp(-1, -2))
        touchSurface?.fadeDuringGesture(info, actions)

        layer.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        val watchFullscreen = row().apply {
            gravity = Gravity.CENTER
            background = TvStyle.shape(activity, Color.rgb(0x20, 0x20, 0x20), radius = 8)
            setPadding(dp(12), 0, dp(14), 0)
            contentDescription = "全屏观看，切换横屏"
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { enterFullscreenFromButton() }
        }
        watchFullscreen.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_screen_rotate)
            setColorFilter(Color.WHITE)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, rowLp(dp(15), dp(15)).apply { rightMargin = dp(6) })
        watchFullscreen.addView(text("全屏观看", 10f).apply { maxLines = 1 }, rowLp(-2, -2))
        portraitFullscreenButton = watchFullscreen
        layer.addView(watchFullscreen, FrameLayout.LayoutParams(-2, dp(32), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
    }

    /**
     * 横屏全屏皮肤底部：进度条 + 一行紧凑控制条（第三方参考实现 fullscreen 布局）。
     * 播放/暂停 · 时间 · 选集 · 退出全屏；不再重复剧名与简介。
     */
    private fun buildFullscreenControls(layer: FrameLayout) {
        val bottomBar = column().apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(191, 0, 0, 0), Color.TRANSPARENT))
            setPadding(0, dp(24), 0, dp(8))
        }
        bottom = bottomBar

        bottomBar.addView(buildSeekTimeline(), rowLp(-1, -2))

        val actions = row().apply { setPadding(dp(8), 0, dp(8), 0) }
        playPauseButton = ImageView(activity).apply {
            setImageResource(R.drawable.ic_play_arrow); setColorFilter(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { playbackHost.togglePlayback() }
        }
        actions.addView(playPauseButton, rowLp(dp(44), dp(44)))


        // 中间弹性留白：时间靠左，选集与退出靠右
        actions.addView(View(activity), rowLp(0, 1).apply { weight = 1f })

        fsEpisodeButton = text("选集 · 全${episodeCount}集", 14f).apply {
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            // 淡色描边圆角块，和竖屏的「选集 · 全N集」按钮保持同一视觉语言
            background = GradientDrawable().apply {
                setColor(Color.argb(38, 255, 255, 255))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { playbackHost.showEpisodePicker() }
        }
        actions.addView(fsEpisodeButton, rowLp(-2, dp(40)).apply { rightMargin = dp(8) })

        fullscreenButton = ImageView(activity).apply {
            setImageResource(R.drawable.ic_fullscreen_exit)
            setColorFilter(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { exitFullscreenSkin() }
        }
        actions.addView(fullscreenButton, rowLp(dp(44), dp(44)))
        bottomBar.addView(actions, rowLp(-1, -2))
        touchSurface?.fadeDuringGesture(actions)

        layer.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    }

    private fun buildSeekTimeline(): View {
        val seek = FrameLayout(activity).apply { setPadding(dp(16), dp(4), dp(16), dp(2)) }
        val times = row().apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
        fun label(alignment: Int) = text("00:00", 13f).apply {
            setSingleLine(true)
            fontFeatureSettings = "tnum"
            gravity = alignment or Gravity.CENTER_VERTICAL
        }
        positionText = label(Gravity.START).also { times.addView(it, rowLp(0, -2).apply { weight = 1f }) }
        durationText = label(Gravity.END).also { times.addView(it, rowLp(0, -2).apply { weight = 1f }) }
        seekTimes = times
        seek.addView(times, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { bottomMargin = dp(24) })
        val bar = PlaybackSeekBar(activity, trackColor = Color.argb(68, 255, 255, 255),
            fillColor = Color.argb(204, 255, 255, 255), thumbRadiusDp = 2.5f, trackHeightDp = 2f)
        seek.addView(bar, FrameLayout.LayoutParams(-1, dp(36), Gravity.BOTTOM))
        bindSeekBar(bar)
        return seek
    }

    /** 切换全屏后同步入口位置、退出图标与播放进度。 */
    private fun applyFullscreenUi() {
        updateVideoLayout()
        currentTimeClock?.visibility = if (fullscreen) View.VISIBLE else View.GONE
        fullscreenButton?.setImageResource(if (fullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        playPauseButton?.setImageResource(if (lastPlayRequested) R.drawable.ic_pause else R.drawable.ic_play_arrow)
        if (seekBar?.scrubbing != true) updateTimeText()
    }

    /** 无操作收起与鼠标显隐使用此入口；手势淡出不改这个布局状态。 */
    private fun setUiHidden(hidden: Boolean) {
        if (controls == null) return
        uiHidden = hidden
        seekBar?.isClickable = !hidden
        if (hidden) {
            cancelPlaybackGesture()
        }
        // 横屏全屏的弹幕跟着控件一起进出：控件在时让位，沉浸时才铺到标题栏位置
        syncDanmakuWithControls()
        listOfNotNull(controls, topBar).forEach { layer ->
            layer.animate().cancel()
            if (hidden) {
                layer.visibility = View.VISIBLE
                layer.animate()
                    .alpha(0f)
                    .setDuration(180)
                    .withEndAction {
                        // 以当前沉浸状态为准，避免旧动画把已经重新显示的控件藏掉。
                        if (uiHidden) layer.visibility = View.GONE
                        playbackTouch?.refreshFeedback()
                    }
                    .start()
            } else {
                layer.visibility = View.VISIBLE
                layer.animate()
                    .alpha(1f)
                    .setDuration(180)
                    .start()
            }
        }
        playbackTouch?.refreshFeedback()
        playbackHost.controlsChanged()
    }

    /**
     * 横屏全屏的弹幕只在沉浸观看时显示：控件可见时整层隐藏，避免与顶栏/控制条抢位置。
     *
     * 用 INVISIBLE 而不是 GONE：弹幕层要保持原有布局尺寸（轨道按高度算），
     * 也要让绘制继续跑，恢复显示的瞬间就是连续的画面。
     * 弹幕总开关关闭时 DanmakuView 自己会置 GONE，这里不能把它改成别的状态。
     */
    private fun syncDanmakuWithControls() {
        if (!fullscreen) return
        val danmaku = videoHost?.findViewWithTag<View>(TAG_DANMAKU) ?: return
        if (danmaku.visibility == View.GONE) return
        danmaku.visibility = if (uiHidden) View.VISIBLE else View.INVISIBLE
    }

    /** 弹幕层重新 bind 后会把自己置为 VISIBLE，宿主需要再按沉浸状态压一次。 */
    fun refreshDanmakuVisibility() = syncDanmakuWithControls()

    /** 收藏按钮：与详情页共用 library.toggle，图标即时切换。 */
    private fun toggleFavorite() {
        val saved = playbackHost.toggleFavorite(episodeCount) ?: return
        setFavorite(saved)
        PhoneUi.toast(activity, if (saved) "已收藏" else "已取消收藏")
    }

    /**
     * 全屏：锁成横屏并换成横屏全屏皮肤（见 [PhoneUi.shouldUsePhoneFullscreen]）。
     * 同步更新皮肤，方向回调到达后沿用这套控件重新测量。
     */
    fun enterFullscreenFromButton() {
        if (fullscreen || !playbackHost.isCurrent(this)) return
        fullscreen = true
        applyFullscreenUi()
        playbackHost.enterFullscreen()
    }

    /**
     * 退出全屏：转回竖屏并回到竖屏皮肤（第三方参考实现的退出逻辑 → fullscreen = false）。
     *
     * `exitFullscreenPhone()` 可能直接替换本实例的控件，所以先刷新退出状态。
     */
    fun exitFullscreenSkin() {
        if (!fullscreen || !playbackHost.isCurrent(this)) return
        fullscreen = false
        applyFullscreenUi()
        playbackHost.exitFullscreen()
    }

    /** 返回键在全屏播放时退出全屏（与第三方参考实现相同），由 MainActivity 的 goBack 调用。 */
    fun exitFullscreenFromBack() = exitFullscreenSkin()

    // ---------------- 小工具 ----------------

    private fun updateTimeText(position: Long = lastPosition, duration: Long = lastDuration) {
        val current = playbackGestureTime(position)
        val total = playbackGestureTime(duration)
        positionText?.takeIf { it.text != current }?.text = current
        durationText?.takeIf { it.text != total }?.text = total
        touchSurface?.updateGestureTimes(current, total)
    }

    /** 图标按钮：图片按 [sizeDp] 显示，外面留足 [touchDp] 的点击区。 */
    private fun iconButton(icon: Int, sizeDp: Int, touchDp: Int, action: () -> Unit): ImageView =
        ImageView(activity).apply {
            setImageResource(icon)
            setColorFilter(Color.WHITE)
            val pad = ((touchDp - sizeDp) / 2).coerceAtLeast(0)
            setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
            setOnClickListener { action() }
        }

    private fun rowLp(w: Int, h: Int) = LinearLayout.LayoutParams(w, h)

    private fun clearRefs() {
        cancelPlaybackGesture(resetLock = true)
        playbackTouch = null; seekHud = null; touchSurface = null; pointerTaps = null
        observedVideoFrame?.removeOnLayoutChangeListener(videoFrameListener)
        observedVideoFrame = null
        episodePager?.release(); episodePager = null
        controls?.animate()?.cancel(); topBar?.animate()?.cancel()
        episodePlaceholder = null; displayedEpisodeId = null
        host = null; videoHost = null; playerView = null; controls = null
        videoAspectRatio = 0f; episodeSheetTopOnScreen = null; previewDocked = false
        episodeSheetProgress = 0f; episodePreviewOrigin = null
        topInsetPx = 0
        topBar = null; bottom = null; titleText = null; speedLabel = null; currentTimeClock = null
        seriesTitleText = null; introText = null; introToggle = null; episodePickerText = null
        playPauseButton = null; fsEpisodeButton = null
        positionText = null; durationText = null; seekTimes = null
        seekBar = null; favoriteButton = null; fullscreenButton = null; portraitFullscreenButton = null
        centerPlay = null; buffering = null; seekStatus = null; errorBlock = null; errorText = null
    }

    private companion object {
        /** 弹幕层上沿：标题栏高度（dp），与顶部栏的视觉高度对齐。 */
        const val DANMAKU_TOP_DP = 52
        /** 弹幕层的 view tag：Insets 变化后按它找回来重设上边距。 */
        const val TAG_DANMAKU = "phone-danmaku-layer"
    }
}
