package com.xjw.qalbum.service.cleanup

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.ACCOUNT
import com.xjw.qalbum.CHATPIC
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.addOrigins
import com.xjw.qalbum.data.db.dao.RuleStats
import com.xjw.qalbum.data.db.entity.QqOriginEntity
import com.xjw.qalbum.data.db.entity.QqOriginFamilyEntity
import com.xjw.qalbum.data.db.entity.QqOriginPathEntity
import com.xjw.qalbum.data.paging.gridIndex
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.dayGroup
import com.xjw.qalbum.domain.model.dayKey
import com.xjw.qalbum.exec
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.int
import com.xjw.qalbum.md5
import com.xjw.qalbum.qq.QqCachePaths
import com.xjw.qalbum.qq.QqSentPreviewLinker
import com.xjw.qalbum.reconcileLinks
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.RuleScope
import com.xjw.qalbum.service.cleanup.rules.RuleSql
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 各条清理规则的 SQL 在真实表结构（含家族触发器）上命中哪些行、怎么算大小 */
@RunWith(AndroidJUnit4::class)
class CleanupRuleQueryTest {
    @get:Rule val database = TestDatabase()
    private val db get() = database.db
    private val now = 1_760_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private val mb = 1_048_576L
    private var families = 0
    private var origins = 0

    @Test
    fun thumbnailsOnlyMatchOldUnarchivedThumbs() = runBlocking {
        val (_, _, thumb, hd) = family()
        val old = insert(thumb, "chatthumb", "thumbnail_trash", 20_000, age = 40)
        val recent = insert(hd, "chatthumb", "thumbnail_trash", 30_000, age = 10)
        insert(family()[2], "chatthumb", "thumbnail_trash", 50_000, age = 40, archived = true)

        assertEquals(setOf(old), ids(CleanupRule.Thumbnails, 30))
        assertEquals(setOf(old, recent), ids(CleanupRule.Thumbnails, 0))
        assertEquals(RuleStats(1, 20_000), stats(CleanupRule.Thumbnails, 30))
    }

    @Test
    fun slimOriginalsNeedAPreviewAndSkipSmallAnimatedRecentAndArchived() = runBlocking {
        suspend fun pair(rawSize: Long, age: Int = 100, preview: Boolean = true, animated: Boolean = false, archived: Boolean = false): Long {
            val (img, raw) = family()
            if (preview) insert(img, "chatimg", "active", 200_000, age = age, archived = archived)
            return insert(raw, "chatraw", "active", rawSize, age = age, animated = animated,
                mime = if (animated) "image/gif" else "image/jpeg", archived = archived)
        }
        val hit = pair(2 * mb)
        pair(2 * mb, preview = false)
        pair(mb - 1)
        pair(2 * mb, animated = true)
        pair(2 * mb, age = 30)
        pair(2 * mb, archived = true)

        assertEquals(setOf(hit), ids(CleanupRule.SlimOriginals, 90))
        // 只删原图：大小按原图自身算，不是整组合计
        assertEquals(RuleStats(1, 2 * mb), stats(CleanupRule.SlimOriginals, 90))
    }

    @Test
    fun compressPicksUnprocessedJpegAndPngOriginalsAboveTheThreshold() = runBlocking {
        val large = insert(family()[1], "chatraw", "active", 2 * mb)
        insert(family()[1], "chatraw", "active", 2 * mb, optimized = 1)
        insert(family()[1], "chatraw", "active", 2 * mb, optimized = 2)
        val png = insert(family()[1], "chatraw", "active", 2 * mb, mime = "image/png")
        insert(family()[1], "chatraw", "active", 2 * mb, mime = "image/webp")
        insert(family()[0], "chatimg", "active", 2 * mb)
        val small = insert(family()[1], "chatraw", "active", 1_100_000)
        val tiny = insert(family()[1], "chatraw", "active", 400_000)

        assertEquals(setOf(large, png), ids(CleanupRule.CompressOriginals, 1536))
        assertEquals(setOf(large, png, small), ids(CleanupRule.CompressOriginals, 1024))
        assertEquals(setOf(large, png, small, tiny), ids(CleanupRule.CompressOriginals, 300))
    }

