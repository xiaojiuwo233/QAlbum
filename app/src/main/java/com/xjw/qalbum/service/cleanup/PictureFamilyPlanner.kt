package com.xjw.qalbum.service.cleanup

import android.os.SystemClock
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.dao.QqScopeIds
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.HeaderBatchCodec
import com.xjw.qalbum.qq.QqCachePaths
import com.xjw.qalbum.qq.opaqueKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 删除规划：把所选的图连同同一张图的其他文件分成组，并核对磁盘上的文件。只用精确关联：文件名推出的家族键，
 * 以及同一条消息的几个 MD5。
 *
 * 同一家族的文件都在三个目录里、以同样的前缀开头，各列一次就知道有哪些；一条消息记了几个 MD5 时，各家族并成一组。
 */
internal class PictureFamilyPlanner(private val db: AppDatabase, private val root: String, private val timer: StepTimer = StepTimer()) {
    private val base = root.trimEnd('/') + "/"

    suspend fun batches(
        ids: Collection<Long>, options: PictureDeleteOptions, bound: BoundFileOps, scope: QqScopeIds? = null,
        consume: suspend (List<PictureFileGroup>) -> Unit,
    ) {
        val seen = HashSet<String>()
        val planned = HashSet<Long>()
        val selected = ids.toHashSet()
        val visible = if (options.includeArchived) setOf("active", "thumbnail_trash", "archived") else setOf("active", "thumbnail_trash")
        for (chunk in ids.distinct().chunked(CHUNK)) {
            currentCoroutineContext().ensureActive()
            val started = SystemClock.elapsedRealtime()
            val (seeds, hidden) = db.imageDao().getAnyByIds(chunk).partition { it.status in visible }
            // 排队期间归档或移走了的；前一批里连同处理了的不算
            val gone = hidden.filter { it.id !in planned }
                .map { PictureFileGroup(it.path, setOf(it.id), emptyList(), if (it.isArchived) SkipReason.ARCHIVED else SkipReason.CHANGED) }
            val batch = Batch(bound, seeds)
            if (options.linkedVersions) batch.expand(options.sameMessage) else batch.single()
            batch.completeFiles()
            val groups = gone + batch.groups(selected, seen, visible, options, scope)
            groups.forEach { planned += it.selectedIds }
            timer.add("plan", SystemClock.elapsedRealtime() - started)
            timer.add("plan.files", batch.owner.size.toLong())
            consume(groups)
        }
    }

