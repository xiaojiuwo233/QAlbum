package com.xjw.qalbum.qq

import androidx.room.withTransaction
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.ImageVariantSql
import com.xjw.qalbum.data.db.dao.QqPreviewCandidate
import com.xjw.qalbum.data.db.entity.QqPreviewCheckEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.io.InputStream
import java.security.MessageDigest
import kotlin.math.abs

/**
 * 发送图片缓存：自己发图时，QQ 把预览按它自己内容的 MD5 存到 chatimg，消息里没有这个 MD5，之后不会再读它。
 *
 * 给自己发的原图配上修改时间挨着、宽高比一致、没关联任何消息的 chatimg，再核对文件名确实按自己的内容命名；
 * 核对通过的并进原图那一家（[mergeFamilies]），结果记在 qq_preview_checks。
 */
internal class QqSentPreviewLinker(
    private val db: AppDatabase,
    /** 各文件精确到微秒的修改时间，取不到为 null */
    private val times: suspend (paths: List<String>) -> List<Long?> = { paths -> paths.map { null } },
    private val open: suspend (path: String) -> InputStream?,
) {
    /** [selfSenders] 是各账号自己作为发送人的编号，返回认出的张数 */
    suspend fun link(selfSenders: List<Long>, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int {
        if (selfSenders.isEmpty()) return 0
        val dao = db.qqSourceDao()
        val candidates = dao.sentPreviewCandidates(selfSenders, BEFORE_MS, AFTER_MS).filter(::sameShape)
        if (candidates.isEmpty()) {
            mergeFamilies(db)
            return 0
        }
        val previews = candidates.distinctBy { it.previewId }
        val named = HashMap<Long, Boolean>()
        previews.forEachIndexed { index, candidate ->
            currentCoroutineContext().ensureActive()
            namedByOwnContent(candidate.previewPath)?.let { named[candidate.previewId] = it }
            onProgress(index + 1, previews.size)
        }
        val raws = rawsOf(precise(candidates.filter { named[it.previewId] == true }))
        val now = System.currentTimeMillis()
        db.withTransaction {
            // 读不了的不记，下次再核对
            dao.putPreviewChecks(previews.filter { it.previewId in named }.map { QqPreviewCheckEntity(it.previewPath, it.previewSize, raws[it.previewId], now) })
        }
        // 并进原图那一家，触发器随之关联到原图的消息
        mergeFamilies(db)
        Timber.i("QQ sent previews: candidates=%d readable=%d paired=%d", previews.size, named.size, raws.size)
        return raws.size
    }

    /** 库里的时间只到秒，连发几张时分不出先后，换成磁盘上更精确的 */
    private suspend fun precise(candidates: List<QqPreviewCandidate>): List<QqPreviewCandidate> {
        val exact = HashMap<String, Long>()
        candidates.flatMapTo(LinkedHashSet()) { listOf(it.previewPath, it.rawPath) }.chunked(STAT_CHUNK).forEach { page ->
            page.zip(times(page)) { path, time -> if (time != null) exact[path] = time }
        }
        return candidates.map {
            it.copy(previewTime = exact[it.previewPath] ?: (it.previewTime * 1_000), rawTime = exact[it.rawPath] ?: (it.rawTime * 1_000))
        }
    }

    /** 文件名是否按自己的内容命名，读不了时为 null */
    private suspend fun namedByOwnContent(path: String): Boolean? = try {
        open(path)?.use { input -> digest(input)?.let { path.endsWith("/" + QqCachePaths.relativePaths(it).first()) } ?: false }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "QQ sent preview unreadable")
        null
    }

    private fun digest(input: InputStream): String? {
        val md5 = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_BYTES) return null
            md5.update(buffer, 0, count)
        }
        return md5.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** 原图先写、预览后写，通常相差不到一秒，这里放宽一些 */
        const val BEFORE_MS = 10_000L
        const val AFTER_MS = 2_000L
        private const val MAX_BYTES = 32L * 1024 * 1024
        private const val STAT_CHUNK = 500

        /** 把预览并进原图那一家，并重算两边的家族。每次扫描后都要执行：重新入库的预览家族键会按路径重算 */
        suspend fun mergeFamilies(db: AppDatabase) {
            val moves = db.qqSourceDao().previewFamilyMoves()
            if (moves.isEmpty()) return
            db.withTransaction {
                val sql = db.openHelper.writableDatabase
                moves.forEach { sql.execSQL("UPDATE images SET variant_group = ? WHERE id = ?", arrayOf<Any>(it.toGroup, it.id)) }
                moves.flatMap { listOfNotNull(it.fromGroup, it.toGroup) }.distinct().forEach { group ->
                    sql.execSQL(ImageVariantSql.recomputeGroup, arrayOf<Any>(group))
                }
            }
            Timber.i("QQ sent previews merged into their pictures: %d", moves.size)
        }

        /** 每张预览配一张原图，时间越近越好。先一对一配，配不上的取得分最好的 */
        fun rawsOf(candidates: List<QqPreviewCandidate>): Map<Long, String> {
            val chosen = pair(candidates).associate { it.previewId to it.rawPath }.toMutableMap()
            candidates.groupBy { it.previewId }.forEach { (preview, options) ->
                if (preview !in chosen) chosen[preview] = options.minBy(::score).rawPath
            }
            return chosen
        }

        /** 按得分依次一对一配对 */
        fun pair(candidates: List<QqPreviewCandidate>): List<QqPreviewCandidate> {
            val previews = HashSet<Long>()
            val raws = HashSet<String>()
            return candidates.sortedBy(::score).filter { candidate ->
                if (candidate.previewId in previews || candidate.rawPath in raws) return@filter false
                previews += candidate.previewId
                raws += candidate.rawPath
                true
            }
        }

        /** 预览在原图之后写入；时间反过来的排在最后 */
        private fun score(candidate: QqPreviewCandidate): Long {
            val gap = candidate.previewTime - candidate.rawTime
            return if (gap >= 0) gap else BEFORE_MS * 1_000 - gap
        }

        /** 宽高比相差 5% 以内，否则不会是同一张图；读不到宽高时不比较 */
        fun sameShape(candidate: QqPreviewCandidate): Boolean {
            val (pw, ph, rw, rh) = listOf(candidate.previewWidth, candidate.previewHeight, candidate.rawWidth, candidate.rawHeight)
            if (pw <= 0 || ph <= 0 || rw <= 0 || rh <= 0) return true
            val a = pw.toLong() * rh
            val b = ph.toLong() * rw
            return abs(a - b) * 20 <= maxOf(a, b)
        }
    }
}
