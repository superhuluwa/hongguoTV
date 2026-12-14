// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SeasonSnapshotTest {
    private val first = Series("100", "测试剧")
    private val second = Series("200", "测试剧第二季")
    private val third = Series("300", "测试剧第三季")
    private val preview = third.copy(id = "301", release = ReleaseSchedule(), contentType = 1007)

    private fun roadSeasons() = listOf(1, 2, 3, 4, 4, 5).mapIndexed { index, official ->
        Series((index + 1).toString(), if (index == 0) "公路求生" else "公路求生第${index + 1}季", seasonIndex = official)
    }

    @Test fun `剧名季号纠正接口重复编号并让第六季首次就正确显示`() {
        val seasons = SeasonSnapshot.ordered(roadSeasons().reversed())
        assertEquals((1..6).map { it.toString() }, seasons.map { it.id })
        assertEquals((1..6).map { "第${it}季" }, seasonLabels(seasons).values.toList())
        assertEquals("5", Detail(seasons[3], emptyList(), sameName = seasons).nextSeason?.id)
    }

    @Test fun `切季返回不同季序和部分列表时已知编号保持不变`() {
        val known = roadSeasons()
        val refreshed = SeasonSnapshot.merge(known, listOf(known[4].copy(seasonIndex = 5), known[5].copy(seasonIndex = 6)))
        val partial = SeasonSnapshot.merge(refreshed, known.take(5))
        assertEquals(seasonLabels(known), seasonLabels(refreshed))
        assertEquals(seasonLabels(known), seasonLabels(partial))
    }

    @Test fun `部分分季和空列表保留已知第三季`() {
        val known = listOf(first, second, third)
        val refreshed = second.copy(cover = "https://example.com/season2.jpg")
        assertEquals(listOf(first, refreshed, third), SeasonSnapshot.merge(known, listOf(first, refreshed)))
        assertEquals(known, SeasonSnapshot.merge(known, emptyList()))
    }

    @Test fun `正式作品替换旧预告且保留前两季`() {
        val published = SeasonSnapshot.merge(listOf(first, second, preview), listOf(third))
        assertEquals(listOf(first, second, third), published)
        assertEquals(published, SeasonSnapshot.merge(published, listOf(first, preview)))
        assertEquals(published, SeasonSnapshot.merge(published, listOf(preview.copy(id = third.id))))
    }

    @Test fun `从已保存条目补回旧快照丢失的第三季`() {
        val known = listOf(first, second)
        val unrelated = third.copy(id = "400", title = "其他剧第三季")
        assertEquals(known + third, SeasonSnapshot.merge(known, emptyList(), listOf(third, unrelated)))
        assertEquals(known, SeasonSnapshot.merge(known, emptyList(), listOf(third, third.copy(id = "401"))))
        assertEquals(listOf(first), SeasonSnapshot.merge(listOf(first), emptyList(), listOf(third)))
    }
}
