package com.xjw.qalbum.domain.model

/** 文件访问方式 */
enum class AccessMode {
    SHIZUKU,
    ROOT,

    /** 不借助其他应用，用系统授予的权限读写（见 DirectFileAccess） */
    DIRECT,
}
