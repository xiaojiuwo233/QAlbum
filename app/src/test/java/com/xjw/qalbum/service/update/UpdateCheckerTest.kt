package com.xjw.qalbum.service.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 检查更新：发布标签里的版本代码，跨几个版本时合并更新说明 */
class UpdateCheckerTest {
    @Test
    fun `发布标签是「版本代码-版本号」`() {
        assertEquals(29881114L to "0.4.1", UpdateChecker.parseTag("29881114-0.4.1"))
        assertEquals(29881114L to "0.4.1-beta", UpdateChecker.parseTag("v29881114-0.4.1-beta"))
        assertEquals(29881114L to "29881114", UpdateChecker.parseTag("29881114"))
        assertNull(UpdateChecker.parseTag("v0.4.1"))
        assertNull(UpdateChecker.parseTag(""))
    }

    @Test
    fun `几个版本的说明按小节合并，新版本在前`() {
        val newer = "## Bugfix\r\n- 修复 D\r\n- 修复 C\r\n\r\n## 说明\r\n- 需要重新扫描\r\n"
        val older = "更新前请备份\n\n## Feat\n- 新增 A\n\n## BugFix\n- 修复 C\n- 修复 B"
        assertEquals(
            "更新前请备份\n\n## Feat\n- 新增 A\n\n## Bugfix\n- 修复 D\n- 修复 C\n- 修复 B\n\n## 说明\n- 需要重新扫描",
            UpdateChecker.mergeNotes(listOf(newer, older)),
        )
        assertEquals(newer, UpdateChecker.mergeNotes(listOf(newer)))
    }
}
