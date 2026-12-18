package com.roleplayhub.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用自身更新：从仓库 Release 读取最新版本，网络受限时回退到镜像前缀。
 * 所有网络方法都是阻塞调用，必须在子线程执行。
 */
object UpdateChecker {
    const val OWNER = "FeiXiaoQiu"
    const val REPO = "RoleplayHub-Android"
    const val REPO_URL = "https://github.com/$OWNER/$REPO"

    private const val API_URL = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
    private const val USER_AGENT = "RoleplayHub-Android"

    // 直连不通时依次尝试的 GitHub 镜像前缀
    private val MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
        "https://ghfast.top/"
    )

    data class Release(
        val version: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String
    )

    /** 读取最新 Release；直连失败后按顺序尝试镜像。 */
    fun latestRelease(): Release? {
        for (url in listOf(API_URL) + MIRRORS.map { it + API_URL }) {
            val json = readJson(url) ?: continue
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty()) continue
            val assets = json.optJSONArray("assets") ?: continue
            for (index in 0 until assets.length()) {
                val asset = assets.optJSONObject(index) ?: continue
                val name = asset.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val downloadUrl = asset.optString("browser_download_url")
                if (downloadUrl.isEmpty()) continue
                return Release(
                    version = tag.removePrefix("v"),
                    notes = json.optString("body"),
                    apkUrl = downloadUrl,
                    apkName = name
                )
            }
        }
        return null
    }

    /** 下载 APK 到缓存目录，逐段回报进度。 */
    fun downloadApk(context: Context, release: Release, onProgress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, release.apkName.ifEmpty { "update.apk" })
        var lastError: Exception? = null
        for (url in listOf(release.apkUrl) + MIRRORS.map { it + release.apkUrl }) {
            try {
                download(url, target, onProgress)
                return target
            } catch (error: Exception) {
                lastError = error
                target.delete()
            }
        }
        throw lastError ?: Exception("下载地址不可用")
    }

    /** 安装已下载的 APK，调用方需在主线程。 */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** 系统是否允许安装未知来源应用。 */
    fun canInstall(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.O
        || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    /** 用版本号比较，rc 数字与正式版都能识别。 */
    fun isNewer(latest: String, current: String): Boolean {
        val remote = parseVersion(latest) ?: return false
        val local = parseVersion(current) ?: return false
        for (index in 0 until maxOf(remote.size, local.size)) {
            val left = remote.getOrElse(index) { 0 }
            val right = local.getOrElse(index) { 0 }
            if (left != right) return left > right
        }
        return false
    }

    private fun parseVersion(text: String): List<Int>? {
        val cleaned = text.trim().removePrefix("v").removePrefix("V")
        val core = Regex("""(\d+)\.(\d+)\.(\d+)""").find(cleaned) ?: return null
        val numbers = core.groupValues.drop(1).mapNotNull { it.toIntOrNull() }
        if (numbers.size != 3) return null
        val rc = Regex("""rc[.\-]?(\d+)""", RegexOption.IGNORE_CASE)
            .find(cleaned)?.groupValues?.get(1)?.toIntOrNull()
        // 没有 rc 的是正式版，排在所有 rc 之后
        return numbers + (rc ?: Int.MAX_VALUE)
    }

    private fun download(url: String, target: File, onProgress: (Int) -> Unit) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 60000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
            val status = connection.responseCode
            if (status !in 200..299) throw Exception("HTTP $status")
            val total = connection.contentLengthLong
            var written = 0L
            connection.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (total > 0) onProgress(((written * 100) / total).toInt().coerceIn(0, 100))
                    }
                }
            }
            if (target.length() <= 0L) throw Exception("下载内容为空")
        } finally {
            connection.disconnect()
        }
    }

    private fun readJson(url: String): JSONObject? = try {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 15000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                null
            } else {
                JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            }
        } finally {
            connection.disconnect()
        }
    } catch (error: Exception) {
        null
    }
}
