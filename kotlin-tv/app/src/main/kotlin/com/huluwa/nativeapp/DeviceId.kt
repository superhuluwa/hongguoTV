// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.content.Context
import java.security.SecureRandom

/**
 * 本机匿名设备 ID。
 *
 * 首次启动生成 32 位随机码，写入独立 SharedPreferences；之后进程内只读内存缓存。
 * 只有卸载或清除应用数据才会生成新 ID，正常升级和重启保持不变。
 */
object DeviceId {
    private const val PREFS = "device_identity"
    private const val KEY_ID = "device_id"
    private const val LENGTH = 32
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

    @Volatile
    private var cached: String? = null
    /** 是否已经合并过旧版保存在 install_stats 中且格式有效的安装 ID。 */
    @Volatile
    private var legacyMigrated: Boolean = false

    /** 返回当前设备 ID；缓存命中时不访问 SharedPreferences。 */
    @Synchronized
    fun get(context: Context): String {
        cached?.let { return it }
        // 冷启动更新可早于 Application 注册完成，此时直接使用进程级 base Context。
        val app = context.applicationContext ?: context
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_ID, null)?.takeIf(::valid)
        // 从旧版升级时复用原来的安装 ID，避免设备被误算成一次新安装。
        val legacy = if(!legacyMigrated && stored==null) {
            app.getSharedPreferences("install_stats", Context.MODE_PRIVATE)
                .getString("install_id", null)?.takeIf(::valid)
        } else null
        legacyMigrated=true
        val value = stored ?: legacy ?: generate().also {
            prefs.edit().putString(KEY_ID, it).commit()
        }
        if(stored==null && legacy!=null) prefs.edit().putString(KEY_ID, legacy).commit()
        cached = value
        return value
    }

    /** 供测试和诊断使用；UI 不应直接生成新的设备 ID。 */
    internal fun generate(): String {
        val random = SecureRandom()
        return buildString(LENGTH) {
            repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }
    }

    private fun valid(value: String?) = value != null && value.length == LENGTH &&
        value.all { it in ALPHABET }
}
