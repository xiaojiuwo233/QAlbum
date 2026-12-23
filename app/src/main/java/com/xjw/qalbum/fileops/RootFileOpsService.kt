package com.xjw.qalbum.fileops

import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.topjohnwu.superuser.ipc.RootService

/**
 * Root 宿主：libsu [RootService]，运行在 uid 0 的独立进程。
 *
 * libsu 通过 su 启动该进程并自举 binder，不需要 manifest 声明；
 * 远程进程按类名反射实例化本类（见 proguard keep 规则）。
 */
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
