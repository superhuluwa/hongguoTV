// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/** 更新、下载、启动上报和心跳共用的服务入口。 */
object AppServiceEndpoints {
    const val PRIMARY = "https://hg.678120.cn:8888"
    const val BACKUP = "http://123.57.172.104"

    // 兼容服务端仍返回旧入口的安装包链接，下载时改写为当前线路地址。
    private val origins = listOf(
        PRIMARY,
        BACKUP,
        "http://taihe.678120.cn:8008",
        "http://192.168.3.77:8008",
    ).map { it.toHttpUrl() }
    private val apkPath = Regex("^/api/v1/releases/[0-9]+/apk/?$")

    fun normalize(endpoint: String?): String = if (endpoint == BACKUP) BACKUP else PRIMARY

    fun other(endpoint: String): String = if (endpoint == PRIMARY) BACKUP else PRIMARY

    /** 只替换服务入口，完整保留版本、渠道、任务号等路径和查询参数。 */
    fun urlAt(url: String, endpoint: String): String {
        require(endpoint == PRIMARY || endpoint == BACKUP) { "未知服务地址" }
        val base = endpoint.toHttpUrl()
        return url.toHttpUrl().newBuilder()
            .scheme(base.scheme).host(base.host).port(base.port)
            .build().toString()
    }

    /** 外部下载链接保持原样；只有本服务的 APK 接口参与主备切换。 */
    fun isManagedDownload(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return apkPath.matches(parsed.encodedPath) && origins.any {
            it.scheme == parsed.scheme && it.host == parsed.host && it.port == parsed.port
        }
    }
}

/** 主备状态在进程内共享；代次用于丢弃切换前已发出请求的过期结果。 */
class AppServiceRouter(
    initialEndpoint: String = AppServiceEndpoints.PRIMARY,
    private val onChanged: (Selection) -> Unit = {},
) {
    data class Selection(val endpoint: String, val generation: Long)

    private var selected = Selection(AppServiceEndpoints.normalize(initialEndpoint), 0L)

    @Synchronized
    fun snapshot(): Selection = selected

    /** 网络或服务响应失败时立即尝试另一入口；业务和本地存储错误不触发切换。 */
    fun <T> execute(request: (String) -> T): T {
        val first = snapshot()
        try {
            return request(first.endpoint)
        } catch (failure: IOException) {
            preferBackup(first)
            val current = snapshot()
            // 其他请求可能已经完成切换或恢复，优先采用其更新后的决定。
            val second = if (current.generation != first.generation) current else {
                Selection(AppServiceEndpoints.other(first.endpoint), current.generation)
            }
            try {
                val result = request(second.endpoint)
                accept(second)
                return result
            } catch (secondary: IOException) {
                preferBackup(second)
                if (secondary !== failure) secondary.addSuppressed(failure)
                throw secondary
            }
        }
    }

    /** 只有本轮备用状态仍然有效时，才接受主服务健康探测的恢复结果。 */
    @Synchronized
    fun recoverPrimary(expected: Selection): Boolean {
        if (selected != expected || selected.endpoint != AppServiceEndpoints.BACKUP) return false
        select(AppServiceEndpoints.PRIMARY)
        return true
    }

    @Synchronized
    private fun preferBackup(attempt: Selection) {
        if (selected == attempt && attempt.endpoint == AppServiceEndpoints.PRIMARY) {
            select(AppServiceEndpoints.BACKUP)
        }
    }

    @Synchronized
    private fun accept(attempt: Selection) {
        if (selected.generation == attempt.generation && selected.endpoint != attempt.endpoint) {
            select(attempt.endpoint)
        }
    }

    /** 调用方持锁；通知和持久化按切换次序执行，避免旧状态覆盖新状态。 */
    private fun select(endpoint: String) {
        selected = Selection(endpoint, selected.generation + 1)
        onChanged(selected)
    }
}
