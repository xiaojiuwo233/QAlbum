# 保留行号，便于定位崩溃
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# --- Shizuku ---
-keep class moe.shizuku.** { *; }
-keep class rikka.shizuku.** { *; }

# --- libsu ---
-keep class com.topjohnwu.superuser.** { *; }

# --- 特权文件服务：远程进程按类名反射创建 ---
-keep class com.xjw.qalbum.fileops.** { *; }

# --- Coil ---
-dontwarn coil3.**

# --- 统计会上传异常类名 ---
-keepnames class com.xjw.qalbum.** extends java.lang.Throwable

# Compose 不用另写规则，整体保留会多出几 MB 用不到的图标
