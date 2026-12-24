package com.qingping.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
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
import com.qingping.app.engine.executeClick
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.model.AppConfig
import com.qingping.app.model.BlockType
import com.qingping.app.ocr.AccessibilityScreenCapture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

class QingPingAccessibilityService : AccessibilityService() {

    private var matcher: SkipRuleMatcher? = null
    private var ocrCoordinator: OcrFallbackCoordinator? = null
    private var serviceScope: CoroutineScope? = null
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
        ocrCoordinator?.close()
        ocrCoordinator = OcrFallbackCoordinator(
            currentPackageProvider = { lastTrackedPackage },
            mainHandler = mainHandler
        )
        serviceScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope
        var previousConfig = repo.config.value
        scope.launch {
            repo.config.drop(1).collect { config ->
                val prev = previousConfig
                previousConfig = config
                val relevantChanged = config.masterEnabled != prev.masterEnabled ||
                    config.splashSkipEnabled != prev.splashSkipEnabled ||
                    config.mistapGuardEnabled != prev.mistapGuardEnabled ||
                    config.ocrFallbackEnabled != prev.ocrFallbackEnabled ||
                    config.ocrConsentAccepted != prev.ocrConsentAccepted
                if (!relevantChanged) return@collect
                if (!config.masterEnabled || (!config.splashSkipEnabled && !config.mistapGuardEnabled)) {
                    mistapJumpGuard.reset()
                    mainHandler.removeCallbacks(trailingScanRunnable)
                    ocrCoordinator?.onDisabled()
                    GuardianForegroundService.sync(this@QingPingAccessibilityService, allowStartNew = false)
                } else if (!isOcrFallbackActive(config)) {
                    ocrCoordinator?.onDisabled()
                }
            }
        }
        isScreenshotCapable = AccessibilityScreenCapture.isServiceScreenshotCapable(this)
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
            ocrCoordinator?.onDisabled()
            mainHandler.removeCallbacks(trailingScanRunnable)
            return
        }
        if (!isOcrFallbackActive(config)) {
            ocrCoordinator?.onDisabled()
        }

        val elapsedNow = SystemClock.elapsedRealtime()
        refreshDynamicPackages(force = false, elapsedNow = elapsedNow)

        // 用户下拉通知栏或进入最近任务时重置误触保护窗，防止主动点通知切应用被误拉回
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventPkg == "com.android.systemui"
        ) {
            mistapJumpGuard.onSystemUiInterrupt()
            ocrCoordinator?.onSessionInvalidated("system_ui")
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
        val packageChanged = activePkg != lastTrackedPackage
        if (packageChanged) {
            mainHandler.removeCallbacks(trailingScanRunnable)
            lastTrackedPackage = activePkg
        }

        if (isSystemSelection(activePkg)) {
            // Opening and returning from a system picker is one user action, not two ad launches.
            mistapJumpGuard.onSystemUiInterrupt()
            ocrCoordinator?.onSessionInvalidated("system_ui")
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
            ocrCoordinator?.onSessionInvalidated("mistap_pullback")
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
            ocrCoordinator?.onSessionInvalidated("ignored_pkg")
            recycleSingleLegacyNode(root)
            return
        }

        if (packageChanged && isOcrFallbackActive(config)) {
            if (mistapJumpGuard.isWithinSplashWindow(activePkg, elapsedNow)) {
                ocrCoordinator?.onPackageEntered(activePkg, elapsedNow)
            } else {
                ocrCoordinator?.onSessionInvalidated("pkg_changed_outside_window")
            }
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
        if (!config.masterEnabled || (!config.splashSkipEnabled && !config.mistapGuardEnabled)) {
            ocrCoordinator?.onDisabled()
            return
        }
        if (!isOcrFallbackActive(config)) {
            ocrCoordinator?.onDisabled()
        }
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
        if (!isScreenInteractive()) {
            ocrCoordinator?.onSessionInvalidated("screen_off")
            recycleSingleLegacyNode(root)
            return
        }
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
            val hasA11yAdEvidence = activeMatcher.hasLaunchAdEvidence(snapshotResult.nodes)
            val isAdAct = activeMatcher.isAdActivity(currentActivityName)
            if (config.mistapGuardEnabled && withinSplash)
                mistapJumpGuard.observeAd(pkg, elapsedNow, hasA11yAdEvidence || isAdAct)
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

            if (decision == MatchDecision.None) {
                val hasProtectedAccessibilityNode = snapshotResult.hasPasswordOrEditable ||
                    activeMatcher.hasProtectedAccessibilitySignal(snapshotResult.nodes)
                if (hasProtectedAccessibilityNode ||
                    activeMatcher.isSplashTemplateSafetyVetoed(pkg, snapshotResult.nodes, screenW, screenH)
                ) {
                    ocrCoordinator?.onLayer1SafetyVeto()
                } else if (isOcrFallbackActive(config) &&
                    AccessibilityScreenCapture.isDeviceSupported() &&
                    isScreenshotCapable &&
                    withinSplash &&
                    cooldownTracker.canTrigger("$pkg:${BlockType.SPLASH_SKIP.dbValue}", elapsedNow, 2_000L)
                ) {
                    ocrCoordinator?.maybeScheduleFallback(
                        service = this,
                        packageName = pkg,
                        activityName = currentActivityName,
                        elapsedNow = elapsedNow,
                        hasAccessibilityAdEvidence = hasA11yAdEvidence,
                        isAdActivity = isAdAct,
                        hasProtectedAccessibilityNode = false,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        onScreenshotCapableChanged = { capable -> isScreenshotCapable = capable },
                        onTapDecision = { sessionId, targetPkg, ocrDecision ->
                            handleOcrTapDecision(sessionId, targetPkg, ocrDecision)
                        }
                    )
                }
                return
            }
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
                }) {
                cooldownTracker.record(key, elapsedNow)
                if (type == BlockType.SPLASH_SKIP || type == BlockType.DIALOG_CANCEL) {
                    ocrCoordinator?.onLayer1Handled()
                }
            }
        } finally {
            snapshotResult.recycleLegacyNodes()
        }
    }

    override fun onInterrupt() {
        mainHandler.removeCallbacks(trailingScanRunnable)
        ocrCoordinator?.onSessionInvalidated("service_interrupt")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isScreenshotCapable = false
        _isRunning.value = false
        serviceScope?.cancel()
        serviceScope = null
        mainHandler.removeCallbacks(trailingScanRunnable)
        ocrCoordinator?.close()
        ocrCoordinator = null
        GuardianForegroundService.sync(this, allowStartNew = false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isScreenshotCapable = false
        _isRunning.value = false
        serviceScope?.cancel()
        serviceScope = null
        mainHandler.removeCallbacks(trailingScanRunnable)
        ocrCoordinator?.close()
        ocrCoordinator = null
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

    private fun handleOcrTapDecision(
        sessionId: Long,
        targetPackage: String,
        decision: OcrMatchDecision.TapTarget
    ) {
        val coordinator = ocrCoordinator ?: return
        val activeMatcher = matcher ?: run {
            coordinator.markTapResult(sessionId, false)
            return
        }
        val repo = QingPingApp.from(this).repository
        val config = repo.config.value

        // 1. Re-validate feature flags & consent
        if (!isOcrFallbackActive(config)) {
            coordinator.onDisabled()
            return
        }
        if (shouldSkipScanningPackage(targetPackage, config.whitelistPackages) || isSystemSelection(targetPackage)) {
            coordinator.onSessionInvalidated("ignored_pkg")
            return
        }

        // 2. Screen must still be interactive
        if (!isScreenInteractive()) {
            coordinator.onSessionInvalidated("screen_off")
            return
        }

        // 3. Re-validate session & foreground package
        val now = SystemClock.elapsedRealtime()
        if (!coordinator.isSessionStillValid(sessionId, lastTrackedPackage, now)) {
            coordinator.markTapResult(sessionId, false)
            return
        }

        // 4. Re-inspect fresh active window to guard against race with permission/payment/login dialogs
        val root = rootInActiveWindow
        if (root == null) {
            coordinator.markTapResult(sessionId, false)
            return
        }
        if (root.window?.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
            root.packageName?.toString() != targetPackage
        ) {
            recycleSingleLegacyNode(root)
            coordinator.markTapResult(sessionId, false)
            return
        }
        if (root.isPassword || root.isEditable) {
            recycleSingleLegacyNode(root)
            coordinator.onLayer1SafetyVeto()
            return
        }

        val (screenW, screenH) = getRealScreenSize()
        val fresh = AccessibilityNodeMapper.capture(root)
        val blockedByFreshTree = try {
            fresh.hasPasswordOrEditable ||
                activeMatcher.hasProtectedAccessibilitySignal(fresh.nodes) ||
                activeMatcher.isSplashTemplateSafetyVetoed(targetPackage, fresh.nodes, screenW, screenH)
        } finally {
            fresh.recycleLegacyNodes()
        }
        if (blockedByFreshTree) {
            coordinator.onLayer1SafetyVeto()
            return
        }

        // 5. Enforce shared splash cooldown & screen bounds
        val splashCooldownKey = "$targetPackage:${BlockType.SPLASH_SKIP.dbValue}"
        if (!cooldownTracker.canTrigger(splashCooldownKey, now, 2_000L)) {
            coordinator.markTapResult(sessionId, false)
            return
        }
        if (decision.tapX !in 1 until screenW || decision.tapY !in 1 until screenH) {
            coordinator.markTapResult(sessionId, false)
            return
        }

        // 6. Dispatch tap gesture and record stats only upon gesture completion
        val submitted = dispatchTapGesture(
            x = decision.tapX,
            y = decision.tapY,
            done = {
                repo.recordBlockAsync(
                    packageName = targetPackage,
                    blockType = BlockType.OCR_SPLASH_SKIP,
                    ruleLabel = decision.ruleLabel,
                    timestampMs = System.currentTimeMillis()
                ) {
                    GuardianForegroundService.sync(this, allowStartNew = false)
                }
                showSubtleToast("已执行本地OCR跳过", config.toastFeedbackEnabled)
                coordinator.markTapResult(sessionId, true)
            },
            onCancel = {
                coordinator.markTapResult(sessionId, false)
            }
        )
        if (submitted) {
            cooldownTracker.record(splashCooldownKey, now)
        } else {
            coordinator.markTapResult(sessionId, false)
        }
    }

    private fun isOcrFallbackActive(config: AppConfig): Boolean {
        return config.masterEnabled &&
            config.splashSkipEnabled &&
            config.ocrFallbackEnabled &&
            config.ocrConsentAccepted
    }

    private fun isScreenInteractive(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isInteractive
    }

    private fun dispatchTapGesture(
        x: Int,
        y: Int,
        done: () -> Unit,
        onCancel: (() -> Unit)? = null
    ): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val result = com.qingping.app.engine.ActionCompletion(done)
        var settled = false
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (settled) return
                settled = true
                result.finish(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (settled) return
                settled = true
                result.finish(false)
                onCancel?.invoke()
            }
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

        private val _isScreenshotCapable = MutableStateFlow(false)
        val screenshotCapableFlow: StateFlow<Boolean> = _isScreenshotCapable.asStateFlow()

        var isScreenshotCapable: Boolean
            get() = _isScreenshotCapable.value
            internal set(value) {
                _isScreenshotCapable.value = value
            }
    }
}
