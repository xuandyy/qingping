package com.qingping.app.model

enum class BlockType(val dbValue: String, val displayName: String) {
    SPLASH_SKIP("SPLASH_SKIP", "开屏跳过"),
    OCR_SPLASH_SKIP("OCR_SPLASH_SKIP", "本地OCR跳过"),
    DIALOG_CANCEL("DIALOG_CANCEL", "弹窗拦截"),
    MISTAP_PULLBACK("MISTAP_PULLBACK", "误触拉回");

    val isSplashCategory: Boolean
        get() = this == SPLASH_SKIP || this == OCR_SPLASH_SKIP

    val isMistapCategory: Boolean
        get() = this == DIALOG_CANCEL || this == MISTAP_PULLBACK

    companion object {
        fun fromDb(value: String): BlockType =
            entries.firstOrNull { it.dbValue == value } ?: SPLASH_SKIP
    }
}

data class BlockEvent(
    val id: Long = 0L,
    val packageName: String,
    val blockType: BlockType,
    val ruleLabel: String,
    val targetPackage: String? = null,
    val timestampMs: Long
)

data class AppBlockStat(
    val packageName: String,
    val splashCount: Int,
    val mistapCount: Int,
    val totalCount: Int,
    val lastBlockedAt: Long,
    val appName: String = packageName
)

data class StatsSummary(
    val totalCount: Int = 0,
    val todayCount: Int = 0,
    val splashTotal: Int = 0,
    val mistapTotal: Int = 0,
    val savedSeconds: Int = 0
)

enum class StatsRange(val label: String) {
    TODAY("今日"),
    LAST_7_DAYS("近7天"),
    ALL("全部")
}

data class AppConfig(
    val masterEnabled: Boolean = true,
    val splashSkipEnabled: Boolean = true,
    val mistapGuardEnabled: Boolean = true,
    val mistapWindowSeconds: Int = 4,
    val keepAliveNotificationEnabled: Boolean = true,
    val toastFeedbackEnabled: Boolean = true,
    val autoStartConfirmed: Boolean = false,
    val whitelistPackages: Set<String> = emptySet(),
    val ocrFallbackEnabled: Boolean = false,
    val ocrConsentAccepted: Boolean = false
)

enum class ShizukuAvailability {
    NOT_INSTALLED,
    NOT_RUNNING,
    NEED_PERMISSION,
    READY
}

data class KeepAliveStatus(
    val accessibilityEnabled: Boolean = false,
    val accessibilityServiceAlive: Boolean = false,
    val batteryOptimizationIgnored: Boolean = false,
    val notificationAllowed: Boolean = false,
    val keepAliveNotificationEnabled: Boolean = true,
    val foregroundServiceRunning: Boolean = false,
    val lastRecovery: String? = null,
    val autoStartConfirmed: Boolean = false,
    val ocrSupportedOnDevice: Boolean = false,
    val ocrScreenshotCapable: Boolean = false,
    val writeSecureSettingsGranted: Boolean = false,
    val shizukuAvailability: ShizukuAvailability = ShizukuAvailability.NOT_INSTALLED,
    val selfHealInProgress: Boolean = false
) {
    val accessibilityReady: Boolean
        get() = accessibilityServiceAlive

    val notificationReady: Boolean
        get() = notificationAllowed && keepAliveNotificationEnabled && foregroundServiceRunning

    val readyCount: Int
        get() = listOf(
            accessibilityReady,
            batteryOptimizationIgnored,
            notificationReady,
            autoStartConfirmed
        ).count { it }

    val pendingCount: Int
        get() = 4 - readyCount
}

data class InstalledAppInfo(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean
)
