package com.nanming.pkb

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * 系统分享入口 / 长按快捷方式入口。
 *
 * 解决的痛点：原来发图片、文件、文字，都必须先打开 PKB App 再在网页里操作。
 * 这里做成一个不显示界面的中转页，从任意 App 的「分享」菜单直接发到电脑。
 *
 * 支持四种来源：
 *   1. ACTION_SEND (text/plain)         任意 App 分享文字
 *   2. ACTION_SEND (图片类 MIME)        相册 / 文件管理器分享图片或文件
 *   3. ACTION_SEND_MULTIPLE             多选分享，逐个发送
 *   4. com.nanming.pkb.SEND_CLIPBOARD   长按图标「发送剪贴板」
 *
 * 协议对齐 PC 端 phone_keyboard/server.py：
 *   /send          JSON {text, mode, enter}，头 X-Token / X-Device-Id
 *   /send-image    裸字节 body，头 X-Filename / X-Mode / X-Token / X-Device-Id
 *   /send-file     同上（图片 30MB 内，其它文件 1GB 内）
 * 设备必须已在 PC 端授权（状态 APPROVED），否则服务端回 403。
 */
class ShareActivity : Activity() {

    companion object {
        const val ACTION_SEND_CLIPBOARD = "com.nanming.pkb.SEND_CLIPBOARD"

        private const val MAX_IMAGE_BYTES = 30L * 1024 * 1024
        private const val MAX_FILE_BYTES = 1024L * 1024 * 1024
        private const val COPY_BUF = 64 * 1024
    }

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = Prefs(this)
        if (prefs.baseUrl.isBlank() || prefs.token.isBlank()) {
            toast("还没连接电脑，请先打开 PKB 连一次")
            openMain()
            return
        }

