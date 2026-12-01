package com.nanming.pkb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** UpdateChecker.compareVersion 与落盘文件名的纯逻辑测试（不依赖 Android 运行时） */
class PureLogicTest {

    // ---------- 版本号比较 ----------

    @Test
    fun version_sameIsZero() {
        assertEquals(0, UpdateChecker.compareVersion("1.6.1", "1.6.1"))
    }

    @Test
    fun version_patchHigher() {
        assertTrue(UpdateChecker.compareVersion("1.6.2", "1.6.1") > 0)
        assertTrue(UpdateChecker.compareVersion("1.6.1", "1.6.2") < 0)
    }

    @Test
    fun version_minorBeatsPatch() {
        // 1.10.0 比 1.9.9 新（按数字比，不是按字符串）
        assertTrue(UpdateChecker.compareVersion("1.10.0", "1.9.9") > 0)
    }

    @Test
    fun version_majorWins() {
        assertTrue(UpdateChecker.compareVersion("2.0.0", "1.99.99") > 0)
    }

    @Test
    fun version_shorterIsLower() {
        // 1.6 视作 1.6.0
        assertEquals(0, UpdateChecker.compareVersion("1.6", "1.6.0"))
        assertTrue(UpdateChecker.compareVersion("1.6", "1.6.1") < 0)
    }

    @Test
    fun version_nonNumericTreatedAsZero() {
        // 远端 tag 可能带 v 前缀或非数字段，不应崩溃
        assertEquals(0, UpdateChecker.compareVersion("1.6.x", "1.6.0"))
        assertTrue(UpdateChecker.compareVersion("1.7.0", "1.6.x") > 0)
    }

    // ---------- 落盘文件名校验 ----------

    @Test
    fun fileName_keepsNormalName() {
        assertEquals("报告.pdf", PreviewBridge.sanitizeFileName("报告.pdf"))
        assertEquals("a_b-1.txt", PreviewBridge.sanitizeFileName("a_b-1.txt"))
    }

    @Test
    fun fileName_stripsPathTraversal() {
        assertEquals(".._.._etc_passwd", PreviewBridge.sanitizeFileName("../../etc/passwd"))
        assertEquals("C_Windows_win.ini", PreviewBridge.sanitizeFileName("C:\\Windows\\win.ini"))
    }

    @Test
    fun fileName_replacesSpacesAndEmoji() {
        assertEquals("my_file_.png", PreviewBridge.sanitizeFileName("my file 😀.png"))
    }

    @Test
    fun fileName_emptyFallsBack() {
        assertEquals("preview", PreviewBridge.sanitizeFileName(""))
        assertEquals("preview", PreviewBridge.sanitizeFileName("   "))
    }
}
