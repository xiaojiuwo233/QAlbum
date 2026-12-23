package com.xjw.qalbum.analytics

/** 统计的实现：release 为 Firebase，debug 只写日志。是否收集由 [Analytics] 判断 */
interface AnalyticsBackend {
    fun apply(state: AnalyticsState)

    /** 参数值只能是 String、Long、Double */
    fun log(name: String, params: Map<String, Any>)

    /** 为 null 时清除 */
    fun setUserProperty(name: String, value: String?)

    /** 附在崩溃报告上的信息 */
    fun setCrashKey(name: String, value: String)

    /** 已经脱敏 */
    fun recordError(error: Throwable, message: String?)

    /** 交出崩溃之前的处理：release 脱敏，debug 不变 */
    fun forCrashReport(error: Throwable): Throwable
}

/** [consent] 同意了当前版本的协议，[usage] 匿名统计，[crash] 上传崩溃与错误；后两项以 [consent] 为前提 */
data class AnalyticsState(val consent: Boolean, val usage: Boolean, val crash: Boolean) {
    companion object {
        fun of(consent: Boolean, usage: Boolean, crash: Boolean) = AnalyticsState(consent, consent && usage, consent && crash)
    }
}

/** 没有 Firebase 配置时与测试里用 */
object NoAnalyticsBackend : AnalyticsBackend {
    override fun apply(state: AnalyticsState) = Unit
    override fun log(name: String, params: Map<String, Any>) = Unit
    override fun setUserProperty(name: String, value: String?) = Unit
    override fun setCrashKey(name: String, value: String) = Unit
    override fun recordError(error: Throwable, message: String?) = Unit
    override fun forCrashReport(error: Throwable): Throwable = error
}
