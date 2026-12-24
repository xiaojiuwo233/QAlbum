package com.xjw.qalbum.ui.settings

import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.AccessMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设置首页的状态卡片与各项副标题 */
class SettingsSummaryTest {

    @Test
    fun `状态卡片按所选方式说下一步`() {
        assertEquals("正在检测…", accessHeadline(null))
        assertEquals("正在检测…", accessHeadline(AccessState(AccessMode.ROOT, checking = true)))
        assertEquals("未安装 Shizuku", accessHeadline(shizuku(ShizukuState.NotInstalled)))
        assertEquals("Shizuku 未运行", accessHeadline(shizuku(ShizukuState.NotRunning)))
        assertEquals("未授权", accessHeadline(shizuku(ShizukuState.PermissionDenied)))
        assertEquals("无法连接 Shizuku", accessHeadline(shizuku(ShizukuState.Granted).copy(granted = false)))
        assertEquals("未获得 Root 权限", accessHeadline(AccessState(AccessMode.ROOT, granted = false)))
        assertEquals("未找到图片目录", accessHeadline(AccessState(AccessMode.ROOT, granted = true, folderFound = false)))
        assertEquals("无权读取目录", accessHeadline(shizuku(ShizukuState.Granted).copy(granted = true, folderFound = true, folderReadable = false)))
        assertEquals("已授权", accessHeadline(shizuku(ShizukuState.Granted).copy(granted = true, folderFound = true, folderReadable = true)))
    }

    @Test
    fun `直接访问没有授权时不提 Shizuku`() {
        val direct = AccessState(AccessMode.DIRECT, granted = false, directIssue = DirectIssue.REFUSED)
        assertEquals("未授权", accessHeadline(direct))
        assertEquals("无权读取目录", accessHeadline(direct.copy(granted = true, folderFound = true, folderReadable = false)))
        assertEquals("已授权", accessHeadline(direct.copy(granted = true, folderFound = true, folderReadable = true)))
    }

    @Test
    fun `Root 模式不看 Shizuku 的状态`() {
        // Root 方式下不检测 Shizuku
        val root = AccessState(AccessMode.ROOT, granted = true, folderFound = true, folderReadable = true)
        assertEquals("已授权", accessHeadline(root))
        assertTrue(root.ready)
    }

    @Test
    fun `授权成功且路径存在仍需要目录读取权限`() {
        val access = shizuku(ShizukuState.Granted).copy(granted = true, folderFound = true)
        assertFalse(access.ready)
        assertFalse(access.copy(folderReadable = false).ready)
        assertTrue(access.copy(folderReadable = true).ready)
        assertFalse(access.copy(folderFound = false, folderReadable = true).ready)
    }

    @Test
    fun `图片目录的副标题`() {
        assertEquals("QQ 默认目录", scanSummary(SettingsRepository.DEFAULT_CHATPIC_PATH))
        assertEquals("chatpic", scanSummary("/storage/emulated/0/Android/data/com.tencent.tim/Tencent/Tim/chatpic"))
        assertEquals("chatpic", scanSummary("/sdcard/chatpic/"))
    }

    @Test
    fun `长路径只留最后三段`() {
        assertEquals("/sdcard/a/b", shortPath("/sdcard/a/b"))
        assertEquals(
            "…/Tencent/MobileQQ/chatpic",
            shortPath(SettingsRepository.DEFAULT_CHATPIC_PATH),
        )
    }

    @Test
    fun `清理的副标题`() {
        assertEquals("回收站保留 30 天 · 未开启定时清理", cleanupSummary(30, 0))
        assertEquals("回收站保留 7 天 · 每周清理 2 项", cleanupSummary(7, 2))
    }

    private fun shizuku(state: ShizukuState) = AccessState(AccessMode.SHIZUKU, shizuku = ShizukuStatus(state))
}
