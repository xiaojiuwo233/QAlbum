package com.xjw.qalbum.analytics

import android.content.Context
import android.os.Bundle
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.crashlytics.FirebaseCrashlytics

/** release 使用 Firebase，没有配置时什么也不做 */
fun createAnalyticsBackend(context: Context): AnalyticsBackend =
    if (FirebaseApp.getApps(context).isEmpty()) NoAnalyticsBackend else FirebaseBackend(context)

/** 清单里默认关闭收集，同意协议后按开关打开；Firebase 会记住，下次启动时仍有效 */
private class FirebaseBackend(context: Context) : AnalyticsBackend {
    private val analytics = FirebaseAnalytics.getInstance(context)
    private val crashlytics = FirebaseCrashlytics.getInstance()

    override fun apply(state: AnalyticsState) {
        analytics.setAnalyticsCollectionEnabled(state.consent)
        crashlytics.setCrashlyticsCollectionEnabled(state.crash)
        // 关闭期间 Crashlytics 会把崩溃存在本机，打开后补发，所以要删掉
        if (!state.crash) crashlytics.deleteUnsentReports()
    }

    override fun log(name: String, params: Map<String, Any>) {
        val bundle = Bundle(params.size)
        params.forEach { (key, value) ->
            when (value) {
                is Long -> bundle.putLong(key, value)
                is Double -> bundle.putDouble(key, value)
                else -> bundle.putString(key, value.toString())
            }
        }
        analytics.logEvent(name, bundle)
    }

    override fun setUserProperty(name: String, value: String?) = analytics.setUserProperty(name, value)

    override fun setCrashKey(name: String, value: String) = crashlytics.setCustomKey(name, value)

    override fun recordError(error: Throwable, message: String?) {
        message?.let(crashlytics::log)
        crashlytics.recordException(error)
    }

    override fun forCrashReport(error: Throwable): Throwable = CrashSanitizer.sanitize(error)
}
