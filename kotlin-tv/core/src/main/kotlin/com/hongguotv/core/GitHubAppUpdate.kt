// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 固定仓库的公开 Release 清单；镜像不接收账号、Cookie 或设备标识。 */
object GitHubAppUpdate {
    const val REPOSITORY = "superhuluwa/hongguoTV"
    const val RELEASES = "https://github.com/$REPOSITORY/releases"
    const val MAX_APK_BYTES = 128L * 1024 * 1024
    private val allowedHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com",
        "ghfast.top", "gh-proxy.org")
    private val versionPattern = Regex("[0-9][0-9A-Za-z.+_-]{0,63}")
    private val checksumPattern = Regex("[0-9a-fA-F]{64}")

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val url = chain.request().url
            if (url.scheme != "https" || url.host !in allowedHosts) throw IOException("更新下载地址不受支持")
            chain.proceed(chain.request())
        }
        .build()

    fun tag(versionName: String, versionCode: Long): String {
        require(versionPattern.matches(versionName) && versionCode in 1..Int.MAX_VALUE.toLong()) { "更新版本信息无效" }
        return "build-v$versionName-$versionCode"
    }

    fun manifestUrl(tag: String? = null): String = if (tag == null) "$RELEASES/latest/download/update.json"
        else "$RELEASES/download/$tag/update.json"

    fun routeUrl(origin: String, source: AppUpdateSource): String {
        require(!source.isOwn) { "GitHub 更新不能使用自有服务线路" }
        val url = origin.toHttpUrl()
        require(url.scheme == "https" && url.host == "github.com" &&
            url.encodedPath.startsWith("/$REPOSITORY/releases/") && url.query == null && url.fragment == null) {
            "GitHub 更新地址不属于当前仓库"
        }
        return source.mirrorHost?.let { "https://$it/$origin" } ?: origin
    }

    fun request(url: String): Request = Request.Builder().url(url)
        .header("User-Agent", "HongguoTV-Updater").header("Cache-Control", "no-cache").get().build()

    fun load(source: AppUpdateSource, currentCode: Int, currentName: String, sdkInt: Int, variant: String,
             expectedTag: String? = null): AppUpdateInfo {
        val call = http.newCall(request(routeUrl(manifestUrl(expectedTag), source)))
        call.timeout().timeout(15, TimeUnit.SECONDS)
        val json = call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("更新清单请求失败：HTTP ${response.code}")
            val body = response.body ?: throw IOException("更新清单为空")
            body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 65_536) throw IOException("更新清单过大")
                    output.write(buffer, 0, count)
                }
                output.toString("UTF-8")
            }
        }
        return parse(json, currentCode, currentName, sdkInt, variant, expectedTag).copy(source = source)
    }

    fun parse(json: String, currentCode: Int, currentName: String, sdkInt: Int, variant: String,
              expectedTag: String? = null): AppUpdateInfo = try {
        val root = JSONObject(json)
        require(root.getInt("schema") == 1 && root.getString("packageName") == "com.huluwa.nativeapp")
        val versionName = root.getString("versionName")
        val versionCode = root.getLong("versionCode")
        val releaseTag = root.getString("tag")
        require(releaseTag == tag(versionName, versionCode) && (expectedTag == null || releaseTag == expectedTag))
        require(root.getString("sourceCommit").matches(Regex("[0-9a-f]{40}")))
        require(variant == AppUpdate.STANDARD || variant == AppUpdate.ANDROID5)
        val artifact = root.getJSONObject("variants").getJSONObject(variant)
        val minSdk = artifact.getInt("minSdk")
        require(if (variant == AppUpdate.ANDROID5) minSdk in 21..22 else minSdk >= 24)
        require(minSdk <= sdkInt) { "更新包不支持当前安卓系统" }
        val name = artifact.getString("name")
        val expectedName = "hongguotv-kotlin-$versionName${if (variant == AppUpdate.ANDROID5) "-android5" else ""}.apk"
        require(name == expectedName)
        val size = artifact.getLong("size")
        val checksum = artifact.getString("sha256")
        require(size in 1..MAX_APK_BYTES && checksumPattern.matches(checksum))
        AppUpdateInfo(currentName, currentCode.toLong(), versionName, versionCode,
            "$RELEASES/download/$releaseTag/$name", size, checksum.lowercase(), root.optString("notes").take(12_000),
            variant, minSdk, AppUpdateSource.GITHUB, releaseTag)
    } catch (problem: Exception) {
        throw IOException("GitHub 更新清单不匹配或缺少当前渠道的安装包", problem)
    }

    /** 换来源时只接受同一个构建产物，不悄悄切换版本或安装包渠道。 */
    fun requireSameArtifact(expected: AppUpdateInfo, actual: AppUpdateInfo) {
        if (!checksumPattern.matches(expected.apkSha256) || expected.apkSize <= 0L ||
            expected.latestVersionCode != actual.latestVersionCode || expected.latestVersionName != actual.latestVersionName ||
            expected.variant != actual.variant || expected.minSdk != actual.minSdk || expected.apkSize != actual.apkSize ||
            !expected.apkSha256.equals(actual.apkSha256, ignoreCase = true)) {
            throw IOException("GitHub 安装包与当前更新目标不一致，已阻止跨来源下载")
        }
    }
}
