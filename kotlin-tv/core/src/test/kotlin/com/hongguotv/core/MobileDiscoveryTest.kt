// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class MobileDiscoveryTest {
    @Test fun `热搜跳过横幅和异常卡片后仍解析榜单与话题`() {
        val banner = JSONObject().put("show_type", 486)
            .put("lynx_data", JSONObject().put("show_type", 486)
                .put("picture_data", JSONArray().put(JSONObject().put("title", "年度报告"))).toString())
        val inlineBanner = JSONObject().put("show_type", 486)
            .put("lynx_data", JSONObject().put("picture_data", "年度报告"))
        val malformed = JSONObject().put("show_type", 554).put("lynx_data", "{broken")
        val brokenBoard = JSONObject().put("show_type", 554).put("lynx_data",
            JSONArray().put(JSONObject().put("cell_data",
                JSONArray().put(JSONObject().put("cell_name", "坏榜").put("video_data", JSONObject())))).toString())
        val listCells = JSONArray().put(JSONObject()
            .put("video_data", JSONArray().put(JSONObject()
                .put("series_id", "7001").put("title", "猜你想搜剧").put("episode_cnt", 60)))
            .put("cell_data", JSONArray().put(JSONObject()
                .put("cell_name", "短剧热搜榜")
                .put("video_data", JSONArray().put(JSONObject()
                    .put("series_id", "7002").put("title", "热搜第一").put("card_tips", "355万热搜值")))
                .put("video_topic", JSONArray().put(JSONObject()
                    .put("title", "话题一")
                    .put("url", "dragon8662://search?directQueryWord=%E8%BF%90%E9%95%9C")
                    .put("secondary_info_list", JSONArray().put(JSONObject().put("content", "4.6万热度"))))))))
        val lists = JSONObject().put("show_type", 554).put("lynx_data", listCells.toString())
        val root = JSONObject().put("code", 0).put("data",
            JSONArray().put(banner).put(lists).put(inlineBanner).put(malformed).put(brokenBoard))

        val page = MobileDiscoveryParser.hot(root)

        assertEquals(listOf("猜你想搜剧"), page.guesses.map { it.series.title })
        assertEquals(listOf("短剧热搜榜"), page.boards.map { it.name })
        assertEquals("热搜第一", page.boards.single().items.single().series.title)
        assertEquals("355万热搜值", page.boards.single().items.single().series.badge)
        assertEquals("运镜", page.boards.single().topics.single().query)
        assertEquals("4.6万热度", page.boards.single().topics.single().heat)
    }

    @Test fun `热搜只有横幅或异常卡片时仍提示无数据`() {
        val banner = JSONObject().put("show_type", 486)
            .put("lynx_data", JSONObject().put("show_type", 486).put("picture_data", JSONArray()).toString())
        val root = JSONObject().put("code", 0).put("data", JSONArray().put(banner))

        assertThrows(IOException::class.java) { MobileDiscoveryParser.hot(root) }
    }
}
