// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.hongguotv.core.AppServiceEndpoints
import com.hongguotv.core.AppUpdateChecker
import com.hongguotv.core.AppUpdateInfo
import com.hongguotv.core.AppUpdateOperation
import com.hongguotv.core.AppUpdateRouting
import com.hongguotv.core.AppUpdateSource
import com.hongguotv.core.AppUpdateUnavailableException
import com.hongguotv.core.GitHubAppUpdate
import com.hongguotv.core.OkHttpAppUpdateTransport
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** 更新专用路由；统计请求始终只交给自有服务，不发送到 GitHub 或镜像。 */
object AppUpdateConnection {
    private const val PREFS = "app-update-routing-v2"
    private const val KEY_STATE = "routing_state"
    private val ready = CountDownLatch(1)
    private val checkLock = Any()
    private val recoveryLock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "hongguotv-update-recovery")
    }
    private val ownTransport = OkHttpAppUpdateTransport(OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS).build())
    @Volatile private var initialized = false
    private var preferences: SharedPreferences? = null
    private lateinit var routing: AppUpdateRouting
    private var recoveryTask: ScheduledFuture<*>? = null
    private var recoveryAt = 0L
    private var recovering = false

    /** 配置读取、持久化和所有网络请求都在后台线程进行。 */
    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext ?: context
        scheduler.execute {
            try {
                preferences = runCatching { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
                    .onFailure { RuntimeLog.add("更新线路缓存读取失败：${it.message}") }.getOrNull()
                val saved = runCatching { preferences?.getString(KEY_STATE, null) }.getOrNull()
                val legacyEndpoint = if (saved == null) runCatching {
                    app.getSharedPreferences("app-service-routing-v1", Context.MODE_PRIVATE)
                        .getString("active_endpoint", null)
                }.getOrNull() else null
                val hint = if (legacyEndpoint == AppServiceEndpoints.BACKUP) AppUpdateSource.BACKUP else AppUpdateSource.PRIMARY
                routing = AppUpdateRouting(saved, hint, onChanged = ::persist)
                RuntimeLog.add("更新线路缓存已加载：${routing.preferredSource(AppUpdateOperation.CHECK).label}")
            } finally {
                if (!::routing.isInitialized) routing = AppUpdateRouting(onChanged = ::persist)
                ready.countDown()
            }
            scheduleRecovery()
        }
    }

    fun check(deviceId: String? = null): AppUpdateInfo? {
        awaitReady()
        // 手动检查与冷启动检查串行执行，避免同一批来源被重复请求。
        return synchronized(checkLock) {
            val failures = mutableListOf<IOException>()
            for (source in routing.sources(AppUpdateOperation.CHECK, force = deviceId == null)) {
                val attempt = routing.begin(AppUpdateOperation.CHECK, source)
                try {
                    val update = if (source.isOwn) checkOwn(source, deviceId) else {
                        GitHubAppUpdate.load(source, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME,
                            Build.VERSION.SDK_INT, AppUpdateChannel.variant)
                            .takeIf { it.latestVersionCode > BuildConfig.VERSION_CODE }
                    }
                    recordSuccess(attempt)
                    return@synchronized update
                } catch (problem: AppUpdateUnavailableException) {
                    // 正常的业务限制不绕过，也不将线路标记为故障。
                    recordSuccess(attempt)
                    throw problem
                } catch (problem: IOException) {
                    recordFailure(attempt, problem)
                    failures += IOException("${source.label}：${problem.message}", problem)
                } finally {
                    scheduleRecovery()
                }
            }
            throw unavailable("所有更新来源暂不可用", failures)
        }
    }

    /** 每次换线都锁定同一个版本、渠道和哈希；下载与检查独立保存成功状态。 */
    fun <T> download(update: AppUpdateInfo, request: (AppUpdateInfo) -> T): T {
        awaitReady()
        val scope = "${update.latestVersionCode}:${update.variant}:${update.apkSha256.lowercase()}"
        val failures = mutableListOf<IOException>()
        for (source in routing.sources(AppUpdateOperation.DOWNLOAD, scope, update.source, force = true)) {
            // 后端提供的外部 CDN 不参与主备地址替换，同一个外部链接只尝试一次。
            if (source.isOwn && update.source.isOwn && source != update.source &&
                !AppServiceEndpoints.isManagedDownload(update.apkUrl)) continue
            val attempt = routing.begin(AppUpdateOperation.DOWNLOAD, source, scope)
            try {
                val candidate = if (source.isOwn) ownDownload(update, source) else githubDownload(update, source)
                val result = request(candidate)
                recordSuccess(attempt)
                return result
            } catch (problem: IOException) {
                recordFailure(attempt, problem)
                failures += IOException("${source.label}：${problem.message}", problem)
            } catch (problem: Exception) {
                // 存储和安装包身份错误不代表网络故障，不触发换线。
                routing.abandon(attempt)
                throw problem
            }
        }
        throw unavailable("所有安装包下载来源暂不可用", failures)
    }

    private fun checkOwn(source: AppUpdateSource, deviceId: String? = null): AppUpdateInfo? =
        AppUpdateChecker(endpoint = requireNotNull(source.endpoint), transport = ownTransport).check(
            BuildConfig.VERSION_CODE, deviceId, BuildConfig.VERSION_NAME,
            Build.VERSION.SDK_INT, AppUpdateChannel.variant,
        )?.copy(source = source)

    private fun ownDownload(update: AppUpdateInfo, source: AppUpdateSource): AppUpdateInfo {
        val endpoint = requireNotNull(source.endpoint)
        val url = when {
            AppServiceEndpoints.isManagedDownload(update.apkUrl) -> AppServiceEndpoints.urlAt(update.apkUrl, endpoint)
            !update.source.isOwn -> "$endpoint/api/v1/releases/${update.latestVersionCode}/apk?variant=${update.variant}"
            else -> update.apkUrl
        }
        return update.copy(apkUrl = url, source = source)
    }

    private fun githubDownload(update: AppUpdateInfo, source: AppUpdateSource): AppUpdateInfo {
        val tag = try {
            update.releaseTag.ifBlank { GitHubAppUpdate.tag(update.latestVersionName, update.latestVersionCode) }
        } catch (problem: IllegalArgumentException) {
            throw IOException("当前更新版本无法匹配 GitHub Release", problem)
        }
        val candidate = GitHubAppUpdate.load(source, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME,
            Build.VERSION.SDK_INT, update.variant, tag)
        GitHubAppUpdate.requireSameArtifact(update, candidate)
        return candidate.copy(apkUrl = GitHubAppUpdate.routeUrl(candidate.apkUrl, source))
    }

    private fun recordSuccess(attempt: AppUpdateRouting.Attempt) {
        val previous = routing.preferredSource(attempt.operation)
        if (routing.succeeded(attempt)) {
            val current = routing.preferredSource(attempt.operation)
            if (previous != current) RuntimeLog.add("${operationName(attempt.operation)}线路切换：${previous.label} → ${current.label}")
            RuntimeLog.add("${operationName(attempt.operation)}成功：${attempt.source.label}")
        }
    }

    private fun recordFailure(attempt: AppUpdateRouting.Attempt, problem: IOException) {
        if (routing.failed(attempt, problem.message ?: "网络请求失败")) {
            RuntimeLog.add("${operationName(attempt.operation)}失败：${attempt.source.label}，${problem.message}")
        }
    }

    private fun recoverySources(): List<AppUpdateSource> {
        val selected = routing.preferredSource(AppUpdateOperation.CHECK)
        return listOf(AppUpdateSource.PRIMARY, AppUpdateSource.BACKUP).filter { source ->
            source.ordinal < selected.ordinal || routing.hasFailure(AppUpdateOperation.CHECK, source)
        }
    }

    /** 下一次探测时间随每条自有线路的冷却状态一起保存，重启后继续执行。 */
    private fun scheduleRecovery() {
        val sources = recoverySources()
        synchronized(recoveryLock) {
            if (recovering) return
            if (sources.isEmpty()) {
                recoveryTask?.cancel(false)
                recoveryTask = null
                return
            }
            val now = System.currentTimeMillis()
            val next = sources.minOf { routing.retryAt(AppUpdateOperation.CHECK, it) }.coerceAtLeast(now + 1_000L)
            if (recoveryTask != null && recoveryAt <= next) return
            recoveryTask?.cancel(false)
            recoveryAt = next
            recoveryTask = scheduler.schedule({ probeOwnServices() }, next - now, TimeUnit.MILLISECONDS)
        }
    }

    private fun probeOwnServices() {
        synchronized(recoveryLock) {
            recoveryTask = null
            recovering = true
        }
        try {
            for (source in recoverySources()) {
                if (source !in recoverySources() || routing.retryAt(AppUpdateOperation.CHECK, source) > System.currentTimeMillis()) continue
                val attempt = routing.begin(AppUpdateOperation.CHECK, source)
                try {
                    if (!AppServiceConnection.isHealthy(requireNotNull(source.endpoint))) throw IOException("服务健康检查未通过")
                    // 不携带设备 ID、不发启动上报；只有真实更新接口通过才恢复更新线路。
                    checkOwn(source)
                    recordSuccess(attempt)
                    RuntimeLog.add("自有更新服务已恢复：${source.label}，后续请求优先使用可用的自有线路")
                } catch (problem: AppUpdateUnavailableException) {
                    recordSuccess(attempt)
                } catch (problem: IOException) {
                    recordFailure(attempt, problem)
                }
            }
        } finally {
            synchronized(recoveryLock) { recovering = false }
            scheduleRecovery()
        }
    }

    private fun persist(state: String) {
        val target = preferences ?: return
        val saved = runCatching { target.edit().putString(KEY_STATE, state).commit() }.getOrDefault(false)
        if (!saved) RuntimeLog.add("更新线路状态保存失败，当前进程继续使用内存状态")
    }

    private fun awaitReady() {
        kotlin.check(initialized) { "更新线路尚未初始化" }
        ready.await()
    }

    private fun operationName(operation: AppUpdateOperation) = if (operation == AppUpdateOperation.CHECK) "更新检查" else "更新下载"

    private fun unavailable(message: String, failures: List<IOException>): IOException =
        IOException("$message，请检查网络或稍后重试")
            .also { result -> failures.forEach { result.addSuppressed(it) } }
}
