// SPDX-License-Identifier: GPL-3.0-only
package com.huluwa.nativeapp

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.widget.Toast
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.hongguotv.core.AppUpdateInfo
import com.hongguotv.core.GitHubAppUpdate
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 应用内 APK 下载、哈希校验和系统安装器拉起。 */
object AppUpdateInstaller {
    private val worker=Executors.newSingleThreadExecutor()
    private val http=OkHttpClient.Builder()
        .connectTimeout(3,TimeUnit.SECONDS)
        .readTimeout(20,TimeUnit.SECONDS)
        .callTimeout(10,TimeUnit.MINUTES)
        .build()

    /** 等待授权后安装的 APK；授权设置页返回后由 Activity onResume 续装。 */
    @Volatile
    private var pendingApk: File?=null

    fun download(
        activity: Activity,
        update: AppUpdateInfo,
        onProgress: (Int,Long,Long)->Unit,
        onDone: (File)->Unit,
        onError: (String)->Unit,
    ) {
        worker.execute {
            var partial: File?=null
            try {
                check(AppUpdateChannel.accepts(update)) { "更新包类型或最低系统与当前设备不匹配，已阻止下载" }
                // 小米等旧电视的外部应用目录可能不可写，更新包统一保存到无需存储权限的内部目录。
                // 系统安装器通过 FileProvider 和临时读取授权访问 APK，无需放宽目录权限。
                val directory=File(activity.filesDir,"updates")
                check(directory.isDirectory || directory.mkdirs()) {
                    "无法创建更新下载目录，请检查设备存储空间后重试"
                }
                check(directory.canWrite()) {
                    "更新下载目录不可写，请检查应用存储状态后重试"
                }
                val target=File(directory,"hongguotv-${update.latestVersionCode}-${update.variant}.apk")
                val temp=File(directory,"${target.nameWithoutExtension}.part.apk")
                partial=temp
                // 同版本已完整下载并校验过：授权回来重试、取消安装后重试都直接复用，不重下。
                if(target.exists() && verified(target,update)) {
                    verifyApkIdentity(activity,target,update)
                    activity.runOnUiThread { onProgress(100,target.length(),target.length()) }
                    activity.runOnUiThread { onDone(target) }
                    return@execute
                }
                AppUpdateConnection.download(update) { candidate ->
                    val client=if(candidate.source.isOwn) http else GitHubAppUpdate.http
                    val request=if(candidate.source.isOwn) Request.Builder().url(candidate.apkUrl).get().build()
                        else GitHubAppUpdate.request(candidate.apkUrl)
                    client.newCall(request).execute().use { response ->
                        if(!response.isSuccessful) throw IOException("下载失败：HTTP ${response.code}")
                        val body=response.body ?: throw IOException("下载内容为空")
                        val contentLength=body.contentLength()
                        if(contentLength>GitHubAppUpdate.MAX_APK_BYTES ||
                            candidate.apkSize>0 && contentLength>=0 && contentLength!=candidate.apkSize) {
                            throw IOException("APK 大小与更新信息不符")
                        }
                        val total=contentLength.takeIf { it>0 } ?: candidate.apkSize
                        check(!temp.exists() || temp.delete()) { "无法清理更新临时文件，请检查应用存储状态" }
                        // 换线后从头下载，避免把另一入口的响应拼接到未完成文件中。
                        activity.runOnUiThread { onProgress(0,0L,total) }
                        body.byteStream().use { input ->
                            val output=localFile { temp.outputStream() }
                            try {
                                val buffer=ByteArray(64*1024)
                                var received=0L
                                var lastPercent=-1
                                while(true) {
                                    val count=input.read(buffer)
                                    if(count<0) break
                                    if(received+count>GitHubAppUpdate.MAX_APK_BYTES ||
                                        candidate.apkSize>0 && received+count>candidate.apkSize) {
                                        throw IOException("APK 下载内容超过声明大小")
                                    }
                                    localFile { output.write(buffer,0,count) }
                                    received+=count
                                    val percent=if(total>0) (received*100/total).toInt().coerceIn(0,100) else 0
                                    if(percent!=lastPercent) { lastPercent=percent; activity.runOnUiThread { onProgress(percent,received,total) } }
                                }
                            } finally {
                                localFile { output.close() }
                            }
                        }
                        if(candidate.apkSize>0 && temp.length()!=candidate.apkSize) throw IOException("APK 大小校验失败")
                        if(candidate.apkSha256.isNotBlank()) {
                            val actual=localFile { sha256(temp) }
                            if(!actual.equals(candidate.apkSha256,ignoreCase=true)) throw IOException("APK 哈希校验失败")
                        }
                        verifyApkIdentity(activity,temp,candidate)
                        check(!target.exists() || target.delete()) { "无法替换已有 APK，请检查应用存储状态" }
                        if(!temp.renameTo(target)) error("无法保存 APK")
                    }
                }
                activity.runOnUiThread { onDone(target) }
            } catch (problem: Throwable) {
                partial?.delete()
                activity.runOnUiThread { onError(problem.message ?: "下载失败") }
            }
        }
    }

