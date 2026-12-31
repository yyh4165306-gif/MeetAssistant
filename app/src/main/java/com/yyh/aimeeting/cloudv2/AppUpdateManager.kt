package com.yyh.aimeeting.cloudv2

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.yyh.aimeeting.BuildConfig
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Downloads and installs a newer cloud APK; native code cannot be hot-swapped safely. */
class AppUpdateManager(context: Context) {

    private val appContext = context.applicationContext
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    fun hasInstallPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || appContext.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${appContext.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
    }

    suspend fun downloadApk(
        info: V2AppUpdateInfo,
        onProgress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val url = info.download_url.trim().ifBlank {
            "${BuildConfig.CLOUD_BASE_URL.trimEnd('/')}/upload/meeting.apk"
        }
        val dir = File(appContext.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, "meeting-${info.version_code}.apk")
        val temp = File(dir, "meeting-${info.version_code}.apk.part")
        temp.delete()
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("下载失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("下载响应为空")
            val total = body.contentLength().takeIf { it > 0 } ?: info.size_bytes
            var downloaded = 0L
            var lastPercent = -1
            body.byteStream().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val percent = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent / 100f)
                            }
                        }
                    }
                    output.flush()
                }
            }
            if (info.size_bytes > 0 && downloaded != info.size_bytes) {
                temp.delete()
                throw IOException("安装包大小不一致：期望 ${info.size_bytes}，实际 $downloaded")
            }
            val expectedSha = info.sha256.trim().lowercase()
            if (expectedSha.isNotEmpty()) {
                val actualSha = sha256(temp)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    temp.delete()
                    throw IOException("安装包校验失败（SHA-256 不匹配）")
                }
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.delete()
                throw IOException("无法保存安装包")
            }
            verifyApk(target, info)
            onProgress(1f)
            target
        }
    }

    private fun verifyApk(file: File, info: V2AppUpdateInfo) {
        @Suppress("DEPRECATION")
        val archive = appContext.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            ?: throw IOException("无法解析安装包")
        if (archive.packageName != appContext.packageName) {
            file.delete()
            throw IOException("安装包包名不匹配")
        }
        val archiveVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode
        } else {
            archive.versionCode.toLong()
        }
        if (info.version_code > 0 && archiveVersion != info.version_code.toLong()) {
            file.delete()
            throw IOException("安装包版本不匹配（期望 ${info.version_code}，实际 $archiveVersion）")
        }
    }

    fun installApk(file: File): Boolean {
        if (!hasInstallPermission()) {
            openInstallPermissionSettings()
            return false
        }
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(intent)
        return true
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