    @Test
    fun stickersCountEachPictureOnceAndSumAllItsVersions() = runBlocking {
        val sticker = insert(family()[0], "chatimg", "active", 50_000, width = 240, height = 240)
        val gif = insert(family()[0], "chatimg", "active", 3 * mb, width = 800, height = 600, animated = true, mime = "image/gif")
        insert(family()[0], "chatimg", "active", 50_000, width = 512, height = 400)
        insert(family()[0], "chatimg", "active", 300_000, width = 300, height = 300)
        insert(family()[0], "chatimg", "active", 50_000, width = 0, height = 0)
        insert(family()[0], "chatimg", "active", 50_000, width = 240, height = 240, archived = true)
        // 同一张图的预览图与原图：只算代表图（原图）一次，大小为两个版本合计
        val (img, raw) = family()
        insert(img, "chatimg", "active", 40_000, width = 200, height = 200)
        val rep = insert(raw, "chatraw", "active", 150_000, width = 400, height = 400)

        assertEquals(setOf(sticker, gif, rep), ids(CleanupRule.Stickers))
        assertEquals(RuleStats(3, 50_000 + 3 * mb + 190_000), stats(CleanupRule.Stickers))
    }

    @Test
    fun stickerFiltersSplitAnimatedFromStillOnes() = runBlocking {
        val still = insert(family()[0], "chatimg", "active", 50_000, width = 240, height = 240)
        val gif = insert(family()[0], "chatimg", "active", 3 * mb, width = 800, height = 600, animated = true, mime = "image/gif")
        // 聊天记录里是 GIF 的也算动图；标成表情的静态图算表情包
        val (img, raw) = family()
        insert(img, "chatimg", "active", 200_000, age = 100)
        val gifMessage = insert(raw, "chatraw", "active", 2 * mb, age = 100)
        origin(listOf(img, raw), 2, 100, picType = 2000)
        val (img2, raw2) = family()
        insert(img2, "chatimg", "active", 200_000, age = 100)
        val stickerMessage = insert(raw2, "chatraw", "active", 2 * mb, age = 100)
        origin(listOf(img2, raw2), 2, 100, picType = 1000, picSubType = 1)
        insert(family()[0], "chatimg", "active", 300_000, width = 800, height = 600)
        // 不属于任何家族的小图，消息里也有没记家族的
        val loose = insert("$CHATPIC/temp/x.png", "temp", "active", 50_000, width = 240, height = 240)
        db.qqSourceDao().reconcileLinks()

        assertEquals(setOf(still, gif, gifMessage, stickerMessage, loose), ids(CleanupRule.Stickers, 0))
        assertEquals(setOf(gif, gifMessage), ids(CleanupRule.Stickers, 1))
        assertEquals(setOf(still, stickerMessage, loose), ids(CleanupRule.Stickers, 2))
        assertEquals(RuleStats(2, 3 * mb + 2 * mb + 200_000), stats(CleanupRule.Stickers, 1))
    }

    @Test
    fun oldPicturesAndTimeRangesWorkOnWholePictures() = runBlocking {
        val (img, raw, thumb) = family()
        insert(img, "chatimg", "active", 300_000, age = 3 * 365)
        val oldRep = insert(raw, "chatraw", "active", 2 * mb, age = 3 * 365)
        insert(thumb, "chatthumb", "thumbnail_trash", 20_000, age = 3 * 365)
        val lastYear = insert(family()[0], "chatimg", "active", 100_000, age = 500)
        insert(family()[0], "chatimg", "active", 100_000, age = 300)

        assertEquals(setOf(oldRep), ids(CleanupRule.OldPictures, 2))
        assertEquals(setOf(oldRep, lastYear), ids(CleanupRule.OldPictures, 1))
        // 整张图：预览图被原图代表，大小含预览图与缩略图
        assertEquals(RuleStats(1, 2 * mb + 300_000 + 20_000), stats(CleanupRule.OldPictures, 2))

        val range = CleanupRule.TimeRange(now - 4 * 365 * day, now - 2 * 365 * day, "那段时间")
        assertEquals(setOf(oldRep), ids(range))
        val days = db.cleanupRuleDao().days(RuleSql.days(range.where(0, now), range.scope))
        assertEquals(dayKey(now - 3 * 365 * day), days.single().bucketKey)
        assertEquals(2 * mb + 320_000, days.single().bytes)
    }

