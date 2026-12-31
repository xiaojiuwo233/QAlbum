package com.xjw.qalbum.qq

import android.database.Cursor
import android.os.Process
import android.system.Os
import com.xjw.qalbum.log.AppLog
import java.io.File
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import net.zetetic.database.sqlcipher.SQLiteNotADatabaseException
import net.zetetic.database.Logger
import net.zetetic.database.NoopTarget
import net.zetetic.database.DatabaseErrorHandler
import timber.log.Timber

/** 打开 QQ 数据库的私有副本。只接受 [QqDatabaseSnapshot]，不会误开 QQ 的原库 */
internal class QqCopiedDatabaseReader(snapshot: QqDatabaseSnapshot, account: QqAccount) : AutoCloseable {
    private val opened = mutableMapOf<String, SQLiteDatabase>()
    private val snapshotDirectory = snapshot.directory.canonicalFile
    private val databases = snapshot.databases
    private val uid = account.uid

    init {
        require(Process.myUid() != 0 && Os.stat(snapshotDirectory.path).st_uid == Process.myUid()) {
            "SQLCipher 只能读取 QAlbum 自己创建的副本"
        }
        require(snapshotDirectory.parentFile?.name == "qq-source-snapshots")
        loadLibrary()
    }

    fun get(name: String): SQLiteDatabase? {
        if (name in opened) return opened[name]
        val copy = databases[name] ?: return null
        require(copy.file.canonicalFile.parentFile == snapshotDirectory && copy.file.isFile)
        require(Os.stat(copy.file.path).st_uid == Process.myUid()) { "数据库副本不属于 QAlbum" }
        val key = copy.header.password(uid)
        val hook = object : SQLiteDatabaseHook {
            override fun preKey(connection: SQLiteConnection) = Unit
            override fun postKey(connection: SQLiteConnection) {
                listOf(
                    "PRAGMA cipher_page_size = 4096",
                    "PRAGMA kdf_iter = 4000",
                    "PRAGMA cipher_hmac_algorithm = ${copy.header.hmac}",
                    "PRAGMA cipher_kdf_algorithm = ${copy.header.kdf}",
                    "PRAGMA query_only = ON",
                    "PRAGMA temp_store = MEMORY",
                ).forEach { sql -> connection.execute(sql, emptyArray(), null) }
            }
        }
        val db = try {
            // 默认的错误处理会删除损坏的库；副本里仍可能有能读的记录，由读取器处理
            val errorHandler = DatabaseErrorHandler { _, error ->
                // 消息可能带路径与 SQL，开了详细日志才完整记录
                if (AppLog.detailed) Timber.w(error, "QQ copied database read error: database=%s", name)
                else Timber.w("QQ copied database read error: database=%s type=%s", name, error.javaClass.simpleName)
            }
            SQLiteDatabase.openDatabase(copy.file.path, key, null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS, errorHandler, hook)
        } catch (_: SQLiteNotADatabaseException) {
            // 密钥不对时多半打开就失败
            error(DECRYPT_FAILED)
        } finally {
            key.fill(0)
        }
        try {
            db.rawQuery("SELECT count(*) FROM sqlite_master", emptyArray<String>()).use { check(it.moveToFirst()) }
        } catch (t: Throwable) {
            db.close()
            error(DECRYPT_FAILED)
        }
        opened[name] = db
        Timber.i("QQ snapshot opened: database=%s hmac=%s kdf=%s wal=%s", name,
            copy.header.hmac, copy.header.kdf, File(copy.file.path + "-wal").exists())
        return db
    }

    override fun close() {
        opened.values.forEach { it.close() }
        opened.clear()
    }

    companion object {
        const val DECRYPT_FAILED = "QQ 数据库无法解密，可能不支持当前 QQ 版本"

        @Synchronized private fun loadLibrary() {
            System.loadLibrary("sqlcipher")
            // SQLCipher 默认会记录路径与 SQL，关掉
            Logger.setTarget(NoopTarget())
        }
    }
}

internal fun SQLiteDatabase.columns(table: String): Set<String> = rawQuery("PRAGMA table_info(\"$table\")", emptyArray<String>()).use { cursor ->
    buildSet { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name"))) }
}

internal fun Cursor.text(index: Int): String = if (isNull(index)) "" else getString(index).orEmpty()
