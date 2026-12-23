package com.xjw.qalbum.fileops

import kotlin.system.exitProcess

/** Shizuku 的 UserService，运行在 shell 进程，按类名反射创建（见 proguard 规则） */
class FileOpsUserService : FileOpsBinder() {

    /** Shizuku 用它通知进程退出 */
    override fun destroy() {
        exitProcess(0)
    }
}