    @Test
    fun timelineOrderAndDayRangeSelection() = runBlocking {
        val thumbs = (1..5).map { insert(family()[2], "chatthumb", "thumbnail_trash", 10_000L * it, age = 40 + it) }
        val part = CleanupRule.Thumbnails.where(30, now)
        // 时间线顺序：新的在前；一天一组
        val index = db.gridIndex(RuleSql.index(part, RuleScope.FILE, SourceSort.DATE_DESC), ::dayGroup)
        assertEquals(thumbs, index.ids.asList())
        assertEquals(listOf(thumbs[2]), index.idsIn(dayKey(now - 43 * day)))
        assertEquals((1..5).map { dayKey(now - (40 + it) * day) }, index.counts.keys.toList())
        assertEquals(thumbs.reversed(), db.gridIndex(RuleSql.index(part, RuleScope.FILE, SourceSort.DATE_ASC), ::dayGroup).ids.asList())
    }

    @Test
    fun groupOldNeedsEveryMessageToBeAnOldGroupMessage() = runBlocking {
        val (img, raw) = family()
        insert(img, "chatimg", "active", 200_000)
        val oldGroup = insert(raw, "chatraw", "active", 2 * mb)
        origin(listOf(img, raw), chatType = 2, daysAgo = 120)
        // 私聊里也发过、最近又有人在群里发、只在转发里、没有聊天来源、已归档：都不算
        val alsoPrivate = family()[0].let { path -> insert(path, "chatimg", "active", 200_000).also { origin(listOf(path), 2, 120); origin(listOf(path), 1, 200) } }
        val resent = family()[0].let { path -> insert(path, "chatimg", "active", 200_000).also { origin(listOf(path), 2, 120); origin(listOf(path), 2, 10) } }
        family()[0].let { path -> insert(path, "chatimg", "active", 200_000); origin(listOf(path), 3, 200) }
        insert(family()[0], "chatimg", "active", 200_000)
        family()[0].let { path -> insert(path, "chatimg", "active", 200_000, archived = true); origin(listOf(path), 2, 200) }
        db.qqSourceDao().reconcileLinks()

        assertEquals(setOf(oldGroup), ids(CleanupRule.GroupOld, 3))
        assertEquals(emptySet<Long>(), ids(CleanupRule.GroupOld, 6))
        // 整张图：预览图被原图代表，大小两个版本合计
        assertEquals(RuleStats(1, 2 * mb + 200_000), stats(CleanupRule.GroupOld, 3))
        assertFalse(alsoPrivate in ids(CleanupRule.GroupOld, 1))
        assertFalse(resent in ids(CleanupRule.GroupOld, 1))
    }

    @Test
    fun deletedChatsUseTheLastCompleteRead() = runBlocking {
        val read = now - 5 * day
        val live = family()[0].let { path -> insert(path, "chatimg", "active", 100_000, age = 30).also { origin(listOf(path), 2, 60, seenAt = read) } }
        val gone = family()[0].let { path -> insert(path, "chatimg", "active", 100_000, age = 30).also { origin(listOf(path), 2, 60, seenAt = read - 10 * day) } }
        val neverLinked = insert(family()[0], "chatimg", "active", 100_000, age = 30)
        // 读取之后才扫描到的、已归档的：不算
        insert(family()[0], "chatimg", "active", 100_000, age = 1)
        family()[0].let { path -> insert(path, "chatimg", "active", 100_000, age = 30, archived = true); origin(listOf(path), 2, 60, seenAt = 0) }
        db.qqSourceDao().reconcileLinks()

        // 还没完整读取过：什么都不算
        assertEquals(emptySet<Long>(), ids(CleanupRule.DeletedChats, 0))
        db.qqSourceDao().setCompleteReadAt(read)
        assertEquals(setOf(gone, neverLinked), ids(CleanupRule.DeletedChats, 0))
        assertEquals(setOf(gone), ids(CleanupRule.DeletedChats, 1))
        assertFalse(live in ids(CleanupRule.DeletedChats, 0))
    }

