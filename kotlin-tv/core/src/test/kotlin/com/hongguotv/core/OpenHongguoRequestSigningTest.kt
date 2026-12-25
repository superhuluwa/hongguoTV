// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.Random
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

/** 向量由上游 openhongguo（含 PR #30）Go 实现直接导出，保证 Kotlin 移植与参考实现逐位一致。 */
class OpenHongguoRequestSigningTest {

    @Test fun f13V5VariantsFiveAndTwelveMatchUpstreamGo() {
        val querySm3 = ByteArray(32) { it.toByte() }
        val bodyMd5 = ByteArray(16) { (it + 100).toByte() }
        assertEquals(5, OpenHongguoRequestSigning.f13V5Variant(querySm3, bodyMd5, 1_763_460_011))
        assertEquals(
            "0badc8e29ba2dffa136bb0aec5d1834bda0ff6ea",
            OpenHongguoRequestSigning.f13V5(querySm3, bodyMd5, 1_763_460_011)!!.hex(),
        )
        assertEquals(12, OpenHongguoRequestSigning.f13V5Variant(querySm3, bodyMd5, 1_763_460_013))
        assertEquals(
            "40dd5ef1bc4a7bbfefb3ee004184f466985409e8",
            OpenHongguoRequestSigning.f13V5(querySm3, bodyMd5, 1_763_460_013)!!.hex(),
        )
        // 未实现的分支必须返回 null，让签名循环递增 _rticket 重新选择。
        assertEquals(13, OpenHongguoRequestSigning.f13V5Variant(querySm3, bodyMd5, 1_763_460_000))
        assertNull(OpenHongguoRequestSigning.f13V5(querySm3, bodyMd5, 1_763_460_000))
    }

    @Test fun realDeviceMedusaAndGorgonMatchUpstreamGoWithZeroFlags() {
        val query = "device_platform=android&device_type=23127PN0CC&device_brand=Xiaomi&os_version=14&version_name=7.4.3.32&device_id=1234567890123456&ts=1793460000&_rticket=1793460000125"
        val body = """{"series_id":"7716027118269778969"}""".toByteArray()
        val ts = 1_793_460_000
        val querySm3 = sm3(query.toByteArray())
        val f13 = OpenHongguoRequestSigning.f13V5(querySm3, digest("MD5", body), ts)!!
        val device = OpenHongguoRequestSigning.medusaDeviceOf(
            mapOf(
                "device_type" to "23127PN0CC", "version_name" to "7.4.3.32",
                "device_brand" to "Xiaomi", "os_version" to "14", "device_id" to "1234567890123456",
            ),
        )!!
        val env = OpenHongguoRequestSigning.MedusaV5Env(
            launchMillis = 1_793_459_000_000L, pid = 4321L, ppid = 1234L, status = 369L,
        )
        val rnd = OpenHongguoRequestSigning.MedusaV5Random(1_327_614_909, 1_605_379_809, 1_001_584_842)
        val flags = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals(
            "JQfmag1MqaBpcuspH7JIRgJqKjzhJgABScrq8LI/AaIHWEw/xcHxGzReSRMu8ABU9ZTruZCo2C7Twu92RQY1TNZMEcBe0OT/t8uXsZ7Z6I2oRN5ujpM+5zu5OQaLkAAm/XE94RVDFUYQ2DTFPhF/yx9YC2toyhQiLZB7OCAeTSgmxo3Pj6cOxq8iKHH9Bo7BPktnsd31nm49UHe8Gxi/k8e1j3tjbce0gWKYeRZoPcHVRFdPQO9G7+ZqTVry1anIi3Fyn+hytoGd4QVvkcddvYhCCLW08DepRhB0P3lJaI8ypVnMAwhJ3xys2vTfj7MhHgXpJ8dZ1UVa7RwYLqC95QerPLo78HP10Yg0Zoz9c0E4zMmeNkap8sel5jeX2b/CzPkb+nyJI3aqgqKJl6ARafGkpuS7T0qOEH/Su80HbkmKOoMQkum021Y9wLbIpdUs/S8LOeYZdI/6ziTDKFUhgN3/7+NAHZbYMUIfaqOVXZECu7nvFhq/+sdlO6vRQa2FnCqJjmqvrURU0rq2RueS8jyW8Ti698ydSBaUxujDO6uEyAcck6od5OxqAxbPIg2YBMoHEhM0mb5JFd1epfAaNY1RYASk6s7MEmTlcZFecxs36/JUaK9L2qzn8/SdDSYbHodljfQ9pDhiau7Vo+4wbT5YfcLuD6y67OGeWFN8DfMJxI/1+av/uIrjUt1dHwEKTAVZHNMPXg9eg+ty6j9SrI6682WEVYNySN51X2KEOAU2T4A6DhDpQVF72ry6bgc3oh62ArXjQt7rbfyHUe6o2nwrVUD0G3R20KnwE/E3sQpBQujk0nokmEXsXQ2oG/W/JZF8zL+a52zSbipHWSKDBXLipq+CTISSq4tpRTFrZXaYPvDZu+egnYgjlbuiR8QfvMTBgDASKCWx864eDA6B0Bps7CqQqlPW7L5WbLyrqYl2KbwBKiB+WqdjRx1UL6SE2DO4OkS+pLUDOOzi8w41nOzDKvIByGoNKW6nIyYKgBFaDO4UJIyzfo1NTDe1VYMUh2ytjLSQF+EmqbC4vQOYAc7TBhMA8FSv3OJ76bEhqJBZ7q9ilhxydS8rci6feSxHU8D/+n8V//p/FbBf",
            OpenHongguoRequestSigning.assembleMedusaV5(
                querySm3, f13, ts, "1234567890123456", device, env, rnd, 55L, flags,
            ),
        )
        assertEquals(
            "8404341200008a29d659830fb7bcabd52ffd4a28fd6c1eb9c3a5",
            xGorgon(query, body, true, ts, 0x1234, 0x040a0300, flags),
        )
    }

