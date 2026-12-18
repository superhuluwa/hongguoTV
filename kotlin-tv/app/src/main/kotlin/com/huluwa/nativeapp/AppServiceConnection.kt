// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.content.Context
import android.content.SharedPreferences
import com.hongguotv.core.AppServiceEndpoints
import com.hongguotv.core.AppServiceRouter
import com.hongguotv.core.HeartbeatTransport
import com.hongguotv.core.OkHttpHeartbeatTransport
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** 自有统计服务路由；更新检查与下载使用独立的健康记录和 GitHub 应急线路。 */
object AppServiceConnection {
    private const val PREFS = "app-service-routing-v1"
    private const val KEY_ENDPOINT = "active_endpoint"
    private const val KEY_PROBE_STEP = "primary_probe_step"
    private const val KEY_NEXT_PROBE = "next_primary_probe_at"
    private val probeMinutes = longArrayOf(1, 2, 4, 6, 8)
    private val scheduler = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "hongguotv-service-recovery")
    }
    private val ready = CountDownLatch(1)
    private val scheduleLock = Any()
    @Volatile private var initialized = false
    private var preferences: SharedPreferences? = null
    private lateinit var router: AppServiceRouter
    private var scheduledSelection = AppServiceRouter.Selection(AppServiceEndpoints.PRIMARY, 0L)
    private var probeStep = 0
    private var probeTask: ScheduledFuture<*>? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()
    private val healthHttp = http.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val heartbeatHttp = OkHttpHeartbeatTransport(http)

    val heartbeatTransport = HeartbeatTransport { url, body ->
        connection().execute { endpoint ->
            val code = heartbeatHttp.post(AppServiceEndpoints.urlAt(url, endpoint), body)
            if (code != 200 && code != 201 && code != 204) throw IOException("HTTP $code")
            code
        }
    }

    /** attachBaseContext 只提交后台任务，SP 读取和网络操作都不阻塞主线程。 */
    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext ?: context
        scheduler.execute {
            try {
                preferences = runCatching { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
                    .onFailure { RuntimeLog.add("服务线路缓存读取失败：${it.message}") }.getOrNull()
                val saved = runCatching { preferences?.all.orEmpty() }.getOrDefault(emptyMap())
                val endpoint = AppServiceEndpoints.normalize(saved[KEY_ENDPOINT] as? String)
                router = AppServiceRouter(endpoint, ::onEndpointChanged)
                val selection = router.snapshot()
                synchronized(scheduleLock) {
                    scheduledSelection = selection
                    if (endpoint == AppServiceEndpoints.BACKUP) {
                        probeStep = (saved[KEY_PROBE_STEP] as? Int ?: 0).coerceIn(0, probeMinutes.lastIndex)
                        val savedTime = saved[KEY_NEXT_PROBE] as? Long ?: 0L
                        val delay = if (savedTime > 0) {
                            (savedTime - System.currentTimeMillis()).coerceIn(0L, intervalMillis())
                        } else intervalMillis()
                        scheduleProbeLocked(selection, delay)
                    }
                }
                RuntimeLog.add("服务线路缓存已加载：$endpoint")
            } finally {
                ready.countDown()
            }
        }
    }

    private fun connection(): AppServiceRouter {
        check(initialized) { "服务路由尚未初始化" }
        ready.await()
        return router
    }

    private fun onEndpointChanged(selection: AppServiceRouter.Selection) {
        synchronized(scheduleLock) {
            scheduledSelection = selection
            probeStep = 0
            probeTask?.cancel(false)
            probeTask = null
            if (selection.endpoint == AppServiceEndpoints.BACKUP) {
                scheduleProbeLocked(selection, intervalMillis())
            } else {
                persistLocked(selection, 0L)
            }
        }
        RuntimeLog.add("服务线路切换：${selection.endpoint}")
    }

    /** 这里只安排任务和保存状态，网络探测始终在锁外执行。 */
    private fun scheduleProbeLocked(selection: AppServiceRouter.Selection, delayMillis: Long) {
        probeTask?.cancel(false)
        persistLocked(selection, System.currentTimeMillis() + delayMillis)
        probeTask = scheduler.schedule({ probePrimary(selection) }, delayMillis, TimeUnit.MILLISECONDS)
    }

    private fun persistLocked(selection: AppServiceRouter.Selection, nextProbeAt: Long) {
        val target = preferences ?: return
        val saved = runCatching {
            target.edit()
                .putString(KEY_ENDPOINT, selection.endpoint)
                .putInt(KEY_PROBE_STEP, probeStep)
                .putLong(KEY_NEXT_PROBE, nextProbeAt)
                .putLong("state_saved_at", System.currentTimeMillis())
                .commit()
        }.getOrDefault(false)
        if (!saved) RuntimeLog.add("服务线路缓存保存失败，当前进程继续使用 ${selection.endpoint}")
    }

    private fun intervalMillis(): Long = TimeUnit.MINUTES.toMillis(probeMinutes[probeStep])

    private val healthResults = mutableMapOf<String, Pair<Long, Boolean>>()

    /** 更新恢复与统计恢复共用短期探测结果，避免同一入口被同时重复探测。 */
    internal fun isHealthy(endpoint: String): Boolean = synchronized(healthResults) {
        require(endpoint == AppServiceEndpoints.PRIMARY || endpoint == AppServiceEndpoints.BACKUP)
        val now = System.currentTimeMillis()
        healthResults[endpoint]?.takeIf { now >= it.first && now - it.first < 5_000L }?.let { return@synchronized it.second }
        val healthy = runCatching {
            val request = Request.Builder().url("$endpoint/healthz").header("Cache-Control", "no-cache").get().build()
            healthHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) false else {
                    val result = JSONObject(response.body?.string().orEmpty())
                    result.optString("service") == "hongguoTvServer" && result.optString("status") == "ok"
                }
            }
        }.getOrDefault(false)
        healthResults[endpoint] = System.currentTimeMillis() to healthy
        healthy
    }

    private fun probePrimary(expected: AppServiceRouter.Selection) {
        if (router.snapshot() != expected) return
        val healthy = isHealthy(AppServiceEndpoints.PRIMARY)
        if (healthy) {
            if (router.recoverPrimary(expected)) RuntimeLog.add("主服务恢复，后续请求已切回主线路")
            return
        }
        synchronized(scheduleLock) {
            if (scheduledSelection != expected) return
            probeStep = (probeStep + 1).coerceAtMost(probeMinutes.lastIndex)
            scheduleProbeLocked(expected, intervalMillis())
            RuntimeLog.add("主服务尚未恢复，${probeMinutes[probeStep]} 分钟后再次探测")
        }
    }
}
