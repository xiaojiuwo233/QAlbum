package com.xjw.qalbum.service.update

import com.xjw.qalbum.AppInfo
import com.xjw.qalbum.BuildConfig
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.updateChecked
import com.xjw.qalbum.analytics.updateDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

data class AppRelease(
    val versionCode: Long,
    val versionName: String,
    val notes: String,
    val url: String,
)

sealed interface UpdateResult {
    data class Available(val release: AppRelease) : UpdateResult
    data object UpToDate : UpdateResult
    data class Failed(val reason: String) : UpdateResult
}

/** 检查更新：读取 GitHub 上最新的 Release，比较 tag 里的版本代码，说明里带上中间没装过的版本。请求不带任何设备或图片信息 */
class UpdateChecker(private val currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong()) {

    suspend fun check(): UpdateResult = withContext(Dispatchers.IO) {
        try {
            val latest = fetchLatest() ?: return@withContext UpdateResult.Failed("暂无发布版本")
            if (latest.versionCode <= currentVersionCode) return@withContext UpdateResult.UpToDate
            UpdateResult.Available(latest.copy(notes = mergeNotes(listOf(latest.notes) + fetchSkippedNotes(latest))))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: HttpStatusException) {
            Timber.w(e, "检查更新失败")
            // 未登录时每小时限 60 次，超过后返回 403
            UpdateResult.Failed(if (e.code == 403 || e.code == 429) "GitHub 查询次数已达上限，请稍后再试" else "GitHub 返回 ${e.code}")
        } catch (t: Throwable) {
            Timber.w(t, "检查更新失败")
            UpdateResult.Failed(if (t is IOException) "无法连接 GitHub" else t.message ?: "未知错误")
        }
    }

    private fun fetchLatest(): AppRelease? {
        val release = JSONObject(fetch("releases/latest") ?: return null)
        return parseRelease(release) ?: throw IllegalStateException("版本标签不是「版本代码-版本号」")
    }

    /** 当前版本与 [latest] 之间各版本的说明，新版本在前；读不到时为空，只显示最新版本的 */
    private fun fetchSkippedNotes(latest: AppRelease): List<String> = try {
        val releases = JSONArray(fetch("releases") ?: "[]")
        (0 until releases.length()).mapNotNull { parseRelease(releases.getJSONObject(it)) }
            .filter { it.versionCode > currentVersionCode && it.versionCode < latest.versionCode }
            .sortedByDescending { it.versionCode }
            .map { it.notes }
    } catch (e: Exception) {
        Timber.w(e, "读取中间版本的更新说明失败")
        emptyList()
    }

    /** 标签不是「版本代码-版本号」时为 null */
    private fun parseRelease(json: JSONObject): AppRelease? {
        val (code, name) = parseTag(json.optString("tag_name")) ?: return null
        return AppRelease(
            versionCode = code,
            versionName = name,
            notes = json.optString("body"),
            url = json.optString("html_url").ifBlank { "${AppInfo.PROJECT_URL}/releases" },
        )
    }

    /** 读取仓库的接口，没有内容（404）时为 null */
    private fun fetch(path: String): String? {
        val connection = URL("https://api.github.com/repos/${AppInfo.GITHUB_REPO}/$path").openConnection() as HttpURLConnection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "QAlbum/${BuildConfig.VERSION_NAME}")
        try {
            return when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> connection.inputStream.bufferedReader().use { it.readText() }
                HttpURLConnection.HTTP_NOT_FOUND -> null
                else -> throw HttpStatusException(code)
            }
        } finally {
            connection.disconnect()
        }
    }

    private class HttpStatusException(val code: Int) : IOException("GitHub 返回 $code")

    companion object {
        private const val TIMEOUT_MS = 8_000

        /** 解析 tag「版本代码-版本号」，如 29881114-0.4.1，可带前缀 v */
        fun parseTag(tag: String): Pair<Long, String>? {
            val trimmed = tag.trim().removePrefix("v").removePrefix("V")
            val code = trimmed.substringBefore('-').toLongOrNull() ?: return null
            val name = trimmed.substringAfter('-', missingDelimiterValue = "").ifBlank { code.toString() }
            return code to name
        }

        /** 把几个版本的说明合成一份：同名小节的条目放在一起，[notes] 里在前的排在前 */
        fun mergeNotes(notes: List<String>): String {
            if (notes.size == 1) return notes.single()
            // 与 release-notes.sh 一样先功能后修复；没有标题的文字放最前，其他小节放最后
            val sections = listOf("", "## Feat", "## Bugfix").associateWithTo(LinkedHashMap()) { LinkedHashSet<String>() }
            for (text in notes) {
                var section = ""
                for (line in text.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }) {
                    if (line.startsWith("#")) section = sections.keys.find { it.equals(line, ignoreCase = true) } ?: line
                    else sections.getOrPut(section) { LinkedHashSet() } += line
                }
            }
            return sections.filterValues { it.isNotEmpty() }
                .map { (title, lines) -> (listOf(title) + lines).filter { it.isNotEmpty() }.joinToString("\n") }
                .joinToString("\n\n")
        }
    }
}

/** 要弹窗显示的新版本。打开应用时自动查一次，查不到不提示；「关于」里手动查的也走这里 */
class AppUpdates(
    private val checker: UpdateChecker,
    private val scope: CoroutineScope,
    private val analytics: Analytics? = null,
) {
    private val launched = AtomicBoolean(false)
    private val _pending = MutableStateFlow<AppRelease?>(null)
    val pending: StateFlow<AppRelease?> = _pending.asStateFlow()

    fun checkOnLaunch() {
        if (!launched.compareAndSet(false, true)) return
        scope.launch { (check(automatic = true) as? UpdateResult.Available)?.let { _pending.value = it.release } }
    }

    suspend fun checkNow(): UpdateResult = check(automatic = false).also { if (it is UpdateResult.Available) _pending.value = it.release }

    private suspend fun check(automatic: Boolean): UpdateResult = checker.check().also { result ->
        analytics?.updateChecked(
            automatic,
            when (result) {
                is UpdateResult.Available -> "available"
                UpdateResult.UpToDate -> "latest"
                is UpdateResult.Failed -> "failed"
            },
        )
    }

    /** [download]：点了「去下载」 */
    fun dismiss(download: Boolean = false) {
        if (_pending.value != null) analytics?.updateDialog(if (download) "download" else "later")
        _pending.value = null
    }
}
