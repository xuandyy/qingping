package com.qingping.app.engine

import com.qingping.app.model.AppConfig

sealed interface PullbackDecision {
    data class PullBack(
        val sourcePackage: String,
        val targetPackage: String,
        val elapsedMs: Long
    ) : PullbackDecision

    data object Allow : PullbackDecision
}

/**
 * 开屏保护窗防误触跳转引擎（使用单调时钟 elapsedRealtime，免疫系统时间回拨）：
 * - 追踪当前前台应用与进入时刻，同时为开屏跳过引擎提供“是否处于启动保护窗内”判断。
 * - 当用户刚打开应用 A 的前 N 秒（默认 4 秒）内，界面突然被广告拉往非白名单/非安全应用 B 时，
 *   触发自动返回并记在来源应用 A 下；用户切到桌面、通知栏或最近任务时自动重置上下文避免误伤。
 */
class MisTapJumpGuard(
    private val pullbackCooldownMs: Long = 5_000L,
    private val splashWindowMs: Long = 7_000L
) {
    private var currentForegroundPackage: String? = null
    private var currentEnteredAtMs: Long = 0L
    private var advertisedSource: String? = null
    private var scopedAttempted = false
    private var lastPullbackAtMs: Long = Long.MIN_VALUE / 2

    @Synchronized
    fun onForegroundPackageChanged(
        newPackage: String,
        elapsedNowMs: Long,
        config: AppConfig,
        safeBridgePackages: Set<String>,
        launcherPackages: Set<String>,
        imePackages: Set<String> = emptySet()
    ): PullbackDecision {
        if (newPackage.isBlank()) return PullbackDecision.Allow

        // 回到桌面说明用户主动切出，重置来源上下文
        if (newPackage in launcherPackages) {
            advertisedSource = null
            currentForegroundPackage = null
            currentEnteredAtMs = 0L
            return PullbackDecision.Allow
        }

        // 忽略输入法、权限弹窗、系统意图选择器等瞬时窗口，不覆盖来源应用上下文
        if (isTransientSystemPackage(newPackage, imePackages)) {
            return PullbackDecision.Allow
        }

        val previousPkg = currentForegroundPackage
        val previousEnteredAt = currentEnteredAtMs

        if (previousPkg == newPackage) {
            return PullbackDecision.Allow
        }

        val canCheckPullback = config.masterEnabled &&
            config.mistapGuardEnabled &&
            previousPkg != null &&
            advertisedSource == previousPkg &&
            previousEnteredAt > 0L &&
            previousPkg !in safeBridgePackages &&
            previousPkg !in config.whitelistPackages &&
            newPackage !in safeBridgePackages &&
            newPackage !in config.whitelistPackages &&
            (elapsedNowMs - lastPullbackAtMs) >= pullbackCooldownMs

        if (canCheckPullback) {
            val elapsedMs = elapsedNowMs - previousEnteredAt
            val windowMs = config.mistapWindowSeconds.coerceIn(2, 8) * 1_000L
            if (elapsedMs in 0L..windowMs) {
                lastPullbackAtMs = elapsedNowMs
                // 清空进入时间，避免拉回后立刻再次误判
                currentEnteredAtMs = 0L
                advertisedSource = null
                return PullbackDecision.PullBack(
                    sourcePackage = previousPkg,
                    targetPackage = newPackage,
                    elapsedMs = elapsedMs
                )
            }
        }

        advertisedSource = null
        currentForegroundPackage = newPackage
        currentEnteredAtMs = elapsedNowMs
        scopedAttempted = false
        return PullbackDecision.Allow
    }

    // A package switch alone is not evidence of an ad. No text or screen snapshot is retained.
    @Synchronized
    fun observeAd(packageName: String, nowMs: Long, evidence: Boolean) {
        if (currentForegroundPackage == packageName && isWithinSplashWindow(packageName, nowMs)) {
            advertisedSource = if (evidence) packageName else null
        }
    }

    /** 系统下拉通知栏或最近任务切换出现时重置误触上下文，避免用户主动点通知被误拉回 */
    @Synchronized
    fun onSystemUiInterrupt() {
        advertisedSource = null
        currentEnteredAtMs = 0L
    }

    @Synchronized
    fun isWithinSplashWindow(packageName: String, elapsedNowMs: Long): Boolean {
        val fg = currentForegroundPackage ?: return false
        if (fg != packageName || currentEnteredAtMs <= 0L) return false
        val elapsed = elapsedNowMs - currentEnteredAtMs
        return elapsed in 0L..splashWindowMs
    }

    @Synchronized
    fun canTryScopedRule(packageName: String, elapsedNowMs: Long): Boolean =
        !scopedAttempted && isWithinSplashWindow(packageName, elapsedNowMs)

    @Synchronized
    fun reserveScopedAttempt(packageName: String, elapsedNowMs: Long): Boolean {
        if (!canTryScopedRule(packageName, elapsedNowMs)) return false
        scopedAttempted = true
        return true
    }

    @Synchronized
    fun isWithinDialogWindow(packageName: String, elapsedNowMs: Long, mistapWindowSeconds: Int): Boolean {
        val fg = currentForegroundPackage ?: return false
        if (fg != packageName || currentEnteredAtMs <= 0L) return false
        val windowMs = (mistapWindowSeconds.coerceIn(2, 8) + 2) * 1_000L
        val elapsed = elapsedNowMs - currentEnteredAtMs
        return elapsed in 0L..windowMs
    }

    @Synchronized
    fun reset() {
        advertisedSource = null
        currentForegroundPackage = null
        currentEnteredAtMs = 0L
        lastPullbackAtMs = Long.MIN_VALUE / 2
    }

    private fun isTransientSystemPackage(pkg: String, imePackages: Set<String>): Boolean {
        if (pkg in imePackages) return true
        return pkg == "com.android.systemui" ||
            pkg == "android" ||
            pkg == "com.android.intentresolver" ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("permissioncontroller", ignoreCase = true) ||
            pkg == "com.tencent.wetype" ||
            pkg == "com.baidu.input" ||
            pkg == "com.baidu.input_huawei" ||
            pkg == "com.samsung.android.honeyboard"
    }
}
