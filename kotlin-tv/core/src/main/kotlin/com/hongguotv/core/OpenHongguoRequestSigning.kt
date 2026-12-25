// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

/**
 * openhongguo 通用请求签名（含 PR #30 修复），移植自 internal/protocol/sign/request.go、
 * medusa_v5.go、medusa_device.go 与 f13_v5.go。
 * 来源：https://github.com/beilunyang/openhongguo/tree/main/internal/protocol/sign
 *
 * 与旧版 v04.06.04 通用签名（Medusa field21=312、Gorgon 标志 40/01）相比，这里统一使用
 * v04.10.03 V5 Medusa（field21=369）、V5 Gorgon（SDK 码 0x040a0300）和 V5 Helios（许可证 646637794）。
 * 查询串带 `device_type` 时使用真机布局，且 Medusa field 10 与 Gorgon 第 4、5 字节必须同为全零标志：
 * 真机布局携带抓包机的 `04 05` 风险位、或 Gorgon/Medusa 标志不一致时，平台会对详情等接口返回
 * HTTP 200 空体（ErrAnonymousLimited，2026-12 实测可 100% 复现）。
 */
internal object OpenHongguoRequestSigning {
    private const val SDK_CODE = 0x040a0300
    private const val DEVICE_STATUS = 369L
    private val deviceFlags = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0)
    private val emulatorFlags = byteArrayOf(8, 0, 0, 0, 0, 0, 0, 0)
    private val launched = System.currentTimeMillis()
    private val processSeed = System.nanoTime() and Long.MAX_VALUE
    private val pid = 3000L + processSeed % 25000L
    private val ppid = 500L + (processSeed / 25000L) % 700L
    private val medusaCounter = AtomicLong(20L + Math.floorMod(System.nanoTime(), 100L))

    // 与 SDK DeviceQueryPairs 完全一致的顺序；顺序属于签名内容。
    private val deviceKeys = listOf(
        "iid", "device_id", "ac", "channel", "aid", "app_name", "cdid", "version_code",
        "version_name", "device_platform", "os", "ssmix", "device_type", "device_brand",
        "language", "os_api", "os_version", "manifest_version_code", "resolution", "dpi",
        "update_version_code", "host_abi", "dragon_device_type", "pv_player", "compliance_status",
        "need_personal_recommend", "player_so_load", "is_android_pad_screen", "openudid",
    )

    /** 生成通用 GET/POST 请求地址与六个签名头；调用方必须原样发送返回的 URL 与 body 字节。 */
    fun sign(
        url: String,
        values: Map<String, String>,
        body: ByteArray?,
        profile: SignerProfile,
        nowMillis: Long,
        random: Random,
    ): SignedRequest {
        val ordered = linkedMapOf<String, String>()
        for (key in deviceKeys) values[key]?.let { ordered[key] = it }
        for ((key, value) in values) {
            if (key !in ordered && key !in setOf("ts", "_rticket", "user_is_login")) ordered[key] = value
        }
        val bodyMd5 = body?.let { digest("MD5", it) } ?: ByteArray(16)
        val entropy = drawEntropy(nowMillis, random)
        // 环境块字段 3 对应消息计数器在循环外只取一次，计数器在每次组包时递增。
        val randoms = MedusaV5Random(
            message = entropy.messageRandom and Int.MAX_VALUE,
            key = entropy.random and Int.MAX_VALUE,
            packed = entropy.packedRandom and Int.MAX_VALUE,
        )
        for (offset in 0L until 256L) {
            val ticket = nowMillis + offset
            val ts = (ticket / 1000L).toInt()
            val query = encodeSdkQuery(ordered + linkedMapOf("ts" to ts.toString(), "_rticket" to ticket.toString()))
            val querySm3 = sm3(query.toByteArray(Charsets.UTF_8))
            val f13 = f13V5(querySm3, bodyMd5, ts) ?: continue
            val device = medusaDeviceOf(ordered)
            val flags = if (device != null) deviceFlags else emulatorFlags
            val env = MedusaV5Env(
                launchMillis = launched, pid = pid, ppid = ppid, status = DEVICE_STATUS,
                unH = 2398682137L, sts = 27L, fkd = 1963693275L, pd = 1442983616L,
            )
            val headers = linkedMapOf(
                "Accept" to "application/json; charset=utf-8,application/x-protobuf",
                "x-xs-from-web" to "0",
                "x-ss-req-ticket" to ticket.toString(),
                "x-tt-request-tag" to "t=0;n=0",
                "sdk-version" to "2",
                "passport-sdk-version" to "50561",
                "x-vc-bdturing-sdk-version" to "3.7.2.cn",
                "x-khronos" to ts.toString(),
                "x-ladon" to be32(ts).base64(),
                "x-argus" to le32(ts).base64(),
                "x-gorgon" to xGorgon(query, body, body != null, ts, entropy.gorgonRandom, SDK_CODE, flags),
                "x-helios" to assembleHelios(ts, entropy.heliosRandom, PlaybackV5Constants.license),
                "x-medusa" to assembleMedusaV5(querySm3, f13, ts, profile.deviceId, device, env, randoms, medusaCounter.incrementAndGet(), flags),
                "x-tt-dt" to "",
            )
            if (body != null) {
                headers["Content-Type"] = "application/json; charset=UTF-8"
                headers["x-ss-stub"] = bodyMd5.hex().uppercase(java.util.Locale.ROOT)
            }
            return SignedRequest("${url.substringBefore('?')}?$query", headers, body)
        }
        throw SignatureException("无法生成 openhongguo 通用签名，请重试")
    }

    // ---------------- 字段 13（分支 5 与分支 12） ----------------

    internal fun f13V5Variant(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): Int =
        getIv(getIv(getIv(0x20230928, querySm3), bodyMd5), le32(ts)) and 15

    /** 计算 V5 field 13 的 20 字节结果；SDK 共 16 个变体，这里实现 5 和 12，其余返回 null 由 _rticket 重选。 */
    internal fun f13V5(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray? {
        val head = when (f13V5Variant(querySm3, bodyMd5, ts)) {
            5 -> f13V5HeadMd5(querySm3, bodyMd5, ts)
            // 分支 12 头部与播放签名中的 field13 前 16 字节相同。
            12 -> OpenHongguoPlaybackSigning.field13(querySm3, bodyMd5, ts).copyOfRange(0, 16)
            else -> return null
        }
        return head + f13V5Tail(head)
    }

    private fun f13V5Tail(head: ByteArray): ByteArray {
        var hash = 0x20220420
        for (i in 0 until 8) {
            hash = if (i and 1 == 0) {
                (hash shl 7) xor head[i].u() xor (hash ushr 3) xor hash
            } else {
                (((hash shl 11) or head[i].u()) xor (hash ushr 5) xor hash).inv()
            }
        }
        val tail = le32(hash)
        tail[0] = (tail[0].u() and 0xdb).toByte()
        tail[3] = (tail[3].u() xor 1).toByte()
        return tail
    }

    private fun ror8(value: Byte, count: Int): Byte {
        val v = value.u()
        val s = count and 7
        return (if (s == 0) v else (v ushr s) or (v shl (8 - s))).toByte()
    }

    /** 变体 5：按时间戳旋转常量与 IV 的单块定制 MD5 压缩。 */
    private fun f13V5HeadMd5(querySm3: ByteArray, bodyMd5: ByteArray, ts: Int): ByteArray {
        val input = querySm3 + bodyMd5 + le32(ts)
        val bb = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN)
        val pad = ByteArray(8) { ror8(F13_V5_PAD[it], (ts - 1) and 7) }
        val padBb = ByteBuffer.wrap(pad).order(ByteOrder.LITTLE_ENDIAN)
        val m = intArrayOf(
            bb.getInt(36), bb.getInt(32), padBb.getInt(0), bb.getInt(24),
            bb.getInt(40), bb.getInt(28), padBb.getInt(4), bb.getInt(44),
            bb.getInt(0), bb.getInt(4), bb.getInt(8), 0x1a0,
            bb.getInt(48), bb.getInt(16), bb.getInt(20), bb.getInt(12),
        )
        val iv = IntArray(4) { F13_V5_IV[it].ror((ts + 2) and 31) }
        var a = iv[0]; var b = iv[1]; var c = iv[2]; var d = iv[3]
        for (i in 0 until 64) {
            val f = when (i / 16) {
                0 -> d xor (b and (c xor d))
                1 -> c xor (d and (b xor c))
                2 -> b xor c xor d
                else -> c xor (b or d.inv())
            }
            val k = F13_V5_K[i].ror((ts + 3 + i / 16) and 31)
            val x = a + f + m[F13_V5_ORDER[i]] + k
            val nextB = b + x.rol(F13_V5_SHIFT[i])
            val nextC = b
            val nextD = c
            a = d
            b = nextB
            c = nextC
            d = nextD
        }
        val state = intArrayOf(a, b, c, d)
        val out = ByteArray(16)
        for (i in 0 until 4) {
            val word = (iv[i] + state[i]) xor F13_V5_FINAL[i].ror((ts + 8) and 31)
            le32(word).copyInto(out, i * 4)
        }
        return out
    }

    private val F13_V5_IV = intArrayOf(0x79e0f2fb, 0xc8b52570.toInt(), 0xebc2f8cd.toInt(), 0x7c104d93)
    private val F13_V5_FINAL = intArrayOf(0x19be4866, 0xe85986b4.toInt(), 0xe19b326e.toInt(), 0x71d1d7d4)
    private val F13_V5_PAD = byteArrayOf(0x84.toByte(), 0x96.toByte(), 0x77, 0x9d.toByte(), 0xd4.toByte(), 0x15, 0x0b, 0xf8.toByte())
    private val F13_V5_K = intArrayOf(
        0xa7aefe20.toInt(), 0x7149f1d6, 0x47e4ca07, 0xe9b58f67.toInt(), 0x93b924de.toInt(), 0xc614d0f5.toInt(), 0x38afe0ef, 0xb2bbad73.toInt(),
        0xe24444c3.toInt(), 0x9d3aec9b.toInt(), 0xdf7b37e4.toInt(), 0xd8b16d40.toInt(), 0xf8ac31b8.toInt(), 0x76b9a90b, 0x31d833ee, 0x953fce64.toInt(),
        0x6a6b2b48, 0x8c138276.toInt(), 0x6d24a010, 0x18da124b, 0xbbeb82ee.toInt(), 0x39f7ea56, 0x149f4fe1, 0x229946bc,
        0x0327f309, 0xf4f50e66.toInt(), 0x62d569aa, 0x78419f92, 0x4db088a7, 0x7430a018, 0xf31d88f4.toInt(), 0x2f4ed651,
        0x9b13fe59.toInt(), 0x45c5910d, 0x374bf0ec, 0xd5a5b69e.toInt(), 0xefaceb16.toInt(), 0x714f4811, 0x4c98233b, 0xc9e6e7b1.toInt(),
        0xd0623b3f.toInt(), 0xdf5e4f6f.toInt(), 0xccb31244.toInt(), 0xaddab856.toInt(), 0x6faf9c9e.toInt(), 0x62804e10, 0x6fa7e29d, 0x7e429d51,
        0xcdb31e01.toInt(), 0xb339e419.toInt(), 0xe497a8a3.toInt(), 0xebeca6bc.toInt(), 0x1746cd57, 0xfbf4f54a.toInt(), 0xd5ea2a8b.toInt(), 0xb4f02ed2.toInt(),
        0x0512b192, 0xefad4d29.toInt(), 0xd59bec05.toInt(), 0x2a1436e2, 0xfaea73c1.toInt(), 0x1ebdbae8, 0x8ff257bd.toInt(), 0x2d59351d,
    )
    private val F13_V5_ORDER = intArrayOf(
        0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
        0, 10, 5, 14, 3, 4, 15, 13, 6, 1, 12, 8, 9, 7, 11, 2,
        8, 10, 3, 1, 14, 3, 7, 2, 5, 0, 13, 9, 11, 4, 15, 12,
        8, 9, 15, 10, 2, 6, 5, 13, 13, 1, 7, 3, 11, 14, 4, 12,
    )
    private val F13_V5_SHIFT = intArrayOf(
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
        5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
        4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
        6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
    )

    // ---------------- V5 Medusa 消息与环境布局 ----------------

    internal data class MedusaV5Device(
        val appVersion: String,
        val model: String,
        val brand: String,
        val osVersion: String,
        val installMillis: Long,
        val storageGB: Float,
        val storageFreeGB: Float,
        val memoryGB: Float,
        val memoryFreeGB: Float,
    )

    internal data class MedusaV5Env(
        val launchMillis: Long,
        val pid: Long,
        val ppid: Long,
        val channel: String = "xiaomi_8662_64",
        val unH: Long = 2398682137L,
        val sts: Long = 27L,
        val fkd: Long = 1963693275L,
        val pd: Long = 1442983616L,
        val lp: String = "2|520830913092|521433182354|2078052786776|1081701896",
        val fl: String = "0|0|2523408538|2586339478|997724116|0|0|0|0|606600138",
        val status: Long = 369L,
    )

    internal data class MedusaV5Random(val message: Int, val key: Int, val packed: Int)

    /** 按查询串里的机型信息构造真机布局；存储、内存和安装时间由 device_id 确定性派生，同一设备恒定。 */
    internal fun medusaDeviceOf(values: Map<String, String>): MedusaV5Device? {
        val model = values["device_type"].orEmpty()
        if (model.isEmpty()) return null
        val deviceId = values["device_id"].orEmpty()
        val digest = MessageDigest.getInstance("SHA-256").digest("medusa-device\u0000$deviceId".toByteArray(Charsets.UTF_8))
        val buf = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        fun pick(index: Int, mod: Long): Long = (buf.getInt(index * 4).toLong() and 0xffffffffL) % mod
        val day = 24L * 60 * 60 * 1000L
        val storage = floatArrayOf(106.83f, 108.57f, 229.36f, 233.91f, 487.62f)[pick(0, 5).toInt()] +
            pick(1, 400).toFloat() / 1000f
        val memory = floatArrayOf(5.37f, 7.42f, 11.18f, 15.07f)[pick(2, 4).toInt()] +
            pick(3, 90).toFloat() / 1000f
        return MedusaV5Device(
            appVersion = values["version_name"].orEmpty(),
            model = model,
            brand = values["device_brand"].orEmpty(),
            osVersion = values["os_version"].orEmpty(),
            installMillis = MEDUSA_INSTALL_ANCHOR - day - pick(4, 20 * day),
            storageGB = storage,
            storageFreeGB = storage * (0.25f + pick(5, 500).toFloat() / 1000f),
            memoryGB = memory,
            memoryFreeGB = 0.35f + pick(6, 900).toFloat() / 1000f,
        )
    }

    private const val MEDUSA_INSTALL_ANCHOR = 1795440816000L

    internal fun assembleMedusaV5(
        querySm3: ByteArray,
        f13: ByteArray,
        ts: Int,
        deviceId: String,
        device: MedusaV5Device?,
        env: MedusaV5Env,
        rnd: MedusaV5Random,
        nextCount: Long,
        flags: ByteArray,
    ): String {
        val messageRandom = rnd.message and Int.MAX_VALUE
        val keyRandom = rnd.key and Int.MAX_VALUE
        val packedRandom = rnd.packed and Int.MAX_VALUE
        val t = ts.toLong()
        val counters = if (device != null) {
            protoSInt(1, nextCount) + protoSInt(2, 5) + protoSInt(3, 694367) + protoSInt(5, 694367)
        } else {
            protoSInt(1, 694367) + protoSInt(2, 694367) + protoSInt(3, 694367) + protoSInt(5, 694367)
        }
        val appVersion = if (device != null) protoString(7, device.appVersion) else ByteArray(0)
        val envBlock = if (device != null) {
            val uptime = (t - env.launchMillis / 1000).coerceAtLeast(1)
            protoSInt(1, uptime) + protoString(6, "v04.10.03.04-bugfix") + protoSInt(7, env.pid) +
                protoString(8, env.channel) +
                protoBytes(12, deviceBlock(deviceId, device, env, t * 1000 + messageRandom % 1000)) +
                protoKey(13, 2) + byteArrayOf(0) + protoString(14, device.appVersion.ifEmpty { "!notset!" }) +
                protoSInt(15, env.ppid) + protoSInt(18, t + 766353820L) +
                protoSInt(19, t + 16L) + protoSInt(20, t - 1072050540L)
        } else {
            protoString(6, "v04.10.03.04-bugfix") + protoSInt(7, env.pid) +
                protoString(8, env.channel) +
                protoBytes(12, emulatorDeviceBlock(deviceId, env.launchMillis)) +
                protoKey(13, 2) + byteArrayOf(0) + protoString(14, "!notset!") +
                protoSInt(15, env.ppid) + protoSInt(18, t + 766353820L) +
                protoSInt(19, t + 16L) + protoSInt(20, t - 1072050540L)
        }
        val message = protoBytes(1, PlaybackV5Constants.magic) + protoSInt(2, 5) +
            protoSInt(3, messageRandom.toLong()) + protoString(4, SIGN_APP_ID) +
            protoString(5, deviceId) + protoString(6, PlaybackV5Constants.license) +
            appVersion + protoString(8, "v04.10.03-ml-android") +
            protoSInt(9, SDK_CODE.toLong()) + protoBytes(10, flags) + protoSInt(12, t) +
            protoBytes(13, f13) + protoBytes(14, querySm3.copyOfRange(0, 6)) + protoBytes(15, counters) +
            protoSInt(17, t) + protoString(20, "none") + protoSInt(21, env.status) +
            protoBytes(23, envBlock) +
            protoString(
                24,
                "{\"cmr\":16777216,\"cmr2\":16777216,\"un_h\":${env.unH},\"vpn\":0,\"sts\":${env.sts},\"kd\":0,\"fkd\":${env.fkd},\"pd\":${env.pd},\"lp\":\"${env.lp}\",\"fl\":\"${env.fl}\",\"dyn\":\"\",\"do\":0,\"tk\":true}",
            )
        val (hash, seed) = keyHash(PlaybackV5Constants.signKey, keyRandom)
        val transformed = (flags + xmxor(message, hash)).reversedArray()
        for (i in transformed.indices) {
            transformed[i] = (transformed[i].u() xor seed[i.inv() and 3].u()).toByte()
        }
        val check = 0x18000001 or ((querySm3[0].u() and 63) shl 14) or ((f13[0].u() and 63) shl 8)
        val packed = byteArrayOf(0xca.toByte()) + le32(packedRandom) + le32(check) + transformed +
            byteArrayOf((keyRandom ushr 16).toByte(), (keyRandom ushr 24).toByte())
        val key = PlaybackV5Constants.signKey
        val encrypted = PlaybackV5Aes(digest("MD5", key.copyOfRange(0, 16)), ts)
            .encrypt(packed, digest("MD5", key.copyOfRange(16, 32)))
        val prefix = le32(5) + PlaybackV5Constants.magic
        for (i in prefix.indices) prefix[i] = (prefix[i].u() xor le32(ts)[i and 3].u()).toByte()
        return (prefix + byteArrayOf(keyRandom.toByte(), (keyRandom ushr 8).toByte(), 0, 1) + encrypted).base64()
    }

    private fun deviceBlock(deviceId: String, device: MedusaV5Device, env: MedusaV5Env, nowMillis: Long): ByteArray {
        val unset = "!notset!"
        fun str(tag: Int, value: String) = protoString(tag, value.ifEmpty { unset })
        return protoSInt(1, 1) + protoString(3, SIGN_APP_ID) + protoString(4, deviceId) +
            protoString(5, unset) + protoString(6, "!noperm!") + protoSInt(7, -888888) +
            protoSInt(8, -888888) + protoSInt(9, 2) + protoSInt(10, -888888) +
            protoString(11, unset) + protoString(12, "Asia/Shanghai,8") + protoString(13, "zh_CN") +
            protoSInt(14, 8) + protoFloat(16, device.storageGB) + protoFloat(17, device.storageFreeGB) +
            protoFloat(18, device.memoryGB) + protoFloat(19, device.memoryFreeGB) +
            protoFloat(20, device.storageGB * 2f) + protoFloat(21, device.storageFreeGB * 2f) +
            str(22, device.osVersion) + protoSInt(23, 60) + protoSInt(24, 10) +
            protoSInt(25, device.installMillis) + protoSInt(26, env.launchMillis + 540) +
            protoSInt(27, device.installMillis) + protoSInt(28, nowMillis) + protoSInt(29, 1) +
            str(30, device.model) + str(31, device.brand) + protoString(32, unset) +
            protoString(33, unset) + protoString(34, unset) + str(35, device.brand) +
            protoString(36, unset) + protoSInt(38, 3) + protoSInt(40, env.launchMillis)
    }

    private fun emulatorDeviceBlock(deviceId: String, launchMillis: Long): ByteArray {
        val unset = "!notset!"
        val out = java.io.ByteArrayOutputStream()
        out.write(protoSInt(1, 1))
        out.write(protoString(3, SIGN_APP_ID))
        out.write(protoString(4, deviceId))
        for (tag in 5..40) {
            val bytes = when {
                tag == 5 || tag == 6 || (tag in 11..13) || tag == 15 || tag == 22 || (tag in 30..37) ->
                    protoString(tag, unset)
                (tag in 7..10) || tag == 14 || (tag in 23..25) || tag == 27 || tag == 29 || tag == 38 ->
                    protoSInt(tag, -999999)
                tag in 16..21 -> protoFloat(tag, -999999f)
                tag == 26 || tag == 28 || tag == 40 -> protoSInt(tag, launchMillis)
                else -> ByteArray(0)
            }
            out.write(bytes)
        }
        return out.toByteArray()
    }

    /** 与上游 encodeComponent 一致：保留 RFC 3986 的非保留字符 !'()*~。 */
    private fun encodeSdkQuery(values: Map<String, String>): String {
        fun component(value: String) = encodePart(value).replace("%21", "!")
            .replace("%27", "'").replace("%28", "(").replace("%29", ")")
        return values.entries.joinToString("&") { (key, value) -> "${component(key)}=${component(value)}" }
    }
}
