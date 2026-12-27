package com.nanming.pkb

import android.webkit.JavascriptInterface

/**
 * WebView JS 桥：给页面提供「已配对电脑」列表，并允许页面发起切换。
 * 页面状态条旁边会列出其它电脑名字，点一下切过去。
 */
class ComputerBridge(private val activity: MainActivity) {

    /** 全部已配对电脑：[{"id":"pc-xxxx","name":"刘金铭"}, ...] */
    @JavascriptInterface
    fun list(): String = activity.computersJsonForJs()

    /** 当前活动电脑的 id */
    @JavascriptInterface
    fun activeId(): String = activity.activeComputerIdForJs()

    /** 页面点了另一台电脑；返回是否发起切换 */
    @JavascriptInterface
    fun switchTo(id: String): Boolean = activity.switchComputerFromPage(id)
}
