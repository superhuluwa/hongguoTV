// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentAlgorithmSwitchTest {
    private val detailPath = "/novel/player/multi_video_detail/v1/"

    private class NamedSigner(private val name: String) : FakeSigner(agent = "agent-$name") {
        override fun sign(url: String, values: Map<String, String>, body: ByteArray?): SignedRequest {
            val signed = super.sign(url, values, body)
            return signed.copy(headers = signed.headers + ("X-Test-Signer" to name))
        }
    }

    private class Harness(
        automatic: Boolean = true,
        initial: PlaybackAlgorithm = PlaybackAlgorithm.LOCAL,
        respond: (algorithm: String, request: Request, bodyId: String) -> String,
    ) {
        val counts = mutableMapOf<String, AtomicInteger>()
        val changes = mutableListOf<PlaybackAlgorithmChange>()
        val unavailable = mutableListOf<PlaybackAlgorithmUnavailable>()
        val policy = PlaybackAlgorithmPolicy(
            initial = initial,
            localFactory = { NamedSigner("local") },
            unidbgFactory = { NamedSigner("unidbg") },
            fridaFactory = { NamedSigner("frida") },
            onChange = { changes += it },
            onUnavailable = { unavailable += it },
            automatic = automatic,
        )

        private val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val name = request.header("X-Test-Signer").orEmpty()
            assertEquals("每次请求的 UA 必须属于实际签名器", "agent-$name", request.header("User-Agent"))
            counts.getOrPut(name) { AtomicInteger() }.incrementAndGet()
            val rawBody = request.body?.let { body ->
                okio.Buffer().also(body::writeTo).readUtf8()
            }.orEmpty()
            val bodyId = runCatching { JSONObject(rawBody).optString("series_id") }.getOrDefault("")
            val payload = respond(name, request, bodyId)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(payload.toResponseBody()).build()
        }.build()

        val repository = ContentRepository(http = http, signer = policy.signer, playbackAlgorithms = policy)

        fun count(name: String) = counts[name]?.get() ?: 0
        fun close() {
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    private fun detailPayload(id: String, title: String = "测试剧"): String = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put(id, JSONObject().put("video_data",
            JSONObject().put("series_id_str", id).put("series_title", title)
                .put("video_list", JSONArray().apply {
                    put(JSONObject().put("vid", "900").put("vid_index", 0))
                    put(JSONObject().put("vid", "901").put("vid_index", 1))
                }))))
        .toString()

    @Test fun autoModeRetriesThreeLocalBlanksAndLoadsDetailWithUnidbgInSameCall() {
        val h = Harness { algorithm, request, id ->
            if (request.url.encodedPath == detailPath && algorithm == "local") "" else detailPayload(id)
        }
        try {
            val detail = h.repository.seriesDetail("123", refresh = true)
            assertEquals("测试剧", detail.series.title)
            assertEquals(listOf("900", "901"), detail.episodes)
            assertEquals(3, h.count("local"))
            assertEquals(1, h.count("unidbg"))
            assertEquals(PlaybackAlgorithm.UNIDBG, h.policy.algorithm)
            assertTrue(h.policy.isAutomatic)
            assertNull(h.policy.unavailable)
            assertEquals(1, h.changes.size)
            assertEquals(PlaybackAlgorithm.LOCAL, h.changes.single().from)
            assertEquals(PlaybackAlgorithm.UNIDBG, h.changes.single().to)
            assertTrue(h.changes.single().automatic)

            // 切换成功后后续详情直接沿用 unidbg，不再先撞本地。
            h.repository.seriesDetail("456", refresh = true)
            assertEquals(3, h.count("local"))
            assertEquals(2, h.count("unidbg"))
        } finally {
            h.close()
        }
    }

    @Test fun localTransientBlankRecoversBeforeThresholdWithoutSwitching() {
        var localCalls = 0
        val h = Harness { algorithm, _, id ->
            if (algorithm == "local" && ++localCalls < 3) "" else detailPayload(id)
        }
        try {
            assertEquals(listOf("900", "901"), h.repository.seriesDetail("123", refresh = true).episodes)
            assertEquals(3, localCalls)
            assertEquals(0, h.count("unidbg"))
            assertEquals(PlaybackAlgorithm.LOCAL, h.policy.algorithm)
            assertTrue(h.changes.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun remoteFailureContinuesToFridaAndKeepsLastFailureWhenAllUnavailable() {
        val h = Harness { algorithm, _, id ->
            when (algorithm) {
                "unidbg" -> ""
                else -> if (algorithm == "local") "" else detailPayload(id)
            }
        }
        try {
            val detail = h.repository.seriesDetail("123", refresh = true)
            assertEquals(listOf("900", "901"), detail.episodes)
            assertEquals(3, h.count("local"))
            assertEquals(1, h.count("unidbg"))
            assertEquals(1, h.count("frida"))
            assertEquals(PlaybackAlgorithm.FRIDA, h.policy.algorithm)
        } finally {
            h.close()
        }

        val alwaysBlank = Harness { _, _, _ -> "" }
        try {
            val error = assertThrows(ContentEmptyResponseException::class.java) {
                alwaysBlank.repository.seriesDetail("123", refresh = true)
            }
            assertEquals("接口返回空响应，本机匿名设备可能已被限制，请稍后重试", error.message)
            // 3 次本地 + 1 次 unidbg + 1 次 frida 后停止，保留原始空响应提示。
            assertEquals(5, alwaysBlank.count("local") + alwaysBlank.count("unidbg") + alwaysBlank.count("frida"))
            assertEquals(PlaybackAlgorithm.FRIDA, alwaysBlank.policy.algorithm)
            assertNull(alwaysBlank.policy.unavailable)
        } finally {
            alwaysBlank.close()
        }
    }

    @Test fun manualModeFailsOnceWithoutAlgorithmSwitchOrPlaybackUnavailablePrompt() {
        val h = Harness(automatic = false, initial = PlaybackAlgorithm.LOCAL) { algorithm, _, id ->
            if (algorithm == "local") "" else detailPayload(id)
        }
        try {
            val error = assertThrows(ContentEmptyResponseException::class.java) {
                h.repository.seriesDetail("123", refresh = true)
            }
            assertEquals("接口返回空响应，本机匿名设备可能已被限制，请稍后重试", error.message)
            assertEquals(1, h.count("local"))
            assertEquals(0, h.count("unidbg"))
            assertEquals(PlaybackAlgorithm.LOCAL, h.policy.algorithm)
            assertFalse(h.policy.isAutomatic)
            assertNull(h.policy.unavailable)
            assertTrue(h.unavailable.isEmpty())
            assertTrue(h.changes.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun backgroundAndAuxiliaryRequestsDoNotDowngradeGlobalAlgorithm() {
        var detailCalls = 0
        var localDetailCalls = 0
        val h = Harness { algorithm, request, id ->
            when (request.url.encodedPath) {
                detailPath -> {
                    detailCalls++
                    if (algorithm == "local") localDetailCalls++
                    // 后台请求 local 空体；下面辅助刷新让 local 主接口成功、辅助接口空体。
                    if (algorithm == "local" && detailCalls == 1) "" else detailPayload(id)
                }
                else -> ""
            }
        }
        try {
            // 手动模式后台调用路径：autoSwitchAlgorithm=false 即使策略为自动也不触发切换。
            val error = assertThrows(ContentEmptyResponseException::class.java) {
                h.repository.seriesDetail("123", refresh = true, autoSwitchAlgorithm = false)
            }
            assertEquals("接口返回空响应，本机匿名设备可能已被限制，请稍后重试", error.message)
            assertEquals(1, h.count("local"))
            assertEquals(PlaybackAlgorithm.LOCAL, h.policy.algorithm)

            // 主详情成功、plan 辅助接口返回空体时不切换算法。
            val full = h.repository.detail("123", refreshMain = true)
            assertEquals(listOf("900", "901"), full.episodes)
            assertEquals(PlaybackAlgorithm.LOCAL, h.policy.algorithm)
            assertEquals(2, localDetailCalls)
            // 辅助的 plan 请求各只发一次（合计 2 次），不因空体触发重试或全局降级。
            assertEquals(4, h.count("local"))
            assertTrue(h.changes.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun contentFailureIgnoresManualModeAndStaleAttempts() {
        val policy = PlaybackAlgorithmPolicy(
            PlaybackAlgorithm.LOCAL,
            localFactory = { FakeSigner() },
            unidbgFactory = { FakeSigner() },
            automatic = true,
        )
        val stale = policy.beginAddress()
        policy.select(PlaybackAlgorithm.FRIDA)
        assertFalse(policy.contentFailed(stale))
        val manual = policy.beginAddress()
        assertFalse(policy.contentFailed(manual))
        assertNull(policy.unavailable)
        assertEquals(PlaybackAlgorithm.FRIDA, policy.algorithm)
    }

    private fun hPolicyName(request: Request) = request.header("X-Test-Signer").orEmpty()
}