    /** 一批所选图的规划。节点是家族（"f" + 家族键）或推不出家族键的路径（"p" + 路径）；[owner] 记下每个文件属于哪个节点 */
    private inner class Batch(private val bound: BoundFileOps, private val seeds: List<ImageEntity>) {
        private val parent = HashMap<String, String>()
        val owner = HashMap<String, String>()
        private val rows = HashMap<String, ImageEntity>()
        /** 磁盘状态，格式同 statFiles */
        private val states = HashMap<String, String>()
        private val families = HashSet<Long>()
        /** 列过的目录与前缀：符合却没列到的文件就是不在 */
        private val listed = HashMap<String, MutableSet<String>>()
        private val seedPaths = seeds.mapTo(HashSet()) { it.path }
        /** 按路径查过库的 */
        private val lookedUp = HashSet<String>()
        private val familyQueue = ArrayDeque<Long>()
        private val pathQueue = ArrayDeque<String>()
        private var uncertain = false

        private fun find(node: String): String {
            var current = node
            while (true) {
                val next = parent[current] ?: return current
                if (next == current) return current
                current = next
            }
        }

        private fun union(a: String, b: String) {
            val x = find(a)
            val y = find(b)
            if (x != y) parent[y] = x
        }

        private fun familyNode(family: Long): String {
            if (families.add(family)) familyQueue += family
            return "f$family"
        }

        /** 文件 [path] 属于 [node]；已属于别的节点时两边合并 */
        private fun attach(path: String, node: String) {
            val known = owner[path]
            if (known == null) {
                owner[path] = node
                pathQueue += path
            } else if (known != node) {
                union(known, node)
            }
        }

        private fun rememberRow(row: ImageEntity) {
            rows.putIfAbsent(row.path, row)
            lookedUp += row.path
        }

        /** 不合并版本，每张只处理选中的文件 */
        fun single() {
            for (seed in seeds) {
                rememberRow(seed)
                owner[seed.path] = "p${seed.path}"
            }
        }

        /** 从所选的图出发，逐轮找出同一张图的家族与文件 */
        suspend fun expand(sameMessage: Boolean) {
            for (seed in seeds) {
                rememberRow(seed)
                val family = seed.variantGroup ?: QqCachePaths.familyKey(seed.path)
                val node = if (family != null && seed.path.startsWith(base)) familyNode(family) else "p${seed.path}"
                attach(seed.path, node)
                // 并进别的家族的预览，它自己文件名的家族也算这张图
                QqCachePaths.familyKey(seed.path)?.takeIf { it != family && seed.path.startsWith(base) }?.let { union(node, familyNode(it)) }
            }
            while (familyQueue.isNotEmpty() || pathQueue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                if (families.size > MAX_FAMILIES || owner.size > MAX_FILES) {
                    uncertain = true
                    return
                }
                val fresh = ArrayList(familyQueue).also { familyQueue.clear() }
                if (fresh.isNotEmpty()) {
                    timer.measure("plan.find") { findFiles(fresh) }
                    timer.measure("plan.rows") { familyRows(fresh) }
                }
                val paths = ArrayList(pathQueue).also { pathQueue.clear() }
                if (sameMessage) timer.measure("plan.sources") { linkSources(fresh, paths) }
            }
        }

        /** 各家族在三个目录里的文件；前缀相同的其他图按家族键排除 */
        private suspend fun findFiles(fresh: List<Long>) {
            val requests = fresh.flatMap { family -> QqCachePaths.familyStems(root, family).map { (dir, stem) -> Triple(family, dir, stem) } }
            for (page in requests.chunked(FIND_CHUNK)) {
                val lines = bound.callWithTimeout { ops -> ops.findFiles(page.map { it.second }.toTypedArray(), page.map { it.third }.toTypedArray()) }
                val failed = HashSet<Int>()
                for (line in lines) {
                    val first = line.indexOf('|')
                    val second = line.indexOf('|', first + 1)
                    if (first <= 0 || second < 0) continue
                    val (family, dir) = page.getOrNull(line.substring(0, first).toIntOrNull() ?: -1) ?: continue
                    val name = line.substring(first + 1, second)
                    val state = line.substring(second + 1)
                    if (name.isEmpty()) {
                        // 读不了的目录里就算有别的版本也动不了，留在原处
                        if (state != "M") failed += line.substring(0, first).toInt()
                        continue
                    }
                    val path = "$dir/$name"
                    if (QqCachePaths.familyKey(path) != family) continue
                    states[path] = state
                    attach(path, familyNode(family))
                }
                page.forEachIndexed { index, (_, dir, stem) -> if (index !in failed) listed.getOrPut(dir) { HashSet() } += stem }
            }
        }

        /** 库里属于这些家族的图；磁盘上找到但不在其中的再按路径查一次 */
        private suspend fun familyRows(fresh: List<Long>) {
            val images = db.imageDao()
            for (page in fresh.chunked(SQL_CHUNK)) for (row in images.getByFamilies(page)) {
                if (!row.path.startsWith(base) && row.path !in seedPaths) continue
                rememberRow(row)
                link(row)
            }
            val unknown = owner.keys.filter { it !in lookedUp && it.startsWith(base) }
            lookedUp += unknown
            for (page in unknown.chunked(SQL_CHUNK)) for (row in images.getAnyByPaths(page)) {
                rememberRow(row)
                link(row)
            }
        }

        /** 入库的图属于它记的家族，也属于文件名推出的家族 */
        private fun link(row: ImageEntity) {
            val keys = listOfNotNull(row.variantGroup, QqCachePaths.familyKey(row.path)).distinct()
            if (keys.isEmpty()) return
            val node = familyNode(keys.first())
            attach(row.path, node)
            keys.drop(1).forEach { union(node, familyNode(it)) }
        }

        /** 引用这些家族或路径的消息里，其余的家族与路径也并进来 */
        private suspend fun linkSources(fresh: List<Long>, paths: List<String>) {
            if (fresh.isEmpty() && paths.isEmpty()) return
            val sources = db.qqSourceDao()
            val byPicture = HashMap<Long, MutableList<String>>()
            suspend fun query(families: List<Long>, files: List<String>) {
                for (edge in sources.pictureEdges(families, files)) {
                    val path = edge.path
                    val node = if (path == null) {
                        familyNode(edge.family ?: continue)
                    } else {
                        // 只处理图片目录里的缓存文件与所选的图，不碰其他聊天附件
                        if (path !in seedPaths && cacheType(path) == null) continue
                        (QqCachePaths.familyKey(path)?.let(::familyNode) ?: "p$path").also { attach(path, it) }
                    }
                    byPicture.getOrPut(edge.pictureId) { ArrayList() } += node
                }
            }
            for (page in fresh.chunked(SQL_CHUNK)) query(page, emptyList())
            for (page in paths.chunked(PATH_CHUNK)) query(emptyList(), page)
            for (nodes in byPicture.values) nodes.drop(1).forEach { union(nodes.first(), it) }
        }

        /** 补齐不是列目录找到的文件的磁盘状态与库里的行 */
        suspend fun completeFiles() {
            if (uncertain) return
            val unknown = owner.keys.filter { it !in lookedUp }
            lookedUp += unknown
            for (page in unknown.chunked(SQL_CHUNK)) db.imageDao().getAnyByPaths(page).forEach(::rememberRow)
            for (path in owner.keys) {
                if (path in states) continue
                val slash = path.lastIndexOf('/')
                val name = path.substring(slash + 1)
                if (listed[path.substring(0, slash)]?.any { name.startsWith(it) } == true) states[path] = "M"
            }
            val missing = owner.keys.filter { it !in states }
            timer.measure("plan.stat") {
                for (page in missing.chunked(STAT_CHUNK)) {
                    currentCoroutineContext().ensureActive()
                    val result = bound.callWithTimeout { it.statFiles(page.toTypedArray()) }
                    check(result.size == page.size) { "文件状态返回不完整" }
                    page.indices.forEach { states[page[it]] = result[it] }
                }
            }
            // QQ 重写过的文件可能不再让读，重新扫描也没用，按读不了处理
            val changed = rows.values.filter { it.path in owner && it.changed() }
            for (page in changed.chunked(STAT_CHUNK)) {
                val headers = HeaderBatchCodec.unpack(bound.callWithTimeout { ops -> ops.readHeaders(page.map { it.path }.toTypedArray(), 1) }, page.size)
                page.zip(headers) { row, header -> if (header == null) states[row.path] = "E" }
            }
        }

        /** 磁盘上的文件不是库里记的那个；空文件另算 */
        private fun ImageEntity.changed(): Boolean {
            val parts = states[path].orEmpty().split('|')
            return parts.size == 4 && parts[1] != "0" && (status == "missing" || !isSameFile(parts[1].toLong(), parts[2].toLong()))
        }

        suspend fun groups(
            selected: Set<Long>, seen: MutableSet<String>, visible: Set<String>, options: PictureDeleteOptions, scope: QqScopeIds?,
        ): List<PictureFileGroup> {
            val components = owner.keys.groupBy { find(owner.getValue(it)) }.values
                .filter { paths -> paths.any { rows[it]?.id in selected } }
            val shared = if (options.includeShared || uncertain) emptySet() else timer.measure("plan.contexts") { shared(components, scope) }
            val groups = ArrayList<PictureFileGroup>()
            for (paths in components) {
                val chosen = paths.mapNotNull { rows[it]?.id }.filterTo(HashSet()) { it in selected }
                val key = opaqueKey("picture-files", *paths.sorted().toTypedArray())
                if (!seen.add(key)) continue
                val records = paths.mapNotNull { rows[it] }
                val protected = records.any { it.isArchived && !options.includeArchived }
                var problem = SkipReason.CHANGED.takeIf { uncertain || records.any { it.status !in visible && it.status != "missing" } }
                val assets = ArrayList<PictureAsset>()
                if (problem == null) for (path in paths) {
                    val parts = states[path].orEmpty().split('|')
                    if (parts.firstOrNull() == "M") continue
                    val old = rows[path]
                    if (parts.size != 4 || parts[0] != "S") {
                        // 没选中的版本读不了时留在原处
                        if (old?.id in chosen) problem = SkipReason.DENIED
                        continue
                    }
                    val size = parts[1].toLong()
                    // 扫描不收空文件，QQ 清空的版本也留在原处
                    if (size == 0L && old?.id !in chosen) continue
                    if (size == 0L || old?.changed() == true) { problem = problem ?: SkipReason.CHANGED; continue }
                    assets += PictureAsset(old?.id, path, old?.sourceType ?: cacheType(path) ?: "unknown", size, old?.mtime ?: parts[2].toLong(), parts[3])
                }
                val blocked = when {
                    protected -> SkipReason.ARCHIVED
                    paths.first() in shared -> SkipReason.SHARED
                    else -> problem ?: SkipReason.CHANGED.takeIf { assets.isEmpty() }
                }
                groups += PictureFileGroup(key, chosen, assets, blocked)
            }
            return groups
        }

        /** 「共用」的组，返回各组的第一个路径。不限来源时指出现在不止一个会话与发送人组合里，限定来源时指也出现在范围之外 */
        private suspend fun shared(components: Collection<List<String>>, scope: QqScopeIds?): Set<String> {
            val sources = db.qqSourceDao()
            // 组里的家族，加上每个文件记的与文件名推出的家族
            val byRoot = families.groupBy { find("f$it") }
            val familiesOf = components.associateWith { paths ->
                byRoot[find(owner.getValue(paths.first()))].orEmpty().toHashSet() +
                    paths.flatMap { path -> listOfNotNull(rows[path]?.variantGroup, QqCachePaths.familyKey(path)) }
            }
            val allFamilies = familiesOf.values.flatten().distinct()
            val allPaths = components.flatten()
            val result = HashSet<String>()
            if (scope == null) {
                val familyRange = allFamilies.chunked(SQL_CHUNK).flatMap { sources.familyContextRange(it) }.associate { it.family to (it.low to it.high) }
                val pathRange = allPaths.chunked(PATH_CHUNK).flatMap { sources.pathContextRange(it) }.associate { it.path to (it.low to it.high) }
                for (paths in components) {
                    val ranges = familiesOf.getValue(paths).mapNotNull { familyRange[it] } + paths.mapNotNull { pathRange[it] }
                    if (ranges.any { it.first != it.second } || ranges.map { it.first }.distinct().size > 1) result += paths.first()
                }
            } else {
                val families = allFamilies.chunked(SQL_CHUNK).flatMapTo(HashSet()) { sources.familiesOutsideScope(it, scope.conversationId, scope.senderId) }
                val outside = allPaths.chunked(PATH_CHUNK).flatMapTo(HashSet()) { sources.pathsOutsideScope(it, scope.conversationId, scope.senderId) }
                for (paths in components) {
                    if (familiesOf.getValue(paths).any { it in families } || paths.any { it in outside }) result += paths.first()
                }
            }
            return result
        }
    }

