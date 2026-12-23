package com.xjw.qalbum.fileops

import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.topjohnwu.superuser.ipc.RootService

/** Root 的文件服务，由 libsu 在独立进程里启动，按类名反射创建（见 proguard 规则） */
class RootFileOpsService : RootService() {

    override fun onBind(intent: Intent): IBinder = object : FileOpsBinder() {
        override fun qqAccountCatalog(userId: Int): String = QqReadAccess.catalog(userId)
        override fun qqDatabaseState(userId: Int, account: String): String = QqReadAccess.state(userId, account)
        override fun openQqDatabaseRead(userId: Int, account: String, name: String): ParcelFileDescriptor =
            QqReadAccess.openRead(userId, account, name)
        override fun pinQqDatabase(userId: Int, account: String, name: String): Int = QqReadAccess.pin(userId, account, name)
        override fun unpinQqDatabase(handle: Int) = QqReadAccess.unpin(handle)
        override fun forceStopQq(userId: Int): Int = QqReadAccess.forceStop(userId)
    }
}
