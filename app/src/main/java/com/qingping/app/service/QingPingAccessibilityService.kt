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
import com.qingping.app.engine.executeClick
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
        if (!config.masterEnabled || (!config.splashSkipEnabled && !config.mistapGuardEnabled)) {
            mistapJumpGuard.reset()
            mainHandler.removeCallbacks(trailingScanRunnable)
            return
        }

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
                    ruleLabel = "开屏广告跨应用拉回",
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
        if (!config.masterEnabled || (!config.splashSkipEnabled && !config.mistapGuardEnabled)) return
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
        val withinSplash = mistapJumpGuard.isWithinSplashWindow(pkg, elapsedNow)
        val withinDialog = mistapJumpGuard.isWithinDialogWindow(pkg, elapsedNow, config.mistapWindowSeconds)
        if ((!config.splashSkipEnabled || (!withinSplash && !activeMatcher.isAdActivity(currentActivityName))) &&
            (!config.mistapGuardEnabled || (!withinSplash && !withinDialog))) {
            recycleSingleLegacyNode(root)
            return
        }
        val snapshotResult = AccessibilityNodeMapper.capture(root)
        try {
            val (screenW, screenH) = getRealScreenSize()
            if (config.mistapGuardEnabled && withinSplash)
                mistapJumpGuard.observeAd(pkg, elapsedNow, activeMatcher.hasLaunchAdEvidence(snapshotResult.nodes) || activeMatcher.isAdActivity(currentActivityName))
            val decision = activeMatcher.findMatch(
                packageName = pkg,
                activityName = currentActivityName,
                nodes = snapshotResult.nodes,
                screenWidth = screenW,
                screenHeight = screenH,
                splashSkipEnabled = config.splashSkipEnabled,
                mistapGuardEnabled = config.mistapGuardEnabled,
                withinSplashWindow = withinSplash,
                withinMistapDialogWindow = withinDialog
            )

            if (decision == MatchDecision.None) return
            val type: BlockType
            val label: String
            val perform: ((() -> Unit)) -> Boolean
            when (decision) {
                is MatchDecision.ClickNode -> {
                    type = decision.blockType
                    label = decision.ruleLabel
                    val node = snapshotResult.rawNodes.getOrNull(decision.nodeIndex)
                    perform = { done -> decision.executeClick(
                        verifiedSemanticClick = { clickCurrentSemanticNode(pkg, node, activeMatcher, decision.ruleLabel) },
                        legacyClick = { performClickOrGesture(node, decision.bounds.centerX, decision.bounds.centerY,
                            screenW, screenH, done) }, onSemanticSuccess = done) }
                }
                is MatchDecision.TapNormalized -> {
                    type = decision.blockType
                    label = decision.ruleLabel
                    val x = (decision.xRatio * screenW).toInt()
                    val y = (decision.yRatio * screenH).toInt()
                    perform = { done -> x in 1 until screenW && y in 1 until screenH && dispatchTapGesture(x, y, done) }
                }
                MatchDecision.None -> return
            }
            val key = "$pkg:${type.dbValue}"
            val cooldown = if (decision is MatchDecision.TapNormalized) 2_000L else 1_500L
            if (!cooldownTracker.canTrigger(key, elapsedNow, cooldown)) return
            if (perform {
                    repo.recordBlockAsync(pkg, type, label, timestampMs = System.currentTimeMillis()) {
                        GuardianForegroundService.sync(this, allowStartNew = false)
                    }
                    val tip = if (type == BlockType.DIALOG_CANCEL) "已执行取消跳转" else "已执行跳过操作"
                    showSubtleToast(tip, config.toastFeedbackEnabled)
                }) cooldownTracker.record(key, elapsedNow)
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

    // Re-match the current window. A stale node may have been recycled into the VIP or ordinary UI.
    private fun clickCurrentSemanticNode(pkg: String, original: AccessibilityNodeInfo?, matcher: SkipRuleMatcher, ruleLabel: String): Boolean {
        if (original == null || !mistapJumpGuard.isWithinSplashWindow(pkg, SystemClock.elapsedRealtime())) return false
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != pkg || root.windowId != original.windowId ||
            root.window?.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
            recycleSingleLegacyNode(root)
            return false
        }
        val fresh = AccessibilityNodeMapper.capture(root)
        try {
            val (w, h) = getRealScreenSize()
            val verified = matcher.findMatch(pkg, currentActivityName, fresh.nodes, w, h,
                splashSkipEnabled = true, mistapGuardEnabled = false, withinSplashWindow = true) as? MatchDecision.ClickNode
                ?: return false
            if (!verified.semanticOnly || verified.ruleLabel != ruleLabel) return false
            val target = fresh.rawNodes.getOrNull(verified.nodeIndex) ?: return false
            return target == original && target.isVisibleToUser && target.isEnabled && target.isClickable &&
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } finally {
            fresh.recycleLegacyNodes()
        }
    }

    private fun performClickOrGesture(
        node: AccessibilityNodeInfo?,
        centerX: Int,
        centerY: Int,
        screenW: Int,
        screenH: Int,
        done: () -> Unit
    ): Boolean {
        if (node != null && node.isClickable) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                done()
                return true
            }
        }
        return if (centerX in 1 until screenW && centerY in 1 until screenH) {
            dispatchTapGesture(centerX, centerY, done)
        } else {
            false
        }
    }

    private fun dispatchTapGesture(x: Int, y: Int, done: () -> Unit): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val result = com.qingping.app.engine.ActionCompletion(done)
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = result.finish(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = result.finish(false)
        }, mainHandler)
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