    @Test
    fun sentPreviewsAreListedAndNeverCountAsTheVisiblePreview() = runBlocking {
        // 自己发的图：原图 + 发图时另存的预览（按它自己内容的 MD5 命名，在另一个家族里）
        val (_, sentRaw) = family()
        val raw = insert(sentRaw, "chatraw", "active", 2 * mb, age = 100)
        val previewPath = family()[0]
        val preview = insert(previewPath, "chatimg", "active", 150_000, age = 100)
        db.exec("INSERT INTO qq_preview_checks(path, size, raw_path, checked_at) VALUES(?, 150000, ?, 1)", previewPath, sentRaw)
        QqSentPreviewLinker.mergeFamilies(db)
        // 收到的图：原图 + QQ 显示用的预览图
        val (img, receivedRaw) = family()
        val shown = insert(img, "chatimg", "active", 200_000, age = 100)
        val received = insert(receivedRaw, "chatraw", "active", 2 * mb, age = 100)

        assertEquals(setOf(preview), ids(CleanupRule.SentPreviews))
        assertEquals(RuleStats(1, 150_000), stats(CleanupRule.SentPreviews))
        // 发送图片缓存 QQ 不会再读：自己发的原图不能靠它「瘦身」
        assertEquals(setOf(received), ids(CleanupRule.SlimOriginals, 90))
        // 图库里并进原图那一家：原图代表整张图（2 个版本），预览隐藏
        assertEquals(2, db.int("SELECT variant_count FROM images WHERE id = $raw"))
        assertEquals(1, db.int("SELECT variant_hidden FROM images WHERE id = $preview"))
        assertFalse(shown in ids(CleanupRule.SentPreviews))
    }

    @Test
    fun gifMessagesJoinTheStickerRuleAndLeaveSlimOriginals() = runBlocking {
        // 看着像照片、但聊天记录里是 GIF 的图（比如单帧动图）
        val (img, raw) = family()
        insert(img, "chatimg", "active", 200_000, age = 100)
        val gif = insert(raw, "chatraw", "active", 2 * mb, age = 100)
        origin(listOf(img, raw), 2, 100, picType = 2000)
        val (img2, raw2) = family()
        insert(img2, "chatimg", "active", 200_000, age = 100)
        val photo = insert(raw2, "chatraw", "active", 2 * mb, age = 100)
        origin(listOf(img2, raw2), 2, 100, picType = 1000)
        db.qqSourceDao().reconcileLinks()

        val stickers = ids(CleanupRule.Stickers)
        assertTrue(gif in stickers)
        assertFalse(photo in stickers)
        assertEquals(setOf(photo), ids(CleanupRule.SlimOriginals, 90))
    }

