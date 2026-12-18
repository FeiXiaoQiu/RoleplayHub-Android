package com.roleplayhub.app

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import org.json.JSONObject
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 原生 HTTP 通道：网页里的 fetch 会受浏览器跨域规则限制，
 * 不支持 CORS 的中转站会直接 "Failed to fetch"。这里用系统网络栈代发，绕开该限制。
 */
object HttpBridge {
    private val executor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tasks = ConcurrentHashMap<String, Task>()

    @Volatile
    private var webView: WebView? = null

    private class Task {
        val cancelled = AtomicBoolean(false)
        @Volatile
        var connection: HttpURLConnection? = null
    }

    fun attach(view: WebView) {
        webView = view
    }

    fun detach() {
        webView = null
        tasks.values.forEach { it.cancelled.set(true) }
        tasks.clear()
    }

    fun request(requestId: String, url: String, method: String, headersJson: String, body: String?) {
        val task = Task()
        tasks[requestId] = task
        val target = runCatching { URL(url) }.getOrNull()
        if (target == null || (target.protocol != "https" && target.protocol != "http")) {
            emitError(requestId, "地址无效，仅支持 http/https")
            tasks.remove(requestId)
            return
        }
        executor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (target.openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 120_000
                    useCaches = false
                }
                task.connection = connection
                if (headersJson.isNotEmpty()) {
                    val headers = JSONObject(headersJson)
                    for (key in headers.keys()) {
                        val value = headers.optString(key)
                        if (value.isNotEmpty()) connection.setRequestProperty(key, value)
                    }
                }
                if (!body.isNullOrEmpty()) {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                emitHead(requestId, status, describeHeaders(connection))
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                if (stream != null) {
                    InputStreamReader(stream, Charsets.UTF_8).use { reader ->
                        val buffer = CharArray(2048)
                        while (!task.cancelled.get()) {
                            val read = reader.read(buffer)
                            if (read <= 0) break
                            emitChunk(requestId, String(buffer, 0, read))
                        }
                    }
                }
                if (task.cancelled.get()) emitAbort(requestId) else emitEnd(requestId)
            } catch (error: Exception) {
                if (task.cancelled.get()) emitAbort(requestId)
                else emitError(requestId, error.message ?: error.javaClass.simpleName)
            } finally {
                connection?.disconnect()
                tasks.remove(requestId)
            }
        }
    }

    fun abort(requestId: String) {
        val task = tasks[requestId] ?: return
        task.cancelled.set(true)
        runCatching { task.connection?.disconnect() }
    }

    private fun describeHeaders(connection: HttpURLConnection): JSONObject {
        val headers = JSONObject()
        connection.headerFields.forEach { (name, values) ->
            if (!name.isNullOrEmpty()) headers.put(name.lowercase(), values.joinToString(","))
        }
        return headers
    }

    private fun emitHead(requestId: String, status: Int, headers: JSONObject) {
        evaluate("window.__rphubNativeHttp&&window.__rphubNativeHttp.head(${JSONObject.quote(requestId)},$status,${headers});")
    }

    private fun emitChunk(requestId: String, text: String) {
        evaluate("window.__rphubNativeHttp&&window.__rphubNativeHttp.chunk(${JSONObject.quote(requestId)},${JSONObject.quote(text)});")
    }

    private fun emitEnd(requestId: String) {
        evaluate("window.__rphubNativeHttp&&window.__rphubNativeHttp.end(${JSONObject.quote(requestId)});")
    }

    private fun emitAbort(requestId: String) {
        evaluate("window.__rphubNativeHttp&&window.__rphubNativeHttp.abort(${JSONObject.quote(requestId)});")
    }

    private fun emitError(requestId: String, message: String) {
        evaluate("window.__rphubNativeHttp&&window.__rphubNativeHttp.error(${JSONObject.quote(requestId)},${JSONObject.quote(message)});")
    }

    private fun evaluate(script: String) {
        val view = webView ?: return
        mainHandler.post {
            runCatching { view.evaluateJavascript(script, null) }
        }
    }
}
