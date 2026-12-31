package com.xjw.qalbum.service.cleanup.rules

import java.time.Instant
import java.time.ZoneId

enum class RuleScope {
    /** 整张图：同一张 QQ 图片的各个版本一起，只算一次 */
    PICTURE,

    /** 只处理命中的文件 */
    FILE,
}

enum class RuleAction { TRASH, COMPRESS }

/** 规则的一个可选参数（天数、年数或大小） */
data class RuleOption(val value: Int, val label: String, val subtitle: String)

/** 作用在别名为 `i` 的 images 上的条件与参数 */
data class SqlPart(val sql: String, val args: List<Any> = emptyList())

/** 清理规则：一条 SQL 条件、处理范围与一个可调参数。只用扫描得到的文件信息，按聊天的几条要先读取聊天来源。都不含归档的图 */
sealed class CleanupRule(val id: String) {
    abstract val title: String

    /** 预览页顶部的说明 */
    abstract val description: String
    abstract val scope: RuleScope
    open val action: RuleAction = RuleAction.TRASH
    open val options: List<RuleOption> = emptyList()
    open val defaultOption: Int = 0

    /** 选中的图能不能直接压缩 */
    open val compressible: Boolean = false

    /** 按聊天记录里的消息判断，来源过期时会选错 */
    open val usesMessages: Boolean = false

    /** 确认框里说明会处理哪些文件 */
    open val trashNote: String
        get() = if (scope == RuleScope.PICTURE) "原图、预览图、缩略图一起移入回收站。" else "仅处理所选文件。"

    /** [option] 是 [options] 里的 value；[now] 是打开页面的时间，翻页期间不变 */
    abstract fun where(option: Int, now: Long): SqlPart

    fun option(value: Int): RuleOption? = options.firstOrNull { it.value == value }

    /** 列表上的副标题，如「30 天前」 */
    open fun subtitle(option: Int): String = option(option)?.subtitle.orEmpty()

    /** QQ 缩略图：只删缩略图 */
    data object Thumbnails : CleanupRule("thumbs") {
        override val title = "QQ 缩略图"
        override val description = "聊天中优先显示的小图。删除后 QQ 改用本机的预览图或原图，" +
            "均不存在时重新下载，已过期的无法再查看。"
        override val scope = RuleScope.FILE
        override val trashNote = "仅删除缩略图，保留预览图和原图。"
        override val options = days(7, 30, 90, 180) + RuleOption(0, "全部", "全部")
        override val defaultOption = 30
        override fun where(option: Int, now: Long) = olderThan(
            "i.source_type = 'chatthumb' AND i.status = 'thumbnail_trash' AND i.is_protected = 0", option, now,
        )
    }

    /** 原图瘦身：有预览图的只删原图。`+` 让预览图按家族查，否则每张原图都要翻遍全部预览图 */
    data object SlimOriginals : CleanupRule("slim") {
        override val title = "原图瘦身"
        override val description = "删除 1 MB 以上的原图，保留预览图，查看时清晰度会降低。" +
            "QQ 查看大图时可能重新下载原图。"
        override val scope = RuleScope.FILE
        override val compressible = true
        override val trashNote = "仅删除原图，保留预览图和缩略图。"
        override val options = days(30, 90, 180, 365)
        override val defaultOption = 90
        override fun where(option: Int, now: Long) = olderThan(
            """i.source_type = 'chatraw' AND i.status = 'active' AND i.is_protected = 0
                AND i.is_animated = 0 AND i.mime <> 'image/gif' AND i.size >= $SLIM_MIN_BYTES
                AND EXISTS (SELECT 1 FROM images p WHERE p.variant_group = i.variant_group
                    AND +p.source_type = 'chatimg' AND +p.status = 'active' AND NOT ${sentPreview("p")})
                AND NOT ${hasMessage("i", STICKER, each = true)}""",
            option, now,
        )
    }