    private fun cacheType(path: String): String? {
        if (!path.startsWith(base)) return null
        val parts = path.removePrefix(base).split('/')
        if (parts.any { it.isBlank() || it == "." || it == ".." }) return null
        if (parts.size == 3 && parts[0] in setOf("chatimg", "chatraw", "chatthumb") && CACHE.matches(parts[2])) return parts[0]
        if (parts.size == 2 && parts[0] in setOf("Temp", "temp") && QqCachePaths.convertedThumbnailSource(parts[1]) != null) return "chatthumb"
        return null
    }

    companion object {
        private val CACHE = Regex("Cache_-?[0-9a-fA-F]+(?:_hd)?(?:\\.(?:${QqCachePaths.ALIAS_EXTENSIONS.joinToString("|")}))?", RegexOption.IGNORE_CASE)

        private const val CHUNK = 200

        /** 一批的家族或文件超过这么多，说明关联异常，整批不处理 */
        private const val MAX_FAMILIES = 5_000
        private const val MAX_FILES = 20_000

        /** 家族在查询里出现两次，不超过旧版 SQLite 的变量上限（999） */
        private const val SQL_CHUNK = 400
        private const val PATH_CHUNK = 300

        /** 每个家族三个目录，结果几十 KB */
        private const val FIND_CHUNK = 300
        private const val STAT_CHUNK = 200
    }
}
