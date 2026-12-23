package com.xjw.qalbum.ui.common

import androidx.compose.runtime.staticCompositionLocalOf

/** 演示模式是否开启，开启时显示虚构的文件名与路径 */
val LocalDemoMode = staticCompositionLocalOf { false }