    /** 原图压缩：较大的 JPEG 与 PNG 原图重新压缩，原地替换 */
    data object CompressOriginals : CleanupRule("compress") {
        override val title = "原图压缩"
        override val description = "重新压缩 JPEG、PNG 原图，通常可节省一半以上空间，QQ 正常显示。" +
            "PNG 将转为 JPEG，透明图片除外。原图可暂存于回收站，到期前可还原。"
        override val scope = RuleScope.FILE
        override val action = RuleAction.COMPRESS
        override val compressible = true
        override val trashNote = "将直接删除原图，不进行压缩，保留预览图和缩略图。"
        override val options = listOf(
            RuleOption(300, "300 KB 以上", "300 KB 以上"),
            RuleOption(500, "500 KB 以上", "500 KB 以上"),
            RuleOption(1024, "1 MB 以上", "1 MB 以上"),
            RuleOption(1536, "1.5 MB 以上", "1.5 MB 以上"),
            RuleOption(3072, "3 MB 以上", "3 MB 以上"),
        )
        override val defaultOption = 1536
        override fun where(option: Int, now: Long) = SqlPart(
            """i.source_type = 'chatraw' AND i.status = 'active' AND i.is_protected = 0
                AND i.mime IN ('image/jpeg', 'image/png') AND i.is_animated = 0 AND i.optimized = 0 AND i.size >= ?""",
            listOf(option.coerceAtLeast(1) * 1024L),
        )
    }

    /** 动图和表情包，可以只看其中一种 */
    data object Stickers : CleanupRule("stickers") {
        override val title = "动图和表情包"
        override val description = "动图，以及边长 512 以内、接近正方形、小于 200 KB 的小图。" +
            "小图按尺寸判断，可能包含头像等图片，删除前请检查。"
        override val scope = RuleScope.PICTURE
        override val options = listOf(
            RuleOption(ALL, "全部", ""),
            RuleOption(ANIMATED_ONLY, "动图", "动图"),
            RuleOption(STILL_ONLY, "表情包", "表情包"),
        )
        override val defaultOption = ALL
        override fun where(option: Int, now: Long) = SqlPart(
            "$PICTURE AND " + when (option) {
                ANIMATED_ONLY -> ANIMATED
                STILL_ONLY -> "NOT $ANIMATED AND ($SMALL_SQUARE OR ${hasMessage("i", STICKER)})"
                // 查消息最慢，放在最后
                else -> "(i.is_animated = 1 OR $SMALL_SQUARE OR ${hasMessage("i", STICKER)})"
            },
        )

        private const val ALL = 0
        private const val ANIMATED_ONLY = 1
        private const val STILL_ONLY = 2
    }

    /** 旧图片：N 年前的整张图 */
    data object OldPictures : CleanupRule("old") {
        override val title = "旧图片"
        override val description = "删除原图、预览图和缩略图，包含私聊图片。需要保留的请先归档。"
        override val scope = RuleScope.PICTURE
        override val compressible = true
        override val options = listOf(
            RuleOption(1, "1 年前", "1 年前"),
            RuleOption(2, "2 年前", "2 年前"),
            RuleOption(3, "3 年前", "3 年前"),
        )
        override val defaultOption = 2
        override fun where(option: Int, now: Long): SqlPart {
            val years = option.coerceAtLeast(1).toLong()
            val zone = ZoneId.systemDefault()
            val cutoff = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                .minusYears(years).atStartOfDay(zone).toInstant().toEpochMilli()
            return SqlPart("$PICTURE AND i.mtime < ?", listOf(cutoff))
        }
    }

