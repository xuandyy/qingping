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
 * 开屏保护窗防误触跳转引擎：
 * 当用户刚打开应用 A 的前 N 秒（默认 4 秒）内，界面突然被广告拉往非白名单第三方应用 B 时，
 * 触发自动返回并把拦截次数记在来源应用 A 下；带有防死循环冷却和桌面/系统应用放行机制。
 */
class MisTapJumpGuard(
    private val pullbackCooldownMs: Long = 5_000L
) {
    private var currentForegroundPackage: String? = null
    private var currentEnteredAtMs: Long = 0L
    private var lastPullbackAtMs: Long = 0L

    @Synchronized
    fun onForegroundPackageChanged(
        newPackage: String,
        nowMs: Long,
        config: AppConfig,
        safeBridgePackages: Set<String>,
        launcherPackages: Set<String>
    ): PullbackDecision {
        if (newPackage.isBlank()) return PullbackDecision.Allow

        // 回到桌面说明用户主动切出，重置来源上下文
        if (newPackage in launcherPackages) {
            currentForegroundPackage = null
            currentEnteredAtMs = 0L
            return PullbackDecision.Allow
        }

        // 忽略系统输入法、系统界面与权限弹窗等瞬时窗口，避免覆盖来源应用上下文
        if (newPackage == "com.android.systemui" ||
            newPackage.contains("inputmethod", ignoreCase = true) ||
            newPackage.contains("permissioncontroller", ignoreCase = true)
        ) {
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
            previousEnteredAt > 0L &&
            previousPkg !in safeBridgePackages &&
            previousPkg !in config.whitelistPackages &&
            newPackage !in safeBridgePackages &&
            newPackage !in config.whitelistPackages &&
            (nowMs - lastPullbackAtMs) >= pullbackCooldownMs

        if (canCheckPullback) {
            val elapsedMs = nowMs - previousEnteredAt
            val windowMs = config.mistapWindowSeconds.coerceIn(2, 8) * 1_000L
            if (elapsedMs in 1..windowMs) {
                lastPullbackAtMs = nowMs
                // 保持来源应用记录，避免拉回后立刻再次误判
                currentEnteredAtMs = 0L
                return PullbackDecision.PullBack(
                    sourcePackage = previousPkg,
                    targetPackage = newPackage,
                    elapsedMs = elapsedMs
                )
            }
        }

        currentForegroundPackage = newPackage
        currentEnteredAtMs = nowMs
        return PullbackDecision.Allow
    }

    @Synchronized
    fun reset() {
        currentForegroundPackage = null
        currentEnteredAtMs = 0L
        lastPullbackAtMs = 0L
    }
}
