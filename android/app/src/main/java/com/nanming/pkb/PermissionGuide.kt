package com.nanming.pkb

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast

/**
 * 首次启动集中引导关键权限，替代散落在设置里的手动查找。
 *
 * 线性状态机（SharedPreferences "pkb" / perm_guide_step）：
 *   0 说明框 -> 1 通知 -> 2 悬浮窗 -> 3 ColorOS 后台弹出界面 -> 4 电池优化 -> 99 完成
 * 每一步「先推进步骤号、再执行动作」，每项最多尝试一次，拒绝也不会死循环。
 * 每次 step() 至多启动一个系统页；从设置返回时由 onResume 调 step() 继续。
 */
object PermissionGuide {

    private const val PREF_STEP = "perm_guide_step"
    private const val S_DIALOG = 0
    private const val S_NOTIF = 1
    private const val S_OVERLAY = 2
    private const val S_COLOROS = 3
    private const val S_BATTERY = 4
    private const val S_DONE = 99

    private fun prefs(c: Context) = c.getSharedPreferences("pkb", Context.MODE_PRIVATE)
    private fun stepOf(c: Context): Int = prefs(c).getInt(PREF_STEP, S_DIALOG)
    private fun setStep(c: Context, s: Int) = prefs(c).edit().putInt(PREF_STEP, s).apply()

    private fun hasNotifications(a: Activity): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun hasOverlay(a: Activity): Boolean = Settings.canDrawOverlays(a)

    private fun hasBattery(a: Activity): Boolean {
        val pm = a.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(a.packageName)
    }

    fun missing(a: Activity): List<String> {
        val out = mutableListOf<String>()
        if (!hasNotifications(a)) out.add("通知权限（电脑呼叫时弹提醒）")
        if (!hasOverlay(a)) out.add("「显示在其他应用上层」（呼叫时自动跳到打字页）")
        if (!hasBattery(a)) out.add("电池优化豁免（保持后台心跳不被杀）")
        return out
    }

    /** 首次启动入口；已引导过或用户跳过则不再弹框 */
    fun maybeGuide(a: Activity) {
        if (stepOf(a) != S_DIALOG) return
        val miss = missing(a)
        if (miss.isEmpty()) {
            setStep(a, S_DONE)
            return
        }
        AlertDialog.Builder(a)
            .setTitle("需要几个权限")
            .setMessage(
                "为了让电脑呼叫你时能正常弹出提醒、一键跳到打字页，PKB 需要：\n\n" +
                    miss.joinToString("\n") { "* $it" } +
                    "\n\nColorOS 还有个「后台弹出界面」开关（系统不给 App 自动检测），" +
                    "稍后也会带你到权限页，请一并打开。\n\n" +
                    "点「去授权」后逐项开启，返回本页会自动继续；也可以「以后再说」。"
            )
            .setPositiveButton("去授权") { _, _ -> setStep(a, S_NOTIF); step(a) }
            .setNegativeButton("以后再说") { _, _ -> setStep(a, S_DONE) }
            .setCancelable(false)
            .show()
    }

    /** 推进状态机：至多启动一个系统页面，然后返回等用户回来 */
    fun step(a: Activity) {
        while (true) {
            when (stepOf(a)) {
                S_NOTIF -> {
                    setStep(a, S_OVERLAY)
                    if (!hasNotifications(a) && Build.VERSION.SDK_INT >= 33) {
                        a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
                        return
                    }
                }
                S_OVERLAY -> {
                    setStep(a, S_COLOROS)
                    if (!hasOverlay(a)) {
                        try {
                            a.startActivity(Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${a.packageName}")))
                            return
                        } catch (_: Exception) { }
                    }
                }
                S_COLOROS -> {
                    setStep(a, S_BATTERY)
                    if (tryColorOsPage(a)) return
                }
                S_BATTERY -> {
                    setStep(a, S_DONE)
                    if (!hasBattery(a)) {
                        try {
                            a.startActivity(Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${a.packageName}")))
                            return
                        } catch (_: Exception) { }
                    }
                }
                else -> {
                    Toast.makeText(a, "权限已就绪，电脑呼叫时会正常提醒", Toast.LENGTH_SHORT).show()
                    return
                }
            }
        }
    }

    /** 从系统设置 / 权限对话框返回时调用 */
    fun onResume(a: Activity) {
        val s = stepOf(a)
        if (s >= S_NOTIF && s <= S_BATTERY) step(a)
    }

    /** ColorOS「后台弹出界面」：无标准 API，跳权限页让用户手动开 */
    private fun tryColorOsPage(a: Activity): Boolean {
        val candidates = listOf(
            Intent().setComponent(ComponentName(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.singlepage.PermissionSinglePageActivity"
            )).putExtra("packageName", a.packageName),
            Intent().setComponent(ComponentName(
                "com.oplus.safecenter",
                "com.oplus.safecenter.permission.singlepage.PermissionSinglePageActivity"
            )).putExtra("packageName", a.packageName)
        )
        for (i in candidates) {
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                a.startActivity(i)
                return true
            } catch (_: Exception) { }
        }
        return try {
            a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${a.packageName}")))
            true
        } catch (_: Exception) { false }
    }
}
