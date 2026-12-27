package com.nanming.pkb

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 一台已配对的电脑：名字 + 访问地址 + 令牌 */
data class Computer(
    var id: String,
    var name: String,
    var url: String,
    var baseUrl: String,
    var token: String
)

class Prefs(context: Context) {

    private val sp = context.getSharedPreferences("pkb", Context.MODE_PRIVATE)

    var url: String
        get() = sp.getString("url", "") ?: ""
        set(value) = sp.edit().putString("url", value).apply()

    var baseUrl: String
        get() = sp.getString("base", "") ?: ""
        set(value) = sp.edit().putString("base", value).apply()

    var token: String
        get() = sp.getString("token", "") ?: ""
        set(value) = sp.edit().putString("token", value).apply()

    /** 上一次是否真正加载成功过；失败/从未成功时启动直接停在连接页，避免白屏。 */
    var lastOk: Boolean
        get() = sp.getBoolean("last_ok", false)
        set(value) = sp.edit().putBoolean("last_ok", value).apply()

    var deviceId: String
        get() {
            val existing = sp.getString("device_id", "") ?: ""
            if (existing.isNotEmpty()) return existing
            val created = "pkb-app-" + UUID.randomUUID().toString()
            sp.edit().putString("device_id", created).apply()
            return created
        }
        set(value) = sp.edit().putString("device_id", value).apply()

    var lastActivate: Int
        get() = sp.getInt("last_activate", 0)
        set(value) = sp.edit().putInt("last_activate", value).apply()

    /** 当前活动电脑的 id（对应已配对电脑列表中的一项） */
    var activeComputerId: String
        get() = sp.getString("active_computer", "") ?: ""
        set(value) = sp.edit().putString("active_computer", value).apply()

    /** 已配对的电脑列表（JSON 存在 SharedPreferences） */
    fun computers(): MutableList<Computer> {
        val out = mutableListOf<Computer>()
        val raw = sp.getString("computers", "") ?: ""
        if (raw.isEmpty()) return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                val url = o.optString("url")
                if (id.isEmpty() || url.isEmpty()) continue
                out.add(
                    Computer(
                        id = id,
                        name = o.optString("name").ifEmpty { "电脑" },
                        url = url,
                        baseUrl = o.optString("base"),
                        token = o.optString("token")
                    )
                )
            }
        } catch (e: Exception) {
            // 数据损坏就当没有，避免崩溃
        }
        return out
    }

    fun saveComputers(list: List<Computer>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(JSONObject().apply {
                put("id", c.id)
                put("name", c.name)
                put("url", c.url)
                put("base", c.baseUrl)
                put("token", c.token)
            })
        }
        sp.edit().putString("computers", arr.toString()).apply()
    }
}
