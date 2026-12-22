package com.xjw.qalbum.ui.cleanup

import android.content.Intent
import com.xjw.qalbum.service.cleanup.ExternalViewTarget

/** 分享选择器：把缓存好的临时文件（带后缀）以 content Uri 发送给其它 App */
internal fun shareChooser(target: ExternalViewTarget): Intent =
    Intent.createChooser(
        Intent(Intent.ACTION_SEND).apply {
            type = target.mimeType
            putExtra(Intent.EXTRA_STREAM, target.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        },
        "分享图片",
    )
