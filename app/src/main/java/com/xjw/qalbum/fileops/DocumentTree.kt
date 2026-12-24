package com.xjw.qalbum.fileops

import android.content.ContentResolver
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileNotFoundException
import java.io.IOException

/** 用户授权的目录，按路径读写。文件不存在时抛 [FileNotFoundException]，其他失败抛别的异常 */
internal interface DocumentTree {
    class Entry(val name: String, val directory: Boolean, val size: Long, val modified: Long)

    /** [path] 在授权的目录里 */
    fun covers(path: String): Boolean

    fun stat(path: String): Entry

    /** 目录内容，读不了时抛异常，不会当成空目录 */
    fun list(path: String): List<Entry>

    fun open(path: String, write: Boolean = false): ParcelFileDescriptor

    /** 上一级目录必须存在 */
    fun create(path: String, directory: Boolean)

    /** 在原目录里改名，不覆盖已有的文件 */
    fun rename(path: String, name: String)

    fun delete(path: String)
}

/** 在系统的目录选择页授权的目录，经文档接口读写 */
internal class SafTree(private val resolver: ContentResolver) : DocumentTree {
    private class Grant(val uri: Uri, val id: String)

    @Volatile
    private var grants = current()

    /** 授权会增加或被撤销，检测时重新读取 */
    fun refresh() {
        grants = current()
    }

    private fun current(): List<Grant> = resolver.persistedUriPermissions
        .filter { it.isReadPermission && it.isWritePermission && it.uri.authority == AUTHORITY && DocumentsContract.isTreeUri(it.uri) }
        .map { Grant(it.uri, DocumentsContract.getTreeDocumentId(it.uri)) }

    /** 保留对 [tree] 的授权；它不包含 [folderToRequest] 时放弃，返回 false。视频与 QQ 缓存在图片目录之外，只选子目录会读不到 */
    fun accept(tree: Uri, path: String): Boolean {
        resolver.takePersistableUriPermission(tree, READ_WRITE)
        refresh()
        if (grantOf(folderId(path)) != null) return true
        resolver.releasePersistableUriPermission(tree, READ_WRITE)
        refresh()
        return false
    }

    /** 目录选择页打开的位置：[path] 所在应用的目录，如 Android/data/com.tencent.mobileqq */
    fun folderToRequest(path: String): Uri? = folderId(path)?.let { DocumentsContract.buildDocumentUri(AUTHORITY, it) }

    private fun folderId(path: String): String? = idOf(path)?.let { APP_FOLDER.find(it)?.value ?: it }

    override fun covers(path: String): Boolean = grantOf(idOf(path)) != null

    override fun stat(path: String): DocumentTree.Entry =
        query(document(path), ENTRY, ::entry).firstOrNull() ?: throw IOException("文档接口没有返回 $path")

    override fun list(path: String): List<DocumentTree.Entry> {
        val id = idOf(path)
        // 新系统隐藏了 Android/data，不带 manage 时只返回空列表
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(grant(id).uri, id).buildUpon().appendQueryParameter("manage", "true").build()
        val entries = query(children, ENTRY, ::entry)
        // 系统读不了的目录也返回空列表，但不能新建文件
        if (entries.isEmpty()) {
            val flags = query(document(path), arrayOf(Document.COLUMN_FLAGS)) { it.getInt(0) }.firstOrNull() ?: 0
            if (flags and Document.FLAG_DIR_SUPPORTS_CREATE == 0) throw SecurityException("无权读取 $path")
        }
        return entries
    }

    override fun open(path: String, write: Boolean): ParcelFileDescriptor =
        call {
            // 没有权限时系统抛的也是 FileNotFoundException，与不存在分开
            try {
                resolver.openFileDescriptor(document(path), if (write) "w" else "r")
            } catch (e: FileNotFoundException) {
                throw IOException(e)
            }
        } ?: throw IOException("打不开 $path")

    override fun create(path: String, directory: Boolean) {
        val parent = document(path.substringBeforeLast('/'))
        val made = call { DocumentsContract.createDocument(resolver, parent, if (directory) Document.MIME_TYPE_DIR else ANY_FILE, path.substringAfterLast('/')) }
        confirm(made, path)
    }

    override fun rename(path: String, name: String) {
        confirm(call { DocumentsContract.renameDocument(resolver, document(path), name) }, path.substringBeforeLast('/') + "/" + name)
    }

    override fun delete(path: String) {
        if (!call { DocumentsContract.deleteDocument(resolver, document(path)) }) throw IOException("删不掉 $path")
    }

    /** 名字已被占用时系统会改成「名字 (1)」，这样的删掉 */
    private fun confirm(made: Uri?, path: String) {
        if (made == null) throw IOException("无法写入 $path")
        if (DocumentsContract.getDocumentId(made) == idOf(path)) return
        call { DocumentsContract.deleteDocument(resolver, made) }
        throw IOException("$path 已存在")
    }

    private fun document(path: String): Uri = idOf(path).let { DocumentsContract.buildDocumentUriUsingTree(grant(it).uri, it) }

    private fun grant(id: String?): Grant = grantOf(id) ?: throw SecurityException("目录未授权")

    private fun grantOf(id: String?): Grant? = if (id == null) null else grants.find { id == it.id || id.startsWith(it.id + "/") }

    private fun entry(cursor: Cursor) = DocumentTree.Entry(
        name = cursor.getString(0), directory = cursor.getString(1) == Document.MIME_TYPE_DIR, size = cursor.getLong(2), modified = cursor.getLong(3),
    )

    private fun <T> query(uri: Uri, columns: Array<String>, read: (Cursor) -> T): List<T> = call {
        resolver.query(uri, columns, null, null, null)?.use { cursor -> buildList(cursor.count) { while (cursor.moveToNext()) add(read(cursor)) } }
    } ?: throw IOException("文档接口没有响应")

    /** 文档不存在时系统抛的是 IllegalArgumentException，只能从说明里认出来 */
    private inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: IllegalArgumentException) {
        throw if (e.message?.contains("FileNotFoundException") == true) FileNotFoundException(e.message) else e
    }

    /** 当前用户的内部存储对应 primary:，其他位置没有对应的文档 */
    private fun idOf(path: String): String? = PRIMARY.matchEntire(path.trimEnd('/'))?.let { "primary:" + it.groupValues[1] }

    private companion object {
        const val AUTHORITY = "com.android.externalstorage.documents"
        const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        /** 写成具体的类型时系统会给文件名补后缀 */
        const val ANY_FILE = "application/octet-stream"
        val ENTRY = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val PRIMARY = Regex("(?:${Regex.escape(Environment.getExternalStorageDirectory().path)}|/sdcard|/storage/self/primary)/(.+)")
        val APP_FOLDER = Regex("^primary:Android/[^/]+/[^/]+")
    }
}