    @Test
    fun chatRulesSeeMessagesLinkedByFamilyByAnotherMd5AndByRecordedPath() = runBlocking {
        // 看着像照片的图（不动、尺寸大）：只有聊天记录能说明它是动图、是不是只在群里出现过
        suspend fun photo(): Triple<String, String, Long> {
            val (img, raw) = family()
            insert(img, "chatimg", "active", 200_000, age = 100)
            return Triple(md5(families), raw, insert(raw, "chatraw", "active", 2 * mb, age = 100))
        }
        // 一条 100 天前的消息：[md5] 是它的主 MD5（按家族键关联），[other] 是它另记的 MD5，[path] 是它另记的路径
        suspend fun message(md5: String?, chatType: Int, picType: Int, other: String? = null, path: String? = null) {
            val id = "message-${++origins}"
            db.addOrigins(
                QqOriginEntity(
                    id, ACCOUNT, "conversation-$chatType", "", chatType, "sender", "", "", now - 100 * day, md5 ?: "none", now,
                    picType, 0, family = md5?.let(QqCachePaths::md5Family),
                ),
            )
            other?.let { db.qqSourceDao().insertFamilies(listOf(QqOriginFamilyEntity(QqCachePaths.md5Family(it)!!, id))) }
            path?.let { db.qqSourceDao().insertPaths(listOf(QqOriginPathEntity(it, id))) }
        }
        val elsewhere = md5(900)
        val (md5A, _, byFamily) = photo()
        message(md5A, chatType = 2, picType = 2000)
        val (md5B, _, byOtherMd5) = photo()
        message(elsewhere, chatType = 2, picType = 2000, other = md5B)
        val (_, rawC, byPath) = photo()
        message(null, chatType = 2, picType = 2000, path = rawC)
        val (md5D, _, plain) = photo()
        message(md5D, chatType = 2, picType = 1000)
        db.qqSourceDao().reconcileLinks()

        // 三种办法关联上的 GIF 消息都认：算动图，不算表情包，也不进原图瘦身
        assertEquals(setOf(byFamily, byOtherMd5, byPath), ids(CleanupRule.Stickers, 1))
        assertEquals(setOf(byFamily, byOtherMd5, byPath), ids(CleanupRule.Stickers, 0))
        assertEquals(emptySet<Long>(), ids(CleanupRule.Stickers, 2))
        assertEquals(setOf(plain), ids(CleanupRule.SlimOriginals, 90))
        // 都只在群里出现过
        assertEquals(setOf(byFamily, byOtherMd5, byPath, plain), ids(CleanupRule.GroupOld, 3))
        // 各自又在私聊里出现过（也分别按三种办法关联）：不再算群聊旧图
        message(md5A, chatType = 1, picType = 1000)
        message(elsewhere, chatType = 1, picType = 1000, other = md5B)
        message(null, chatType = 1, picType = 1000, path = rawC)
        db.qqSourceDao().reconcileLinks()
        assertEquals(setOf(plain), ids(CleanupRule.GroupOld, 3))
    }

    /**
     * 一条聊天来源（消息），按路径关联到 [paths]（不给家族键，免得与同编号的测试图对上）；
     * [daysAgo] 天前发的，[seenAt] 为最近一次读取时见到的时间
     */
    private suspend fun origin(paths: List<String>, chatType: Int, daysAgo: Int, seenAt: Long = now, picType: Int = 0, picSubType: Int = -1): String {
        val id = "origin-${++origins}"
        db.addOrigins(QqOriginEntity(id, ACCOUNT, "conversation-$chatType", "", chatType, "sender", "", "", now - daysAgo * day, md5(origins), seenAt, picType, picSubType))
        db.qqSourceDao().insertPaths(paths.map { QqOriginPathEntity(it, id) })
        return id
    }

    private suspend fun ids(rule: CleanupRule, option: Int = rule.defaultOption): Set<Long> =
        db.cleanupRuleDao().ids(RuleSql.ids(rule.where(option, now))).toSet()

    private suspend fun stats(rule: CleanupRule, option: Int = rule.defaultOption): RuleStats =
        db.cleanupRuleDao().stats(RuleSql.stats(rule.where(option, now), rule.scope))

    /** 一张新图的各版本路径：chatimg、chatraw、chatthumb、chatthumb _hd */
    private fun family(): List<String> = familyPaths(md5(++families))

    private suspend fun insert(
        path: String,
        sourceType: String,
        status: String,
        size: Long,
        age: Int = 1,
        width: Int = 1000,
        height: Int = 800,
        animated: Boolean = false,
        mime: String = "image/jpeg",
        archived: Boolean = false,
        optimized: Int = 0,
    ): Long = db.imageDao().insert(
        imageRow(path, sourceType, size, now - age * day, status, width, height, mime, animated, archived, optimized),
    )
}