    /** 群聊旧图：每条消息都在群聊里且早于 N 个月的整张图；私聊或转发里也有的、最近又发过的都不算 */
    data object GroupOld : CleanupRule("group_old") {
        override val title = "群聊旧图"
        override val description = "仅在群聊中出现、且最近一次发送早于所选时间的图片，删除原图、预览图和缩略图。" +
            "不含私聊或转发中出现过的图片。"
        override val scope = RuleScope.PICTURE
        override val usesMessages = true
        override val compressible = true
        override val options = listOf(1, 3, 6, 12).map { RuleOption(it, monthsLabel(it), monthsLabel(it)) }
        override val defaultOption = 3
        override fun where(option: Int, now: Long): SqlPart {
            val cutoff = monthsBefore(now, option.coerceAtLeast(1))
            return SqlPart(
                """$PICTURE AND $LINKED
                    AND NOT ${hasMessage("i", "(o.chat_type <> 2 OR o.message_time >= ?)")}""",
                // 条件出现几次，参数就重复几次
                List(MESSAGE_LOOKUPS) { cutoff },
            )
        }
    }

    /**
     * 聊天记录已删除：最近一次完整读取时已找不到消息的整张图，只算读取前扫描到的。
     * 参数 0 为全部，1 为只算以前关联过消息的
     */
    data object DeletedChats : CleanupRule("deleted_chats") {
        override val title = "聊天记录已删除"
        override val description = "聊天记录已删除、缓存仍在的图片，删除原图、预览图和缩略图。" +
            "以最近一次完整读取为准，频道等未读取的聊天图片也会列入。"
        override val scope = RuleScope.PICTURE
        override val usesMessages = true
        override val options = listOf(
            RuleOption(0, "全部", "全部"),
            RuleOption(1, "读取后删除", "读取后删除"),
        )
        override val defaultOption = 0
        override fun where(option: Int, now: Long): SqlPart {
            val linked = if (option == 1) " AND $LINKED" else ""
            return SqlPart(
                """$PICTURE AND i.first_seen < $COMPLETE_READ$linked
                    AND NOT ${hasMessage("i", "o.seen_at >= $COMPLETE_READ", each = true)}""",
            )
        }
    }

    /** 发送图片缓存：自己发图时 QQ 另存的预览，之后不会再读（见 QqSentPreviewLinker） */
    data object SentPreviews : CleanupRule("sent_previews") {
        override val title = "发送图片缓存"
        override val description = "发送图片时 QQ 另存的预览，之后不再使用，删除不影响聊天中的图片。"
        override val scope = RuleScope.FILE
        override val trashNote = "仅删除该缓存，保留原图和缩略图。"
        override fun where(option: Int, now: Long) = SqlPart(
            "i.source_type = 'chatimg' AND i.status = 'active' AND i.is_protected = 0 AND ${sentPreview("i")}",
        )
    }

    /** 按时间清理选中的一段：[from, until) */
    data class TimeRange(val from: Long, val until: Long, val label: String) : CleanupRule("range:$from:$until:$label") {
        override val title get() = label
        override val description = "删除该时间段内图片的原图、预览图和缩略图。需要保留的请先归档。"
        override val scope = RuleScope.PICTURE
        override val compressible = true
        override fun where(option: Int, now: Long) = SqlPart("$PICTURE AND i.mtime >= ? AND i.mtime < ?", listOf(from, until))
    }

