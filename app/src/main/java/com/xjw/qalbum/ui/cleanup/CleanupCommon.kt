package com.xjw.qalbum.ui.cleanup

import android.content.Intent
import com.xjw.qalbum.service.cleanup.ExternalViewTarget

/** 把临时文件分享给其他应用 */
internal fun shareChooser(target: ExternalViewTarget): Intent =
    Intent.createChooser(
        Intent(Intent.ACTION_SEND).apply {
            type = target.mimeType
            putExtra(Intent.EXTRA_STREAM, target.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        },
        "分享图片",
    )