    /** 存储失败不代表服务故障，避免磁盘已满时误切线路和重复下载。 */
    private inline fun <T> localFile(action: () -> T): T = try {
        action()
    } catch (problem: IOException) {
        throw IllegalStateException("读写 APK 文件失败，请检查存储空间",problem)
    }

    /** 本地文件与服务器声明的大小、哈希一致才算可复用。 */
    private fun verified(file: File, update: AppUpdateInfo): Boolean {
        if(update.apkSize>0 && file.length()!=update.apkSize) return false
        if(!Regex("[0-9a-fA-F]{64}").matches(update.apkSha256)) return false
        return sha256(file).equals(update.apkSha256,ignoreCase=true)
    }

    /** 安装包必须属于本应用，且与当前版本使用同一组签名证书。 */
    @Suppress("DEPRECATION")
    private fun verifyApkIdentity(activity: Activity, file: File, update: AppUpdateInfo) {
        val manager=activity.packageManager
        // 部分小米电视的 Android 9 仅在指定旧标志时才会采集安装包证书。
        val flags=if(Build.VERSION.SDK_INT>=28) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else PackageManager.GET_SIGNATURES
        val candidate=manager.getPackageArchiveInfo(file.absolutePath,flags)
            ?: error("无法识别更新安装包，已阻止安装")
        val installed=manager.getPackageInfo(activity.packageName,flags)
        val code=if(Build.VERSION.SDK_INT>=28) candidate.longVersionCode else candidate.versionCode.toLong()
        check(candidate.packageName==activity.packageName && code==update.latestVersionCode &&
            candidate.versionName==update.latestVersionName && code>BuildConfig.VERSION_CODE) {
            "更新安装包的包名或版本不匹配，已阻止安装"
        }
        if(Build.VERSION.SDK_INT>=24 && update.minSdk>0) {
            check(candidate.applicationInfo?.minSdkVersion==update.minSdk) {
                "更新安装包的最低系统与更新信息不符，已阻止安装"
            }
        }
        val expected=signatures(installed)
        check(expected.isNotEmpty()) { "无法读取当前应用的签名证书，已阻止安装" }
        val actual=signatures(candidate)
        check(actual.isNotEmpty()) { "无法读取更新安装包的签名证书，已阻止安装" }
        check(actual==expected) {
            "更新安装包的签名与当前应用不同，已阻止安装"
        }
    }

    @Suppress("DEPRECATION")
    private fun signatures(info: PackageInfo): Set<String> {
        // 优先比较当前签名者，仅在系统未返回新版证书时回退到旧接口。
        val certificates=if(Build.VERSION.SDK_INT>=28) {
            info.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: info.signatures
        } else info.signatures
        return certificates.orEmpty().map { certificate ->
            MessageDigest.getInstance("SHA-256").digest(certificate.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun install(activity: Activity, file: File) {
        if(Build.VERSION.SDK_INT>=26 && !activity.packageManager.canRequestPackageInstalls()) {
            // 记下待安装文件：从授权设置页返回后由 resumePendingInstall() 自动续装，
            // 不让弹框一直停在「正在安装…」。
            pendingApk=file
            val intent=Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}"))
            toastOrFallback(activity,intent,"请先允许红果安装未知应用，返回后自动继续安装")
            return
        }
        launchInstaller(activity,file)
    }

    /**
     * 授权未知应用安装后回到本应用时续装。返回 true 表示已拉起系统安装器
     * （pending 已消费）；未授权、无 pending 或拉起失败返回 false，pending 保留。
     */
    fun resumePendingInstall(activity: Activity): Boolean {
        val file=pendingApk ?: return false
        if(Build.VERSION.SDK_INT>=26 && !activity.packageManager.canRequestPackageInstalls()) return false
        if(!file.exists()) { pendingApk=null; return false }
        pendingApk=null
        return runCatching { launchInstaller(activity,file) }.isSuccess
    }

    private fun launchInstaller(activity: Activity, file: File) {
        val uri=FileProvider.getUriForFile(activity,"${activity.packageName}.fileprovider",file)
        val intent=Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri,"application/vnd.android.package-archive")
            // 覆盖安装会结束当前 App 进程：安装器用独立任务栈，
            // 装完点「打开」才能拉起新进程，而不是退回桌面（参考葫芦娃 102ccef）。
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        toastOrFallback(activity,intent,"设备没有可用的系统安装器",uri,file)
    }

    /** 打开系统安装器；小米/部分电视可能只认旧安装 Intent，失败时再回退。 */
    private fun toastOrFallback(activity: Activity,intent: Intent,message: String,uri: Uri?=null,file: File?=null) {
        try {
            activity.startActivity(intent)
        } catch (_: Throwable) {
            if(uri!=null && file!=null) {
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                        data=uri
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                    return
                }
            }
            Toast.makeText(activity,message,Toast.LENGTH_LONG).show()
        }
    }

    private fun sha256(file: File): String {
        val digest=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer=ByteArray(64*1024)
            while(true) {
                val count=input.read(buffer)
                if(count<0) break
                digest.update(buffer,0,count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
