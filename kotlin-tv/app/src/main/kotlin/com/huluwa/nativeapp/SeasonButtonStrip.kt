// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.view.ViewTreeObserver
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.hongguotv.core.Series
import com.hongguotv.core.SeasonSnapshot

/** 按剧集编号复用季按钮，更新追更数据时保留正在点击的控件、焦点和可见位置。 */
internal class SeasonButtonStrip(
    private val scroll: HorizontalScrollView,
    private val line: LinearLayout,
    private val createButton: (Series) -> TextView,
) {
    private val buttons = linkedMapOf<String, TextView>()
    private var seriesById = emptyMap<String, Series>()
    private var revision = 0

    fun update(items: List<Series>, selectedId: String, bind: (TextView, Series) -> Unit): List<TextView> {
        val ticket = ++revision
        val focused = line.findFocus()
        val focusedId = buttons.entries.firstOrNull { it.value === focused }?.key
        val oldScrollX = scroll.scrollX
        val pressed = buttons.values.firstOrNull { it.isPressed }
        val anchor = pressed ?: focused ?: (0 until line.childCount).map { line.getChildAt(it) }
            .firstOrNull { it.right > oldScrollX && it.left < oldScrollX + scroll.width }
        val oldAnchorId = buttons.entries.firstOrNull { it.value === anchor }?.key
        val anchorOffset = (anchor?.left ?: oldScrollX) - oldScrollX
        val ids = items.map { it.id }.toSet()
        val replacements = buttons.keys.filter { it !in ids }.mapNotNull { id ->
            seriesById[id]?.let { SeasonSnapshot.publishedReplacement(it, items) }?.let { id to it.id }
        }.toMap()
        // 换号上线时沿用原季按钮，让正在按下的控件、焦点及位置一起接到正式季。
        replacements.forEach { (oldId, newId) ->
            if (newId !in buttons && replacements.values.count { it == newId } == 1) {
                buttons.remove(oldId)?.let { button ->
                    button.tag = newId
                    buttons[newId] = button
                }
            }
        }
        val anchorId = oldAnchorId?.let { replacements[it] ?: it }
        buttons.keys.filter { it !in ids }.forEach { id ->
            buttons.remove(id)?.let { line.removeView(it) }
        }
        val ordered = items.map { item ->
            val button = buttons.getOrPut(item.id) { createButton(item) }
            bind(button, item)
            if (button.parent == null) line.addView(button)
            button
        }
        if (ordered.indices.any { line.getChildAt(it) !== ordered[it] }) {
            // 只改变子控件顺序，不移除仍存在的按钮，保留焦点和尚未结束的点击。
            ordered.forEach { line.bringChildToFront(it) }
        }
        seriesById = items.associateBy { it.id }
        // 原预告已有正式季时优先承接焦点，普通刷新不重新请求焦点。
        if (focusedId != null && focusedId !in buttons) {
            val target = replacements[focusedId]?.let { buttons[it] } ?: buttons[selectedId] ?: ordered.firstOrNull()
            if (target?.hasFocus() == false) target.requestFocus()
        }
        if (anchorId != null && anchorId in buttons) {
            val retainedFocus = line.findFocus()
            val observer = scroll.viewTreeObserver
            observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (observer.isAlive) observer.removeOnPreDrawListener(this)
                    // 后续刷新或用户移开焦点、滑动后，旧位置回调不能再把导航拉回去。
                    if (revision != ticket || !scroll.isAttachedToWindow || line.findFocus() !== retainedFocus) return true
                    if (scroll.scrollX != oldScrollX) return true
                    buttons[anchorId]?.let { scroll.scrollTo(it.left - anchorOffset, 0) }
                    return true
                }
            })
        }
        return ordered
    }
}
