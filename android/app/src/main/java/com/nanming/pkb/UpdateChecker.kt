package com.nanming.pkb

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查 PKB 自身更新。
 *
 * 数据源：GitHub Releases API 的 latest。
 * 上游同时发布桌面版和 Android 版，release 的 tag 是桌面版版本号（如 v0.3.6），
 * Android 包在 assets 里，命名形如 PKB-android-1.0.7-resume.apk，
 * 所以版本比较要取 assets 文件名里的 Android 版本，而不是 tag。
 */
object UpdateChecker {

    private const val API_URL =
        "https://api.github.com/repos/NanMingMeng/phone-keyboard-bridge/releases/latest"

    private val APK_RE = Regex("""PKB-android-([0-9]+(?:\.[0-9]+)*)""")

    data class Result(
        val currentVersion: String,
        val latestVersion: String,
        val releaseTag: String,
        val hasUpdate: Boolean,
        val apkUrl: String,
        val pageUrl: String,
        val notes: String
    )

    fun currentVersion(ctx: Context): String {
        return try {
            val pm = ctx.packageManager
            pm.getPackageInfo(ctx.packageName, 0).versionName ?: "-"
        } catch (e: PackageManager.NameNotFoundException) {
            "-"
        }
    }

    /** 阻塞式检查，必须在后台线程调用。 */
    fun check(ctx: Context): Result {
        val current = currentVersion(ctx)

        val conn = URL(API_URL).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 8000
            conn.readTimeout = 12000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "PKB-Android")

            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("更新服务器返回 $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)

            val tag = json.optString("tag_name", "")
            val pageUrl = json.optString("html_url", "")
            val notes = json.optString("body", "")

            var latest = ""
            var apkUrl = ""
            val assets: JSONArray? = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    val m = APK_RE.find(name)
                    if (m != null) {
                        val v = m.groupValues[1]
                        if (compareVersion(v, latest) > 0) {
                            latest = v
                            apkUrl = a.optString("browser_download_url", "")
                        }
                    }
                }
            }

            if (latest.isEmpty()) {
                // 没有 Android 资产，退化用 tag 里的数字比较
                latest = tag.removePrefix("v")
            }

            return Result(
                currentVersion = current,
                latestVersion = latest,
                releaseTag = tag,
                hasUpdate = compareVersion(latest, current) > 0,
                apkUrl = apkUrl,
                pageUrl = pageUrl,
                notes = notes
            )
        } finally {
            conn.disconnect()
        }
    }

    /** 语义化版本比较：1.10 > 1.9，返回正数表示 a 更大。 */
    fun compareVersion(a: String, b: String): Int {
        val pa = a.split(".")
        val pb = b.split(".")
        val n = Math.max(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrNull(i)?.toIntOrNull() ?: 0
            val vb = pb.getOrNull(i)?.toIntOrNull() ?: 0
            if (va != vb) {
                return va - vb
            }
        }
        return 0
    }
}
