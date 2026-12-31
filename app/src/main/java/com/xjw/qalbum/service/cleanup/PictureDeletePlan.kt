package com.xjw.qalbum.service.cleanup

import com.xjw.qalbum.fileops.FileOpsImpl

/**
 * [includeArchived]：归档页删除时为真，其余入口归档的图一律跳过。
 * [sameMessage]：同一条消息里的其他图片文件也算这张图的版本；按规则清理时为假，那张图未必符合规则
 */
data class PictureDeleteOptions(
    val linkedVersions: Boolean = true,
    val includeShared: Boolean = false,
    val includeArchived: Boolean = false,
    val sameMessage: Boolean = true,
)

/**
 * 删除确认弹窗的数据，大小都不含受保护的。[shared] 是共用的张数，[exclusiveSize] 只算不共用的，
 * [accessError] 不为 null 时文件访问没就绪
 */
data class PictureDeleteFacts(
    val count: Int, val withVersions: Int, val protectedCount: Int, val shared: Int,
    val exclusiveSize: Size, val size: Size, val accessError: String?,
) {
    /** [own] 是所选文件自身的大小，[linked] 连同其他版本 */
    data class Size(val own: Long, val linked: Long)

    /** 按当前选项会处理的张数 */
    fun removable(options: PictureDeleteOptions): Int = count - protectedCount - if (options.includeShared) 0 else shared

    /** 按当前选项会处理的大小 */
    fun bytes(options: PictureDeleteOptions): Long =
        (if (options.includeShared) size else exclusiveSize).let { if (options.linkedVersions) it.linked else it.own }
}

/** 批量删除各步骤的累计用时，写进日志 */
internal class StepTimer {
    private val totals = LinkedHashMap<String, Long>()

    inline fun <T> measure(step: String, block: () -> T): T {
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            return block()
        } finally {
            add(step, android.os.SystemClock.elapsedRealtime() - started)
        }
    }

    @Synchronized
    fun add(step: String, ms: Long) {
        totals[step] = (totals[step] ?: 0) + ms
    }

    @Synchronized
    override fun toString(): String = totals.entries.joinToString(" ") { "${it.key}=${it.value}" }
}

internal data class PictureAsset(
    val id: Long?, val path: String, val sourceType: String, val size: Long, val mtime: Long, val stamp: String,
)

/** 选中的图没有移走、恢复或压缩的原因，按提示里的先后排列 */
enum class SkipReason(val text: String) {
    ARCHIVED("已归档"),
    SHARED("与其他聊天共用"),
    DENIED("无权访问"),
    CHANGED("文件已变化"),
    IN_TRASH("图片在回收站"),
    LOST("文件已丢失"),
    NO_SPACE("存储空间不足"),
    DISCONNECTED("文件访问中断"),
    FAILED("读写失败");

    companion object {
        /** 写回文件的返回码（见 IFileOps.replaceFileChecked）对应的原因，成功时为 null */
        fun ofWrite(code: Int): SkipReason? = when (code) {
            FileOpsImpl.REPLACE_OK -> null
            FileOpsImpl.REPLACE_CHANGED -> CHANGED
            FileOpsImpl.REPLACE_DENIED -> DENIED
            FileOpsImpl.REPLACE_MISSING -> LOST
            FileOpsImpl.REPLACE_NO_SPACE -> NO_SPACE
            else -> FAILED
        }
    }
}

/** 各原因的张数，如「无权访问 2 张、存储空间不足 1 张」，只有一种时不写张数 */
internal fun Map<SkipReason, Int>.text(): String =
    entries.sortedBy { it.key }.joinToString("、") { (reason, count) -> if (size == 1) reason.text else "${reason.text} $count 张" }

/** 如「2 张恢复失败：无权访问」，没有失败的为 null */
internal fun Map<SkipReason, Int>.failure(action: String): String? = if (isEmpty()) null else "${values.sum()} 张${action}失败：${text()}"

internal fun Map<SkipReason, Int>.merge(other: Map<SkipReason, Int>): Map<SkipReason, Int> =
    (keys + other.keys).associateWith { (this[it] ?: 0) + (other[it] ?: 0) }

/** [assets] 是要处理的文件；[blocked] 不为 null 时整张图不处理 */
internal data class PictureFileGroup(
    val key: String, val selectedIds: Set<Long>, val assets: List<PictureAsset>, val blocked: SkipReason? = null,
)

/** [selectedProcessed] 处理了的所选张数，[skipped] 没处理的所选张数，[partial] 只移走一部分文件的张数，[stopped] 中途停止 */
data class PictureDeleteResult(
    val pictures: Int = 0, val files: Int = 0, val selectedProcessed: Int = 0,
    val skipped: Map<SkipReason, Int> = emptyMap(), val partial: Int = 0, val bytes: Long = 0, val stopped: Boolean = false,
) {
    val skippedCount: Int get() = skipped.values.sum()

    operator fun plus(other: PictureDeleteResult) = PictureDeleteResult(
        pictures + other.pictures, files + other.files, selectedProcessed + other.selectedProcessed,
        skipped.merge(other.skipped),
        partial + other.partial, bytes + other.bytes, stopped || other.stopped,
    )

    /** 提示用的结果，如「已移入回收站 3 张；2 张未处理：已归档」。[withFiles] 时写明文件数 */
    fun message(permanent: Boolean = false, withFiles: Boolean = false): String {
        val action = if (permanent) "永久删除" else "移入回收站"
        if (selectedProcessed == 0 && partial == 0 && skipped.isNotEmpty()) return "${action}失败：${skipped.text()}"
        return "已$action " + (if (withFiles) "$pictures 张图片、$files 个文件" else "$selectedProcessed 张") + leftover(permanent)
    }

    /** 没处理完的说明，接在结果后面；都处理了时为空 */
    fun leftover(permanent: Boolean = false): String = buildString {
        if (skipped.isNotEmpty()) append("；$skippedCount 张未处理：${skipped.text()}")
        if (partial > 0) append("；$partial 张未完成，").append(if (permanent) "文件保留在回收站" else "请检查回收站")
    }

    companion object {
        fun skipped(reason: SkipReason, count: Int) = PictureDeleteResult(skipped = if (count > 0) mapOf(reason to count) else emptyMap())
    }
}
