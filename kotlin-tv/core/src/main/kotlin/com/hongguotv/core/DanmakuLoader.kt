// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean

/** 按播放位置预取官方弹幕；临时失败退避重试，回退时补取尚未加载的区间。 */
class DanmakuLoader(
    private val repository: DanmakuRepository,
    private val seriesId: String,
    private val vid: String,
    @Volatile var durationMs: Long,
    private val leadMs: Long = 60_000L,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onFailure: (Throwable) -> Unit = {},
    private val onWindow: (Long, DanmakuRepository.Window) -> Unit = { _, _ -> },
) {
    private val comments = ArrayList<Danmaku>()
    private val seen = HashSet<String>()
    private val loading = AtomicBoolean(false)
    private val requestScope = RequestScope()
    // 记录成功加载的区间，快进不再把未请求的区间误记为已加载。
    private val loadedWindows = TreeMap<Long, Long>()
    @Volatile private var requestedPositionMs = 0L
    private var failures = 0
    private var retryAfter = 0L

    /** 后台预取当前位置之后的弹幕；并发调用只更新最新位置，不重复请求。 */
    fun loadUpTo(positionMs: Long) {
        requestedPositionMs = positionMs.coerceAtLeast(0)
        if (requestScope.isCancelled || durationMs <= 0 || !loading.compareAndSet(false, true)) return
        try {
            while (true) {
                val start = synchronized(this) {
                    if (requestScope.isCancelled || clock() < retryAfter) return
                    val position = requestedPositionMs
                    var next = position / DanmakuRepository.WINDOW_MS * DanmakuRepository.WINDOW_MS
                    while (true) {
                        if (next >= durationMs || next > position + leadMs) return
                        val cached = loadedWindows.floorEntry(next)
                        if (cached == null || cached.value <= next) break
                        next = cached.value
                    }
                    next
                }
                val window = try {
                    requestScope.run { repository.window(seriesId, vid, durationMs, start) }
                } catch (failed: Exception) {
                    synchronized(this) {
                        if (requestScope.isCancelled) return
                        failures = (failures + 1).coerceAtMost(4)
                        val serverDelay = (failed as? DanmakuRepository.RetryAfter)?.delayMs ?: 0L
                        retryAfter = clock() + maxOf(backoffMs(failures), serverDelay)
                    }
                    onFailure(failed)
                    return
                }
                synchronized(this) {
                    if (requestScope.isCancelled) return
                    failures = 0
                    retryAfter = 0L
                    for (comment in window.comments) {
                        val key = if (comment.id.isNotEmpty()) "id:${comment.id}" else "anonymous:${comment.offsetMs}:${comment.text}"
                        if (seen.add(key)) comments.add(comment)
                    }
                    // 回退补取的窗口可能早于缓存中的弹幕，合并后统一排序。
                    if (window.comments.isNotEmpty()) comments.sortBy { it.offsetMs }
                    loadedWindows[start] = if (window.nextStartMs > start) window.nextStartMs else start + DanmakuRepository.WINDOW_MS
                }
                onWindow(start, window)
            }
        } finally {
            loading.set(false)
        }
    }

    /** 切集或关闭弹幕时取消本集网络请求，避免旧请求占用新集的加载线程。 */
    fun cancel() = requestScope.cancel()

    /** 读取指定播放区间内的弹幕，可从界面线程调用。 */
    fun between(fromMs: Long, toMs: Long): List<Danmaku> = synchronized(this) {
        if (fromMs >= toMs || comments.isEmpty()) return@synchronized emptyList()
        comments.filter { it.offsetMs >= fromMs && it.offsetMs < toMs }
    }

    /** 已缓存的不重复弹幕数量。 */
    val buffered: Int get() = synchronized(this) { comments.size }

    companion object {
        /** 短暂失败先快速恢复，持续失败后降低频率，但不永久停用本集弹幕。 */
        internal fun backoffMs(failures: Int): Long = when {
            failures <= 1 -> 1_000L
            failures == 2 -> 4_000L
            failures == 3 -> 15_000L
            else -> 30_000L
        }
    }
}