    companion object {
        /** 图库里看得到、没有归档的图。`+` 避开翻页的索引，否则要按时间顺序逐张查表 */
        const val PICTURE = "i.status = 'active' AND i.source_type <> 'chatthumb' AND +i.variant_hidden = 0 AND i.is_protected = 0"
        private const val SLIM_MIN_BYTES = 1_048_576L
        private const val DAY_MS = 24L * 60 * 60 * 1000

        /** 清理页列出的规则。必须延迟创建：先用到某条规则时，父类初始化会早于这个对象，列表里就成了 null */
        val listed: List<CleanupRule> by lazy { listOf(Thumbnails, SlimOriginals, CompressOriginals, Stickers, OldPictures) }

        /** 按聊天的规则，清理页单独一组 */
        val chat: List<CleanupRule> by lazy { listOf(SentPreviews, GroupOld, DeletedChats) }

        /** [row] 是核对过的发送图片缓存 */
        fun sentPreview(row: String) = """EXISTS (SELECT 1 FROM qq_preview_checks k
            WHERE k.path = $row.path AND k.size = $row.size AND k.raw_path IS NOT NULL)"""

        /** 在聊天记录里出现过 */
        private const val LINKED = "EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = i.id)"

        /** 最近一次完整读取的时间，没有为 0 */
        private const val COMPLETE_READ = "(SELECT complete_read_at FROM qq_source_cache WHERE id = 1)"

        /**
         * [row] 在聊天记录里有满足 [condition] 的消息。条件作用在别名为 o 的 qq_origins 上。
         * 默认先把满足条件的家族取成集合，适合查全部图片，只能用家族索引里的列；[each] 时逐张查，适合只剩少数图片的规则。
         * 两处 IS NOT NULL 不能省：集合里有 NULL 时取反会漏掉不属于任何家族的图
         */
        private fun hasMessage(row: String, condition: String, each: Boolean = false): String {
            val main = if (each) "EXISTS (SELECT 1 FROM qq_origins o WHERE o.family = $row.variant_group AND $condition)"
            else "($row.variant_group IS NOT NULL AND $row.variant_group IN (SELECT o.family FROM qq_origins o WHERE o.family IS NOT NULL AND $condition))"
            return """($main
            OR EXISTS (SELECT 1 FROM qq_origin_families f CROSS JOIN qq_origins o ON o.id = f.origin_id
                WHERE f.family = $row.variant_group AND $condition)
            OR COALESCE($row.variant_group, -$row.id) IN (SELECT COALESCE(m.variant_group, -m.id) FROM qq_origin_paths p
                CROSS JOIN images m ON m.path = p.path CROSS JOIN qq_origins o ON o.id = p.origin_id WHERE $condition))"""
        }

        /** [hasMessage] 里条件出现的次数 */
        private const val MESSAGE_LOOKUPS = 3

        /** 动图：文件本身是动图，或聊天记录里是 GIF */
        private val ANIMATED = "(i.is_animated = 1 OR ${hasMessage("i", "o.pic_type = 2000")})"

        /** 边长 512 以内、接近正方形、小于 200 KB，多是表情包 */
        private const val SMALL_SQUARE = """(i.width > 0 AND i.height > 0 AND MAX(i.width, i.height) <= 512
            AND MIN(i.width, i.height) * 5 >= MAX(i.width, i.height) * 4 AND i.size <= 204800)"""

        /** GIF 或表情的消息，类型见 QqOriginEntity */
        private const val STICKER = "(o.pic_type = 2000 OR o.pic_sub_type IN (1, 2, 3, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15))"

        fun byId(id: String): CleanupRule? = (listed + chat).firstOrNull { it.id == id } ?: id.takeIf { it.startsWith("range:") }?.let {
            val parts = it.split(':')
            val from = parts.getOrNull(1)?.toLongOrNull() ?: return null
            val until = parts.getOrNull(2)?.toLongOrNull() ?: return null
            TimeRange(from, until, parts.drop(3).joinToString(":").ifBlank { "所选时间" })
        }

        private fun days(vararg values: Int) = values.map { RuleOption(it, "$it 天前", "$it 天前") }

        private fun monthsLabel(months: Int) = when (months) {
            6 -> "半年前"
            12 -> "1 年前"
            else -> "$months 个月前"
        }

        private fun olderThan(base: String, days: Int, now: Long): SqlPart =
            if (days <= 0) SqlPart(base) else SqlPart("$base AND i.mtime < ?", listOf(now - days * DAY_MS))

        /** 今天零点。截止时间在一天内不变，统计才能按条件缓存 */
        fun today(now: Long = System.currentTimeMillis()): Long {
            val zone = ZoneId.systemDefault()
            return Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        }

        /** [months] 个月前那天的零点 */
        fun monthsBefore(now: Long, months: Int): Long {
            val zone = ZoneId.systemDefault()
            return Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                .minusMonths(months.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
        }
    }
}
