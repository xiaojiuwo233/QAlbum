import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
    alias(libs.plugins.google.services)
    alias(libs.plugins.firebase.crashlytics)
}

val firebaseConfigured = providers.fileContents(layout.projectDirectory.file("src/release/google-services.json")).asText.isPresent

googleServices {
    missingGoogleServicesStrategy = com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy.IGNORE
}

// release 签名：优先读 keystore.properties，CI 用环境变量；都没有时用 debug 签名，保证能构建
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingProp(key: String, env: String): String? =
    (keystoreProps.getProperty(key) ?: System.getenv(env))?.takeIf { it.isNotBlank() }

val releaseStorePath = signingProp("storeFile", "KEYSTORE_FILE")
val hasKeystoreFile = releaseStorePath != null && rootProject.file(releaseStorePath).exists()
val hasReleaseSigning = hasKeystoreFile && listOf(
    signingProp("storePassword", "KEYSTORE_PASSWORD"),
    signingProp("keyAlias", "KEY_ALIAS"),
    signingProp("keyPassword", "KEY_PASSWORD"),
).all { it != null }

// 有密钥文件但信息不全，立即报错
if (hasKeystoreFile && !hasReleaseSigning) {
    throw GradleException(
        "找到 release keystore（$releaseStorePath）但 storePassword/keyAlias/keyPassword 不全，" +
            "请补齐 keystore.properties 或 KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD 环境变量"
    )
}
// CI 传 -PrequireReleaseSigning=true，缺少签名信息时直接失败，避免误发 debug 签名的 release
if (providers.gradleProperty("requireReleaseSigning").getOrElse("false").toBoolean() && !hasReleaseSigning) {
    throw GradleException("requireReleaseSigning=true 但未配置完整的 release 签名信息")
}

// ---- 版本号 ----
// versionName = <baseVersionName>.<短哈希>，versionCode = HEAD 提交时间的分钟数。
// 把 .git/HEAD 与 reflog 作为配置输入，提交后配置缓存才会失效并重新计算
val baseVersionName = "1.1.1"

@Suppress("UNUSED_VARIABLE")
val gitStateKey = listOf(".git/HEAD", ".git/logs/HEAD").joinToString("|") {
    providers.fileContents(rootProject.layout.projectDirectory.file(it)).asText.orNull.orEmpty()
}

fun gitText(vararg args: String): String? = try {
    val out = providers.exec {
        workingDir = rootDir
        isIgnoreExitValue = true
        commandLine("git", *args)
    }
    if (out.result.get().exitValue == 0) out.standardOutput.asText.get().trim().ifBlank { null } else null
} catch (_: Exception) {
    null // 没有 git 时用默认值
}

val gitShortHash: String = gitText("rev-parse", "HEAD")?.take(7) ?: "nogit"

// 用提交时间而不是提交总数：总数在分支与浅克隆之间不单调，会让用户无法覆盖安装。没有 git 时退回提交总数
val gitCommitCount: Int = gitText("rev-list", "--count", "HEAD")?.toIntOrNull() ?: 1
val gitVersionCode: Int = gitText("log", "-1", "--format=%ct")?.toLongOrNull()
    ?.let { (it / 60L).toInt() } ?: gitCommitCount

android {
    namespace = "com.xjw.qalbum"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "com.xjw.qalbum"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = gitVersionCode
        versionName = "$baseVersionName.$gitShortHash"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStorePath!!)
                storePassword = signingProp("storePassword", "KEYSTORE_PASSWORD")
                keyAlias = signingProp("keyAlias", "KEY_ALIAS")
                keyPassword = signingProp("keyPassword", "KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 使用 debug 签名时在版本名里注明
            signingConfig = signingConfigs.getByName(if (hasReleaseSigning) "release" else "debug")
            if (!hasReleaseSigning) versionNameSuffix = "-debugsigned"
            // 混淆映射上传到 Crashlytics
            configure<com.google.firebase.crashlytics.buildtools.gradle.CrashlyticsExtension> {
                mappingFileUploadEnabled = firebaseConfigured
            }
            // release 只含 arm64 以减小体积，debug 不限制，模拟器才能安装
            ndk { abiFilters += "arm64-v8a" }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    lint {
        disable += "NullSafeMutableLiveData"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/DEPENDENCIES"
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }

    sourceSets.getByName("androidTest") {
        assets.srcDir("$projectDir/schemas")
    }
}

kotlin {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3Api",
            // Material 3 Expressive 仍是实验接口
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "androidx.compose.foundation.ExperimentalFoundationApi",
            "kotlinx.coroutines.ExperimentalCoroutinesApi",
            "kotlinx.coroutines.FlowPreview",
        )
    }
}

// Room 表结构的导出目录，编写迁移要用
room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {

    // ---- AndroidX ----
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    constraints {
        // 间接依赖，1.1.2 在菜单收起时侧滑返回会闪退
        implementation(libs.androidx.navigationevent)
    }
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.paging.runtime.ktx)
    implementation(libs.androidx.paging.compose)
    implementation(libs.androidx.datastore.preferences)

    // ---- Compose ----
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    // XML 主题 Theme.Material3.* 由它提供
    implementation(libs.google.material)

    // ---- Room ----
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // 只用来读取 QQ 数据库的私有副本
    implementation(libs.sqlcipher.android)
    implementation(libs.protobuf.javalite)

    // ---- 图片加载 ----
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)

    // ---- Shizuku ----
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // ---- Root ----
    implementation(libs.libsu.core)
    implementation(libs.libsu.io)
    // RootService
    implementation(libs.libsu.service)

    // ---- 序列化与协程 ----
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // ---- 依赖注入 ----
    implementation(libs.koin.android)
    implementation(libs.koin.androidx.compose)
    implementation(libs.koin.androidx.workmanager)

    // ---- 日志 ----
    implementation(libs.timber)

    // ---- 匿名统计与崩溃日志，只在 release ----
    releaseImplementation(platform(libs.firebase.bom))
    releaseImplementation(libs.firebase.analytics)
    releaseImplementation(libs.firebase.crashlytics)

    // ---- 调试 ----
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // ---- 测试 ----
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