    @Test fun deviceDerivationIsStableAndBoundToDeviceId() {
        val base = mapOf(
            "device_type" to "23127PN0CC", "version_name" to "7.3.9.32",
            "device_brand" to "Xiaomi", "os_version" to "14", "device_id" to "1234567890123456",
        )
        assertNull(OpenHongguoRequestSigning.medusaDeviceOf(mapOf("device_id" to "1234567890123456")))
        val first = OpenHongguoRequestSigning.medusaDeviceOf(base)!!
        assertEquals(first, OpenHongguoRequestSigning.medusaDeviceOf(base))
        assertEquals("23127PN0CC", first.model)
        assertEquals("7.3.9.32", first.appVersion)
        assertTrue(first.installMillis < 1_795_440_816_000L)
        assertTrue(first.storageFreeGB < first.storageGB)
        val other = OpenHongguoRequestSigning.medusaDeviceOf(base + ("device_id" to "1234567890123457"))!!
        assertTrue(first.installMillis != other.installMillis || first.storageFreeGB != other.storageFreeGB)
    }

    @Test fun remoteSignerGeneralPathUsesV5CleanFlagsAndSdkHeliosLicense() {
        val profile = SignerProfile(
            VendorConstants.device + mapOf("device_id" to "1234567890123456", "iid" to "1234567890123457", "cdid" to "cdid-1"),
            RemoteSigner.DEFAULT_USER_AGENT,
        )
        val store = InMemorySignerProfileStore().apply { save(profile) }
        val signer = RemoteSigner(store = store, clock = { 1_793_460_000_125L }, random = Random(11))
        val body = """{"series_id":"7716027118269778969"}""".toByteArray()
        val signed = signer.sign("https://api5-normal-sinfonlinea.fqnovel.com/novel/player/multi_video_detail/v1/", emptyMap(), body)
        val url = signed.url.toHttpUrl()
        val ts = url.queryParameter("ts")!!.toInt()
        val ticket = url.queryParameter("_rticket")!!.toLong()
        assertEquals("iid", url.queryParameterName(0))
        assertEquals("device_id", url.queryParameterName(1))
        assertEquals(ticket / 1000L, ts.toLong())
        assertEquals(ts.toString(), signed.headers["x-khronos"])
        assertEquals(ticket.toString(), signed.headers["x-ss-req-ticket"])
        assertEquals("0000", signed.headers.getValue("x-gorgon").substring(8, 12))
        assertEquals(digest("MD5", body).hex().uppercase(), signed.headers["x-ss-stub"])
        assertArrayEquals(le32(ts), decode64(signed.headers.getValue("x-argus")))
        assertArrayEquals(be32(ts), decode64(signed.headers.getValue("x-ladon")))

        val prefix = decode64(signed.headers.getValue("x-medusa")).copyOfRange(0, 20)
        for (i in prefix.indices) prefix[i] = (prefix[i].u() xor le32(ts)[i and 3].u()).toByte()
        assertArrayEquals(le32(5) + PlaybackV5Constants.magic, prefix)

        val heliosBytes = decode64(signed.headers.getValue("x-helios"))
        val heliosRandom = heliosBytes[0].u() or (heliosBytes[1].u() shl 8) or (heliosBytes[2].u() shl 16) or (heliosBytes[3].u() shl 24)
        assertEquals(assembleHelios(ts, heliosRandom, PlaybackV5Constants.license), signed.headers["x-helios"])

        // 播放路径仍走播放专用签名（保留真实 Argus 长度），不被通用签名替换。
        val player = signer.sign("https://api5-normal-sinfonlinea.fqnovel.com/novel/player/video_model/v1/", emptyMap(), body)
        assertTrue(decode64(player.headers.getValue("x-argus")).size > 4)
    }

    @Test fun generalSignPreservesBusinessLoginFlagOverProfileValue() {
        val store = InMemorySignerProfileStore().apply {
            save(SignerProfile(VendorConstants.device + mapOf(
                "device_id" to "1905892595378490", "iid" to "1905892595382586", "user_is_login" to "0",
            ), VendorConstants.APP_UA))
        }
        val signer = RemoteSigner(store = store)
        for (login in listOf("1", "0")) {
            val signed = signer.sign("https://example.com/reading/bookapi/plan/v1/", mapOf("user_is_login" to login))
            assertEquals(login, signed.url.toHttpUrl().queryParameter("user_is_login"))
        }
    }

    @Test fun emulatorLayoutFallsBackTo0800FlagsWhenDeviceTypeAbsent() {
        val values = mapOf("device_id" to "1234567890123456", "version_name" to "7.3.9.32")
        val profile = SignerProfile(values, RemoteSigner.DEFAULT_USER_AGENT)
        val signed = OpenHongguoRequestSigning.sign(
            "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
            values, null, profile, 1_793_460_000_123L, Random(3),
        )
        assertEquals("0800", signed.headers.getValue("x-gorgon").substring(8, 12))
        val ts = signed.headers.getValue("x-khronos").toInt()
        val prefix = decode64(signed.headers.getValue("x-medusa")).copyOfRange(0, 20)
        for (i in prefix.indices) prefix[i] = (prefix[i].u() xor le32(ts)[i and 3].u()).toByte()
        assertArrayEquals(le32(5) + PlaybackV5Constants.magic, prefix)
    }
}
