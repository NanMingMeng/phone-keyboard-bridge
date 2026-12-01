package com.nanming.pkb

import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

/**
 * WebView JS 桥：把附件队列里的文件交给系统对应应用打开预览。
 *
 * 两条路径：
 *   1. 首选 [openPicked]：按文件名找回当初选择的 content:// URI，直接交给系统应用打开。
 *      不读文件内容、不转 base64，大文件（几十上百 MB）也能秒开。
 *   2. 回退 [openPreview]：拿不到原始 URI 时（例如页面自己构造的 File），
 *      才把内容以 base64 传过来落盘到 cacheDir/preview/ 再用 FileProvider 打开，
 *      并且限制体积，避免 OOM。
 */
class PreviewBridge(private val activity: MainActivity) {

    @JavascriptInterface
    fun openPicked(name: String, mime: String): Boolean {
        val uri = activity.findPickedUri(name) ?: return false
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime.ifEmpty { activity.contentResolver.getType(uri) ?: "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launch(intent)
    }

    @JavascriptInterface
    fun openPreview(name: String, mime: String, base64: String): Boolean {
        return try {
            val safeName = sanitizeFileName(name)
            val dir = File(activity.cacheDir, "preview").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val f = File(dir, safeName)
            val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
            FileOutputStream(f).use { out -> out.write(bytes) }
            val uri: Uri = FileProvider.getUriForFile(activity, "com.nanming.pkb.preview", f)
            launch(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime.ifEmpty { "application/octet-stream" })
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            false
        }
    }

    /** 供 JS 判断是否值得走 base64 回退：超过这个体积就不试了，直接提示用户 */
    @JavascriptInterface
    fun maxBase64Bytes(): Long = MAX_BASE64_BYTES

    private fun launch(intent: Intent): Boolean {
        activity.runOnUiThread {
            try {
                activity.startActivity(intent)
            } catch (e: Exception) {
                android.widget.Toast.makeText(
                    activity, "没有应用能打开这个文件", android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        return true
    }

    companion object {
        /** base64 回退路径的体积上限（8 MB 原文，转码后约 11 MB 字符串） */
        const val MAX_BASE64_BYTES = 8L * 1024 * 1024

        /**
         * 把任意文件名压成安全的落盘名：只保留字母、数字、点、下划线、连字符和汉字，
         * 其余（斜杠、空格、控制符、emoji 等）统一替换成下划线，避免路径穿越。
         */
        fun sanitizeFileName(name: String): String {
            // 先去掉首尾空白，再把"连续的"非法字符合并成一个下划线，
            // 避免出现 __ 这种多段下划线，也让纯空白名回落到 preview
            val cleaned = name.trim()
                .replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]+"), "_")
            return cleaned.ifEmpty { "preview" }
        }
    }
}
