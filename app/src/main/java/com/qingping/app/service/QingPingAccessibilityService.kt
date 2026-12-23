package com.qingping.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import com.qingping.app.QingPingApp
import com.qingping.app.engine.AccessibilityNodeMapper
import com.qingping.app.engine.CooldownTracker
import com.qingping.app.engine.MatchDecision
import com.qingping.app.engine.MisTapJumpGuard
import com.qingping.app.engine.PullbackDecision
import com.qingping.app.engine.SkipRuleMatcher
import com.qingping.app.model.BlockType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class QingPingAccessibilityService : AccessibilityService() {

    private var matcher: SkipRuleMatcher? = null
    private val cooldownTracker = CooldownTracker(defaultCooldownMs = 1_500L)
    private val mistapJumpGuard = MisTapJumpGuard(pullbackCooldownMs = 5_000L, splashWindowMs = 7_000L)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var currentActivityName: String? = null

    @Volatile
    private var lastTrackedPackage: String? = null

    @Volatile
    private var lastContentScanElapsedMs: Long = 0L

    @Volatile
    private var lastEnvRefreshElapsedMs: Long = 0L

    private var pickerComponents: Set<android.content.ComponentName> = emptySet()
    private var lastActivityPackage: String? = null
    private var launcherPackages: Set<String> = emptySet()
    private var imePackages: Set<String> = emptySet()

    private val trailingScanRunnable = Runnable {
        val pkg = lastTrackedPackage ?: return@Runnable
        scanActiveWindow(pkg, SystemClock.elapsedRealtime())
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val repo = QingPingApp.from(this).repository
        matcher = SkipRuleMatcher(repo.ruleConfig)
        refreshDynamicPackages(force = true)
        _isRunning.value = true
        GuardianForegroundService.sync(this, allowStartNew = true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val activeMatcher = matcher ?: return
        val eventPkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        val repo = QingPingApp.from(this).repository
        val config = repo.config.value
        if (!config.masterEnabled) return

        val elapsedNow = SystemClock.elapsedRealtime()
        refreshDynamicPackages(force = false, elapsedNow = elapsedNow)

        // 用户下拉通知栏或进入最近任务时重置误触保护窗，防止主动点通知切应用被误拉回
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventPkg == "com.android.systemui"
        ) {
            mistapJumpGuard.onSystemUiInterrupt()
            return
        }

        val root = rootInActiveWindow
        if (root == null) {
            // 仅在窗口切换事件且无根窗口时做兜底处理，避免内容变化事件用后台包名干扰上下文
            return
        }

        // 只处理真实应用窗口，忽略输入法、系统浮层和辅助覆盖层
        val windowType = root.window?.type
        if (windowType != null && windowType != AccessibilityWindowInfo.TYPE_APPLICATION) {
            recycleSingleLegacyNode(root)
            return
        }

        val activePkg = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: eventPkg

        if (activePkg != lastActivityPackage) {
            currentActivityName = null
            lastActivityPackage = activePkg
        }
        if (eventPkg == activePkg && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val clsName = event.className?.toString()
            if (!clsName.isNullOrBlank() &&
                !clsName.contains("Toast", ignoreCase = true) &&
                !clsName.contains("Dialog", ignoreCase = true) &&
                !clsName.startsWith("android.widget.")
            ) {
                currentActivityName = clsName
            }
        }

        // 切到新包时取消上个包的延迟扫描
        if (activePkg != lastTrackedPackage) {
            mainHandler.removeCallbacks(trailingScanRunnable)
            lastTrackedPackage = activePkg
        }

        if (isSystemSelection(activePkg)) {
            // Opening and returning from a system picker is one user action, not two ad launches.
            mistapJumpGuard.onSystemUiInterrupt()
            recycleSingleLegacyNode(root)
            return
        }

        // 误触跳转保护检测（单调时钟）
        val pullback = mistapJumpGuard.onForegroundPackageChanged(
            newPackage = activePkg,
            elapsedNowMs = elapsedNow,
            config = config,
            safeBridgePackages = repo.ruleConfig.defaultSafeBridgePackages,
            launcherPackages = launcherPackages,
            imePackages = imePackages
        )
        if (pullback is PullbackDecision.PullBack) {
            recycleSingleLegacyNode(root)
            val ok = performGlobalAction(GLOBAL_ACTION_BACK)
            if (ok) {
                val targetLabel = repo.appResolver.resolveAppName(pullback.targetPackage)
                repo.recordBlockAsync(
                    packageName = pullback.sourcePackage,
                    blockType = BlockType.MISTAP_PULLBACK,
                    ruleLabel = "误触跳转拉回 · 拦截前往 $targetLabel",
                    targetPackage = pullback.targetPackage,
                    timestampMs = System.currentTimeMillis()
                ) {
                    GuardianForegroundService.sync(this, allowStartNew = false)
                }
                showSubtleToast("已拦截误触跳转（$targetLabel）", config.toastFeedbackEnabled)
            }
            return
        }

        if (shouldSkipScanningPackage(activePkg, config.whitelistPackages)) {
            recycleSingleLegacyNode(root)
            return
        }

        // 仅对连续的内容刷新事件节流；窗口首次切换绝不压制后续广告 SDK 渲染出来的“跳过”按钮
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (elapsedNow - lastContentScanElapsedMs < 110L) {
                mainHandler.removeCallbacks(trailingScanRunnable)
                mainHandler.postDelayed(trailingScanRunnable, 110L)
                recycleSingleLegacyNode(root)
                return
            }
            lastContentScanElapsedMs = elapsedNow
        }

        scanNodeTree(root, activePkg, elapsedNow, activeMatcher)
    }

    private fun scanActiveWindow(expectedPkg: String, elapsedNow: Long) {
        val activeMatcher = matcher ?: return
        val repo = QingPingApp.from(this).repository
        val config = repo.config.value
        if (!config.masterEnabled) return
        val root = rootInActiveWindow ?: return
        val activePkg = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: expectedPkg
        if (activePkg != expectedPkg || isSystemSelection(activePkg) || shouldSkipScanningPackage(activePkg, config.whitelistPackages)) {
            recycleSingleLegacyNode(root)
            return
        }
        lastContentScanElapsedMs = elapsedNow
        scanNodeTree(root, activePkg, elapsedNow, activeMatcher)
    }

    private fun scanNodeTree(
        root: AccessibilityNodeInfo,
        pkg: String,
        elapsedNow: Long,
        activeMatcher: SkipRuleMatcher
    ) {
        val repo = QingPingApp.from(this).repository
        val config = repo.config.value
        val snapshotResult = AccessibilityNodeMapper.capture(root)
        try {
            val (screenW, screenH) = getRealScreenSize()
            mistapJumpGuard.observeAd(pkg, elapsedNow, activeMatcher.hasLaunchAdEvidence(snapshotResult.nodes))
            val decision = activeMatcher.findMatch(
                packageName = pkg,
                activityName = currentActivityName,
                nodes = snapshotResult.nodes,
                screenWidth = screenW,
                screenHeight = screenH,
                splashSkipEnabled = config.splashSkipEnabled,
                mistapGuardEnabled = config.mistapGuardEnabled,
                withinSplashWindow = mistapJumpGuard.isWithinSplashWindow(pkg, elapsedNow),
                withinMistapDialogWindow = mistapJumpGuard.isWithinDialogWindow(
                    pkg,
                    elapsedNow,
                    config.mistapWindowSeconds
                )
            )

            when (decision) {
                is MatchDecision.ClickNode -> {
                    val cooldownKey = "$pkg:${decision.blockType.dbValue}"
                    if (!cooldownTracker.canTrigger(cooldownKey, elapsedNow)) return

                    val targetNode = snapshotResult.rawNodes.getOrNull(decision.nodeIndex)
                    val clicked = performClickOrGesture(
                        node = targetNode,
                        centerX = decision.bounds.centerX,
                        centerY = decision.bounds.centerY,
                        screenW = screenW,
                        screenH = screenH
                    )
                    if (clicked) {
                        cooldownTracker.record(cooldownKey, elapsedNow)
                        repo.recordBlockAsync(
                            packageName = pkg,
                            blockType = decision.blockType,
                            ruleLabel = decision.ruleLabel,
                            timestampMs = System.currentTimeMillis()
                        ) {
                            GuardianForegroundService.sync(this, allowStartNew = false)
                        }
                        val tip = if (decision.blockType == BlockType.DIALOG_CANCEL) {
                            "已拦截外部跳转弹窗"
                        } else {
                            "已跳过开屏广告"
                        }
                        showSubtleToast(tip, config.toastFeedbackEnabled)
                    }
                }

                is MatchDecision.TapNormalized -> {
                    val cooldownKey = "$pkg:${decision.blockType.dbValue}:tap"
                    if (!cooldownTracker.canTrigger(cooldownKey, elapsedNow, cooldownMs = 2_000L)) return
                    val x = (decision.xRatio * screenW).toInt()
                    val y = (decision.yRatio * screenH).toInt()
                    val tapped = if (x in 1 until screenW && y in 1 until screenH) {
                        dispatchTapGesture(x, y)
                    } else {
                        false
                    }
                    if (tapped) {
                        cooldownTracker.record(cooldownKey, elapsedNow)
                        repo.recordBlockAsync(
                            packageName = pkg,
                            blockType = decision.blockType,
                            ruleLabel = decision.ruleLabel,
                            timestampMs = System.currentTimeMillis()
                        ) {
                            GuardianForegroundService.sync(this, allowStartNew = false)
                        }
                        showSubtleToast("已跳过开屏广告", config.toastFeedbackEnabled)
                    }
                }

                MatchDecision.None -> Unit
            }
        } finally {
            snapshotResult.recycleLegacyNodes()
        }
    }

    override fun onInterrupt() {
        mainHandler.removeCallbacks(trailingScanRunnable)
    }

    override fun onDestroy() {
        _isRunning.value = false
        mainHandler.removeCallbacks(trailingScanRunnable)
        mistapJumpGuard.reset()
        cooldownTracker.clear()
        // 不再在无障碍关闭后从后台新起前台服务，仅在运行中时原地刷新提示
        GuardianForegroundService.sync(this, allowStartNew = false)
        super.onDestroy()
    }

    private fun shouldSkipScanningPackage(pkg: String, whitelist: Set<String>): Boolean {
        if (pkg == applicationContext.packageName) return true
        if (pkg in whitelist || pkg in launcherPackages || pkg in imePackages) return true
        return pkg == "com.android.systemui" ||
            pkg == "com.android.settings" ||
            pkg == "com.android.intentresolver" ||
            pkg.contains("permissioncontroller", ignoreCase = true) ||
            pkg.contains("packageinstaller", ignoreCase = true)
    }

    private fun refreshDynamicPackages(force: Boolean, elapsedNow: Long = SystemClock.elapsedRealtime()) {
        if (!force && (elapsedNow - lastEnvRefreshElapsedMs) < 60_000L) return
        lastEnvRefreshElapsedMs = elapsedNow
        val resolver = QingPingApp.from(this).repository.appResolver
        launcherPackages = resolver.resolveLauncherPackages()
        imePackages = resolver.resolveEnabledImePackages()
        pickerComponents = resolver.resolveSystemPickers()
    }

    private fun isSystemSelection(pkg: String): Boolean {
        val cls = currentActivityName
        // Some OS versions deliver a sheet/content event before its activity name.
        // Package-only fallback is limited to dedicated platform picker processes verified by PackageManager.
        return pickerComponents.any { it.packageName == pkg && (it.className == cls ||
            pkg in setOf("com.android.documentsui", "com.google.android.documentsui",
                "com.android.providers.media.module", "com.google.android.providers.media.module")) }
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        @Suppress("DEPRECATION")
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(metrics)
        return if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            metrics.widthPixels to metrics.heightPixels
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun performClickOrGesture(
        node: AccessibilityNodeInfo?,
        centerX: Int,
        centerY: Int,
        screenW: Int,
        screenH: Int
    ): Boolean {
        if (node != null && node.isClickable) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        return if (centerX in 1 until screenW && centerY in 1 until screenH) {
            dispatchTapGesture(centerX, centerY)
        } else {
            false
        }
    }

    private fun dispatchTapGesture(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun recycleSingleLegacyNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun showSubtleToast(message: String, enabled: Boolean) {
        if (!enabled) return
        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
