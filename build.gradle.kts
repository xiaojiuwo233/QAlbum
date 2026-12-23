// 各模块共用的插件
plugins {
    alias(libs.plugins.android.application) apply false
    // AGP 自带 Kotlin，这里只决定它的版本
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.firebase.crashlytics) apply false
}