        val data = intent
        worker.execute {
            var message = "已发送"
            try {
                message = dispatch(data, prefs)
            } catch (e: Exception) {
                message = "发送失败：" + (e.message ?: e.javaClass.simpleName)
            }
            val finalMessage = message
            handler.post {
                toast(finalMessage)
                finish()
            }
            worker.shutdown()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------- 分发 ----------

    private fun dispatch(data: Intent?, prefs: Prefs): String {
        if (data == null) {
            return "没有可发送的内容"
        }

        val action = data.action ?: ""

        if (action == ACTION_SEND_CLIPBOARD) {
            val text = readClipboard()
            if (text.isNullOrBlank()) {
                return "剪贴板是空的"
            }
            val okClip = sendText(prefs, text)
            return if (okClip) "剪贴板已发到电脑" else "发送失败（电脑没响应）"
        }

        if (action == Intent.ACTION_SEND) {
            val mime = data.type ?: ""
            val stream = firstStream(data)
            if (stream != null) {
                val isImage = mime.startsWith("image/")
                val ok = sendFile(prefs, stream, isImage)
                val label = stream.lastPathSegment ?: if (isImage) "图片" else "文件"
                if (!ok) {
                    return "发送失败（电脑没响应）"
                }
                return if (isImage) "图片已发到电脑" else "文件已发到电脑"
            }
            val raw = data.getCharSequenceExtra(Intent.EXTRA_TEXT)
            val text = if (raw != null) raw.toString() else data.getStringExtra(Intent.EXTRA_TEXT)
            if (text.isNullOrBlank()) {
                return "没有可发送的内容"
            }
            val okText = sendText(prefs, text)
            return if (okText) "文字已发到电脑" else "发送失败（电脑没响应）"
        }

        if (action == Intent.ACTION_SEND_MULTIPLE) {
            val list = streamList(data)
            if (list.isEmpty()) {
                return "没有可发送的文件"
            }
            val isImage = (data.type ?: "").startsWith("image/")
            var okCount = 0
            for (uri in list) {
                val okOne = sendFile(prefs, uri, isImage)
                val label = uri.lastPathSegment ?: if (isImage) "图片" else "文件"
                if (okOne) {
                    okCount++
                }
            }
            return "已发送 " + okCount + " / " + list.size + " 个"
        }

        return "不支持的分享类型：$action"
    }

    // ---------- 发送实现 ----------

    private fun sendText(prefs: Prefs, text: String): Boolean {
        val conn = URL(prefs.baseUrl.trimEnd('/') + "/send").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-Token", prefs.token)
            conn.setRequestProperty("X-Device-Id", prefs.deviceId)
            val body = JSONObject()
                .put("text", text)
                .put("mode", "paste")
                .put("enter", false)
                .toString()
            conn.outputStream.use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
            }
            return conn.responseCode in 200..299
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 上传文件。服务端按裸字节读 body，且要求 Content-Length > 0，
     * 所以拿不到尺寸时先落缓存再发（否则无法设置定长流）。
     */
    private fun sendFile(prefs: Prefs, uri: Uri, isImage: Boolean): Boolean {
        val name = queryName(uri, if (isImage) "image" else "file")
        var length = querySize(uri)
        var tempFile: File? = null

        if (length <= 0L) {
            val tmp = File.createTempFile("pkb_share_", null, cacheDir)
            val input = contentResolver.openInputStream(uri)
            if (input == null) {
                tmp.delete()
                return false
            }
            input.use { source ->
                tmp.outputStream().use { sink ->
                    source.copyTo(sink, COPY_BUF)
                }
            }
            tempFile = tmp
            length = tmp.length()
        }

        val maxBytes = if (isImage) MAX_IMAGE_BYTES else MAX_FILE_BYTES
        if (length > maxBytes) {
            tempFile?.delete()
            throw IllegalStateException("超过 " + (maxBytes / 1024 / 1024) + "MB 上限")
        }

        val path = if (isImage) "/send-image" else "/send-file"
        val conn = URL(prefs.baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 120000
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(length)
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("X-Token", prefs.token)
            conn.setRequestProperty("X-Device-Id", prefs.deviceId)
            conn.setRequestProperty("X-Filename", URLEncoder.encode(name, "UTF-8"))
            conn.setRequestProperty("X-Mode", "paste")

            val input = if (tempFile != null) {
                tempFile.inputStream()
            } else {
                contentResolver.openInputStream(uri)
            }
            if (input == null) {
                throw IllegalStateException("读不到文件")
            }
            input.use { source ->
                conn.outputStream.use { sink ->
                    source.copyTo(sink, COPY_BUF)
                }
            }
            return conn.responseCode in 200..299
        } finally {
            conn.disconnect()
            tempFile?.delete()
        }
    }

    // ---------- 取值辅助 ----------

    @Suppress("DEPRECATION")
    private fun firstStream(data: Intent): Uri? {
        if (Build.VERSION.SDK_INT >= 33) {
            return data.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        }
        return data.getParcelableExtra(Intent.EXTRA_STREAM)
    }

    @Suppress("DEPRECATION")
    private fun streamList(data: Intent): List<Uri> {
        val list: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33) {
            data.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            data.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
        }
        return list ?: ArrayList<Uri>()
    }

    private fun readClipboard(): String? {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip == null || clip.itemCount == 0) {
                return null
            }
            return clip.getItemAt(0).coerceToText(this)?.toString()
        } catch (e: Exception) {
            return null
        }
    }

    private fun queryName(uri: Uri, fallback: String): String {
        var found: String? = null
        try {
            val cursor = contentResolver.query(uri, null, null, null, null)
            if (cursor != null) {
                cursor.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) {
                        found = c.getString(idx)
                    }
                }
            }
        } catch (e: Exception) {
            found = null
        }
        val value = found
        if (!value.isNullOrBlank()) {
            return value
        }
        return uri.lastPathSegment ?: fallback
    }

    private fun querySize(uri: Uri): Long {
        var size = -1L
        try {
            val cursor = contentResolver.query(uri, null, null, null, null)
            if (cursor != null) {
                cursor.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) {
                        size = c.getLong(idx)
                    }
                }
            }
        } catch (e: Exception) {
            size = -1L
        }
        return size
    }

    // ---------- 收尾 ----------

    private fun toast(message: String) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
        }
    }

    private fun openMain() {
        try {
            startActivity(Intent(this, MainActivity::class.java))
        } catch (e: Exception) {
        }
        finish()
    }
}
