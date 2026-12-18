// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject

/** 自有服务优先；应急线路与参考项目保持一致。 */
enum class AppUpdateSource(val label: String, val endpoint: String? = null, val mirrorHost: String? = null) {
    PRIMARY("自有主入口", AppServiceEndpoints.PRIMARY),
    BACKUP("自有备用入口", AppServiceEndpoints.BACKUP),
    GITHUB("GitHub 直连"),
    GHFAST("ghfast.top", mirrorHost = "ghfast.top"),
    GH_PROXY("gh-proxy.org", mirrorHost = "gh-proxy.org");

    val isOwn: Boolean get() = endpoint != null

    companion object {
        fun fromName(name: String?): AppUpdateSource? = entries.firstOrNull { it.name == name }
    }
}

enum class AppUpdateOperation { CHECK, DOWNLOAD }

/** 仅记录已完成请求的结果，尝试换线本身不代表备用线路可用。 */
class AppUpdateRouting(
    saved: String? = null,
    private val legacyHint: AppUpdateSource = AppUpdateSource.PRIMARY,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onChanged: (String) -> Unit = {},
) {
    data class Attempt internal constructor(val key: String, val source: AppUpdateSource, val operation: AppUpdateOperation, val scope: String, val id: Long)
    private data class Health(
        val successAt: Long = 0,
        val failureAt: Long = 0,
        val failures: Int = 0,
        val retryAt: Long = 0,
        val error: String = "",
    )
    private data class Preferred(val source: AppUpdateSource, val at: Long)

    private val health = linkedMapOf<String, Health>()
    private val preferred = mutableMapOf<AppUpdateOperation, Preferred>()
    private val attempts = mutableMapOf<String, Long>()
    private var sequence = 0L
    private val retryMinutes = longArrayOf(1, 2, 4, 6, 8)

    init {
        runCatching {
            val root = JSONObject(saved ?: "{}")
            val now = clock()
            val records = root.optJSONObject("health") ?: JSONObject()
            val keys = records.keys()
            while (keys.hasNext() && health.size < MAX_RECORDS) {
                val key = keys.next()
                val item = records.optJSONObject(key) ?: continue
                val success = item.optLong("success_at")
                val failure = item.optLong("failure_at")
                if (!recent(maxOf(success, failure), now)) continue
                health[key] = Health(success, failure, item.optInt("failures").coerceIn(0, 100),
                    item.optLong("retry_at").coerceIn(0L, now + MAX_RETRY_MILLIS), item.optString("error").take(240))
            }
            val sources = root.optJSONObject("preferred") ?: JSONObject()
            AppUpdateOperation.entries.forEach { operation ->
                val item = sources.optJSONObject(operation.name) ?: return@forEach
                val source = AppUpdateSource.fromName(item.optString("source")) ?: return@forEach
                val at = item.optLong("at")
                if (recent(at, now)) preferred[operation] = Preferred(source, at)
            }
        }
    }

    /** 冷却中的自动请求被跳过；手动检查可逐条重试，但每条最多一次。 */
    @Synchronized
    fun sources(operation: AppUpdateOperation, scope: String = "", hint: AppUpdateSource = legacyHint,
                force: Boolean = false): List<AppUpdateSource> {
        val now = clock()
        val saved = preferred[operation]?.takeIf { recent(it.at, now) }
        val ownDownloadRecovered = operation == AppUpdateOperation.DOWNLOAD && hint.isOwn &&
            saved?.source?.isOwn != true && retryAt(operation, hint, scope) <= now &&
            !hasFailure(AppUpdateOperation.CHECK, hint)
        val first = if (ownDownloadRecovered) hint else saved?.source?.takeIf {
            val item = health[key(operation, it, scope)]
            item == null || item.failures == 0
        } ?: hint
        val remaining = if (first.isOwn) AppUpdateSource.entries.toList() else
            AppUpdateSource.entries.filter { !it.isOwn } + AppUpdateSource.entries.filter { it.isOwn }
        return (listOf(first) + remaining).distinct().filter {
            force || retryAt(operation, it, scope) <= now
        }
    }

    @Synchronized
    fun preferredSource(operation: AppUpdateOperation): AppUpdateSource =
        preferred[operation]?.takeIf { recent(it.at, clock()) }?.source ?: legacyHint

    @Synchronized
    fun begin(operation: AppUpdateOperation, source: AppUpdateSource, scope: String = ""): Attempt {
        val key = key(operation, source, scope)
        val id = ++sequence
        attempts[key] = id
        return Attempt(key, source, operation, scope, id)
    }

    @Synchronized
    fun succeeded(attempt: Attempt): Boolean {
        if (attempts[attempt.key] != attempt.id) return false
        attempts.remove(attempt.key)
        val now = clock()
        val previous = health[attempt.key] ?: Health()
        health[attempt.key] = previous.copy(successAt = now, failures = 0, retryAt = 0L)
        val current = preferred[attempt.operation]
        val currentHealth = current?.let { health[key(attempt.operation, it.source, attempt.scope)] }
        // 较晚返回的镜像或备用结果不能覆盖已经恢复的更高优先级线路。
        if (current == null || currentHealth == null || !recent(current.at, now) || current.source == attempt.source ||
            currentHealth?.failures?.let { it > 0 } == true || attempt.source.ordinal < current.source.ordinal) {
            preferred[attempt.operation] = Preferred(attempt.source, now)
        }
        save()
        return true
    }

    @Synchronized
    fun failed(attempt: Attempt, message: String): Boolean {
        if (attempts[attempt.key] != attempt.id) return false
        attempts.remove(attempt.key)
        val now = clock()
        val previous = health[attempt.key] ?: Health()
        val failures = (previous.failures + 1).coerceAtMost(100)
        val delay = retryMinutes[(failures - 1).coerceAtMost(retryMinutes.lastIndex)] * 60_000L
        health[attempt.key] = previous.copy(failureAt = now, failures = failures,
            retryAt = now + delay, error = message.take(240))
        save()
        return true
    }

    @Synchronized
    fun abandon(attempt: Attempt) {
        if (attempts[attempt.key] == attempt.id) attempts.remove(attempt.key)
    }

    @Synchronized
    fun retryAt(operation: AppUpdateOperation, source: AppUpdateSource, scope: String = ""): Long {
        val item = health[key(operation, source, scope)] ?: return 0L
        return if (recent(maxOf(item.successAt, item.failureAt), clock())) item.retryAt else 0L
    }

    @Synchronized
    fun hasFailure(operation: AppUpdateOperation, source: AppUpdateSource): Boolean {
        val item = health[key(operation, source)] ?: return false
        return item.failures > 0 && recent(item.failureAt, clock())
    }

    private fun key(operation: AppUpdateOperation, source: AppUpdateSource, scope: String = "") =
        "${operation.name}:${source.name}:$scope"

    private fun recent(at: Long, now: Long) = at > 0L && at <= now && now - at <= HEALTH_TTL_MILLIS

    private fun save() {
        val now = clock()
        val retained = health.entries.filter { recent(maxOf(it.value.successAt, it.value.failureAt), now) }
            .sortedByDescending { maxOf(it.value.successAt, it.value.failureAt) }.take(MAX_RECORDS)
        val records = JSONObject()
        retained.forEach { (key, item) ->
            records.put(key, JSONObject().put("success_at", item.successAt).put("failure_at", item.failureAt)
                .put("failures", item.failures).put("retry_at", item.retryAt).put("error", item.error))
        }
        health.keys.retainAll(retained.map { it.key }.toSet())
        val sources = JSONObject()
        preferred.forEach { (operation, item) ->
            sources.put(operation.name, JSONObject().put("source", item.source.name).put("at", item.at))
        }
        onChanged(JSONObject().put("health", records).put("preferred", sources).toString())
    }

    companion object {
        private const val HEALTH_TTL_MILLIS = 24 * 60 * 60 * 1000L
        private const val MAX_RETRY_MILLIS = 8 * 60 * 1000L
        private const val MAX_RECORDS = 64
    }
}
