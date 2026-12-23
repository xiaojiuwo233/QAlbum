package com.xjw.qalbum.access

import rikka.shizuku.Shizuku
import timber.log.Timber
import java.lang.reflect.Method

/** 反射调用 Shizuku.newProcess（13.x 起为隐藏接口） */
internal object ShizukuShell {

    private val newProcessMethod: Method? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        try {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            ).apply { isAccessible = true }
        } catch (t: Throwable) {
            Timber.w(t, "Shizuku newProcess reflection resolve failed")
            null
        }
    }

    fun newProcess(cmd: Array<String>): Process? = try {
        newProcessMethod?.invoke(null, cmd, null, null) as? Process
    } catch (t: Throwable) {
        Timber.w(t, "Shizuku newProcess invoke failed")
        null
    }
}
