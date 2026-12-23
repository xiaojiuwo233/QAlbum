package com.xjw.qalbum.ui.onboarding

import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.preferences.SettingsRepository
import kotlinx.coroutines.flow.first

/** 是否先显示首次引导。已有图片的视为已完成；读不了数据库时不显示 */
suspend fun needsOnboarding(settings: SettingsRepository, images: ImageDao): Boolean {
    if (settings.onboardingDone.first()) return false
    if (runCatching { images.hasAny() }.getOrDefault(true)) {
        settings.setOnboardingDone(true)
        return false
    }
    return true
}

/** 同意过的是旧版协议，要先看新的 */
suspend fun needsAgreement(settings: SettingsRepository): Boolean = settings.agreementVersion.first() < AGREEMENT_VERSION
