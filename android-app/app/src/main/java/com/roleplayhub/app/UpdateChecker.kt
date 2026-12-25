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
    private const val PREF_NAME = "rphub_update"
    private const val KEY_SOURCE = "last_source"
    private const val DIRECT = ""

    // 镜像优先，官方直连只作最后兜底；每次随机排序避免总压在一个源上
    private val MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://gh-proxy.org/",
        "https://ghfast.top/",
        "https://ghproxy.net/",
        "https://github.moeyy.xyz/"
    )

    data class Release(
        val version: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val versionCode: Int
    )

    /** 上次成功的镜像排最前，其余随机，官方直连放最后。 */
    private fun sourceOrder(context: Context): List<String> {
        val remembered = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SOURCE, "") ?: ""
        val mirrors = MIRRORS.shuffled()
        val ordered = if (remembered.isNotEmpty() && MIRRORS.contains(remembered)) {
            listOf(remembered) + mirrors.filter { it != remembered }
        } else {
            mirrors
        }
        return ordered + DIRECT
    }

    private fun rememberSource(context: Context, prefix: String) {
        if (prefix.isEmpty()) return
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_SOURCE, prefix).apply()
    }

    /** 读取最新 Release；按镜像顺序尝试，全部失败才走官方直连。 */
    fun latestRelease(context: Context): Release? {
        for (prefix in sourceOrder(context)) {
            val json = readJson(prefix + API_URL) ?: continue
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty()) continue
            val assets = json.optJSONArray("assets") ?: continue
            for (index in 0 until assets.length()) {
                val asset = assets.optJSONObject(index) ?: continue
                val name = asset.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val downloadUrl = asset.optString("browser_download_url")
                if (downloadUrl.isEmpty()) continue
                rememberSource(context, prefix)
                val body = json.optString("body")
                return Release(
                    version = tag.removePrefix("v"),
                    notes = body,
                    apkUrl = downloadUrl,
                    apkName = name,
                    // 发布说明里带有构建号（HTML 注释，页面不显示），用它判定是否有更新
                    versionCode = Regex("""versionCode\s*[:：]\s*(\d+)""")
                        .find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                )
            }
        }
        return null
    }

    /** 下载 APK 到缓存目录，逐段回报进度和当前使用的源。 */
    fun downloadApk(context: Context, release: Release, onProgress: (Int, String) -> Unit): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, release.apkName.ifEmpty { "update.apk" })
        val order = sourceOrder(context)
        val mirrors = order.filter { it.isNotEmpty() }
        // 前两个镜像限时试速度，直连随后兜底，剩下的镜像最后不限速重试
        val quick = mirrors.take(2) + listOf(DIRECT)
        val rest = mirrors.drop(2)
        var lastError: Exception? = null
        for (prefix in quick) {
            val isDirect = prefix == DIRECT
            try {
                download(prefix + release.apkUrl, target, { percent -> onProgress(percent, label(prefix)) },
                    slowLimitMs = if (isDirect) 0 else 2000)
                rememberSource(context, prefix)
                return target
            } catch (error: Exception) {
                lastError = error
                target.delete()
            }
        }
        for (prefix in rest) {
            try {
                download(prefix + release.apkUrl, target, { percent -> onProgress(percent, label(prefix)) })
                rememberSource(context, prefix)
                return target
            } catch (error: Exception) {
                lastError = error
                target.delete()
            }
        }
        throw lastError ?: Exception("下载地址不可用")
    }

    /** 用来在进度里展示当前下载源。 */
    private fun label(prefix: String): String {
        if (prefix.isEmpty()) return "GitHub 官方"
        return prefix.removePrefix("https://").removePrefix("http://").trimEnd('/')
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

    /**
     * 判断要不要提示更新。优先比构建号，同名版本重发、补丁版都能识别；
     * 旧发布没有构建号时退回版本名比较。
     */
    fun shouldUpdate(release: Release, currentVersion: String, currentCode: Long): Boolean {
        if (release.versionCode > 0) return release.versionCode.toLong() > currentCode
        return isNewer(release.version, currentVersion)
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
        // 阶段从小到大：rc < 正式版 < fix 补丁版
        val rc = Regex("""rc[.\-]?(\d+)""", RegexOption.IGNORE_CASE)
            .find(cleaned)?.groupValues?.get(1)?.toIntOrNull()
        if (rc != null) return numbers + listOf(0, rc)
        val fix = Regex("""-fix[.\-]?(\d*)""", RegexOption.IGNORE_CASE).find(cleaned)
        if (fix != null) {
            return numbers + listOf(2, fix.groupValues.getOrNull(1)?.toIntOrNull() ?: 0)
        }
        return numbers + listOf(1, 0)
    }

    private fun download(url: String, target: File, onProgress: (Int) -> Unit, slowLimitMs: Long = 0) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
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
            val startedAt = System.currentTimeMillis()
            connection.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (total > 0) onProgress(((written * 100) / total).toInt().coerceIn(0, 100))
                        // 前两秒还不到 150KB 就判定为慢源，换成下一个
                        if (slowLimitMs > 0 && total != written
                            && System.currentTimeMillis() - startedAt >= slowLimitMs
                            && written < 150 * 1024
                        ) {
                            throw Exception("该源速度过慢")
                        }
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
            connectTimeout = 8000
            readTimeout = 12000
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
