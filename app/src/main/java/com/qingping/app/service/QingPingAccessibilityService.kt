package com.qingping.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import com.qingping.app.engine.ActionOutcomeVerifier
import com.qingping.app.engine.CooldownTracker
import com.qingping.app.engine.ImageViewerContextDetector
import com.qingping.app.engine.MatchDecision
import com.qingping.app.engine.MisTapJumpGuard
import com.qingping.app.engine.NoEffectEscalationDirective
import com.qingping.app.engine.NoEffectGestureEscalationTracker
import com.qingping.app.engine.PendingActionSnapshot
import com.qingping.app.engine.PostActionObservation
import com.qingping.app.engine.PullbackDecision
import com.qingping.app.engine.SessionTrigger
import com.qingping.app.engine.SkipRuleMatcher
import com.qingping.app.engine.UiRect
import com.qingping.app.engine.VerificationResult
import com.qingping.app.engine.WarmResumeAndMiniProgramTracker
import com.qingping.app.engine.executeClick
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.model.AppConfig
import com.qingping.app.model.BlockType
import com.qingping.app.model.RuleSource
import com.qingping.app.model.VerificationOutcome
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
import java.util.concurrent.atomic.AtomicLong

internal enum class ServiceInitOutcome {
    ALREADY_INITIALIZED,
    INITIALIZED_FROM_CONNECT,
    INITIALIZED_FROM_EVENT_FALLBACK
}

/**
 * Pure-Kotlin idempotent initialization gate so HyperOS / OEM devices that deliver
 * AccessibilityEvents without invoking onServiceConnected() still initialize cleanly once,
 * and can re-initialize after unbind/destroy reset.
 */
internal class ServiceInitGate {
    @Volatile
    private var initialized: Boolean = false

    val isInitialized: Boolean
        get() = initialized

    @Synchronized
    fun ensureInitialized(
        fromServiceConnected: Boolean,
        onInitialize: (isFallback: Boolean) -> Unit
    ): ServiceInitOutcome {
        if (initialized) return ServiceInitOutcome.ALREADY_INITIALIZED
        val isFallback = !fromServiceConnected
        onInitialize(isFallback)
        initialized = true
        return if (isFallback) {
            ServiceInitOutcome.INITIALIZED_FROM_EVENT_FALLBACK
        } else {
            ServiceInitOutcome.INITIALIZED_FROM_CONNECT
        }
    }

    @Synchronized
    fun reset() {
        initialized = false
    }
}

class QingPingAccessibilityService : AccessibilityService() {

    private val initGate = ServiceInitGate()

    @Volatile
    private var matcher: SkipRuleMatcher? = null
    private var ocrCoordinator: OcrFallbackCoordinator? = null
    private var serviceScope: CoroutineScope? = null
    private val cooldownTracker = CooldownTracker(defaultCooldownMs = 1_500L)
    private val mistapJumpGuard = MisTapJumpGuard(pullbackCooldownMs = 5_000L, splashWindowMs = 9_500L)
    private val warmResumeTracker = WarmResumeAndMiniProgramTracker()
    private val noEffectEscalationTracker = NoEffectGestureEscalationTracker()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val verificationActionCounter = AtomicLong(0L)
    private val verificationLock = Any()
    private var pendingVerification: PendingActionSnapshot? = null
    private var pendingVerifyRunnable: Runnable? = null
    private var pendingOcrSessionId: Long? = null

    private var screenReceiverRegistered: Boolean = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val now = SystemClock.elapsedRealtime()
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    scopedWindowActivity = null
                    warmResumeTracker.onScreenOff(now)
                    mistapJumpGuard.onSystemUiInterrupt()
                    noEffectEscalationTracker.clear()
                    ocrCoordinator?.onSessionInvalidated("screen_off")
                    cancelPendingVerification(settleAsUnverified = true, reasonCode = "screen_off")
                }

                Intent.ACTION_USER_PRESENT -> {
                    warmResumeTracker.onScreenUnlocked(now)
                }
            }
        }
    }

    @Volatile
    private var currentActivityName: String? = null
    private var scopedWindowActivity: String? = null
    private var scopedWindowId: Int = -1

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
        ensureRuntimeInitialized(fromServiceConnected = true)
    }

    internal fun ensureRuntimeInitialized(fromServiceConnected: Boolean) {
        initGate.ensureInitialized(fromServiceConnected) { isFallback ->
            val repo = QingPingApp.from(this).repository
            matcher = SkipRuleMatcher(repo.ruleConfig)
            ocrCoordinator?.close()
            ocrCoordinator = OcrFallbackCoordinator(
                currentPackageProvider = { lastTrackedPackage },
                mainHandler = mainHandler,
                onDiagnostic = { pkg, act, stage, outcome, reason ->
                    repo.recordDiagnosticAsync(
                        packageName = pkg,
                        activityName = act,
                        stage = stage,
                        outcomeCode = outcome,
                        reasonCode = reason
                    )
                }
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
                        config.ocrConsentAccepted != prev.ocrConsentAccepted ||
                        config.warmResumeSkipEnabled != prev.warmResumeSkipEnabled ||
                        config.miniProgramOcrEnabled != prev.miniProgramOcrEnabled
                    if (!relevantChanged) return@collect
                    if (!config.masterEnabled || (!config.splashSkipEnabled && !config.mistapGuardEnabled)) {
                        scopedWindowActivity = null
                        mistapJumpGuard.reset()
                        warmResumeTracker.reset()
                        noEffectEscalationTracker.clear()
                        cancelPendingVerification(settleAsUnverified = true, reasonCode = "protection_disabled")
                        mainHandler.removeCallbacks(trailingScanRunnable)
                        ocrCoordinator?.onDisabled()
                        GuardianForegroundService.sync(this@QingPingAccessibilityService, allowStartNew = false)
                    } else if (!isOcrFallbackActive(config)) {
                        ocrCoordinator?.onDisabled()
                    }
                }
            }
            scope.launch {
                repo.mergedRuleState.drop(1).collect { state ->
                    matcher = SkipRuleMatcher(state.effectiveConfig)
                }
            }
            registerScreenStateReceiver()
            isScreenshotCapable = AccessibilityScreenCapture.isServiceScreenshotCapable(this)
            refreshDynamicPackages(force = true)
            _isRunning.value = true
            GuardianForegroundService.sync(this, allowStartNew = true)
            if (isFallback) {
                repo.recordDiagnosticAsync(
                    packageName = applicationContext.packageName,
                    activityName = null,
                    stage = "SERVICE_INIT",
                    outcomeCode = "FALLBACK_INIT",
                    reasonCode = "initialized_from_event"
                )
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        ensureRuntimeInitialized(fromServiceConnected = false)
        val activeMatcher = matcher ?: return
        val eventPkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        val repo = QingPingApp.from(this).repository
        val config = repo.config.value
        if (!config.masterEnabled || (!config.splashSkipEnabled && !config.mistapGuardEnabled)) {
            scopedWindowActivity = null
            mistapJumpGuard.reset()
            warmResumeTracker.reset()
            noEffectEscalationTracker.clear()
            cancelPendingVerification(settleAsUnverified = true, reasonCode = "protection_disabled")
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
            scopedWindowActivity = null
            mistapJumpGuard.onSystemUiInterrupt()
            warmResumeTracker.onSystemUiInterrupt(elapsedNow)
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

        if (activePkg != lastActivityPackage || scopedWindowId != root.windowId) {
            scopedWindowActivity = null
        }
        if (activePkg != lastActivityPackage) {
            currentActivityName = null
            lastActivityPackage = activePkg
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (eventPkg == activePkg) {
                val clsName = event.className?.toString()
                scopedWindowActivity = clsName?.takeIf {
                    event.windowId == root.windowId &&
                        windowType == AccessibilityWindowInfo.TYPE_APPLICATION
                }
                scopedWindowId = root.windowId
                if (!clsName.isNullOrBlank() &&
                    !clsName.contains("Toast", ignoreCase = true) &&
                    !clsName.contains("Dialog", ignoreCase = true) &&
                    !clsName.startsWith("android.widget.")
                ) {
                    currentActivityName = clsName
                }
            } else if (event.windowId == root.windowId) {
                scopedWindowActivity = null
            }
        }

        // 切到新包时取消上个包的延迟扫描
        val previousPkg = lastTrackedPackage
        val packageChanged = activePkg != previousPkg
        if (packageChanged) {
            mainHandler.removeCallbacks(trailingScanRunnable)
            previousPkg?.let { noEffectEscalationTracker.clearPackage(it) }
            noEffectEscalationTracker.clearPackage(activePkg)
            lastTrackedPackage = activePkg
        }

        if (isSystemSelection(activePkg)) {
            // Opening and returning from a system picker is one user action, not two ad launches.
            mistapJumpGuard.onSystemUiInterrupt()
            warmResumeTracker.onSystemPickerObserved(elapsedNow)
            ocrCoordinator?.onSessionInvalidated("system_ui")
            recycleSingleLegacyNode(root)
            return
        }

        // Early settlement for pending splash skip verification (external landing -> SUSPECTED_MISCLICK,
        // same-package activity transition -> CONFIRMED_SKIPPED).
        maybeEarlySettleVerification(
            activePkg = activePkg,
            observedActivity = currentActivityName,
            observedWindowId = root.windowId,
            isWindowStateChanged = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            safeBridgePackages = repo.ruleConfig.defaultSafeBridgePackages
        )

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
                    timestampMs = System.currentTimeMillis(),
                    verificationOutcome = VerificationOutcome.CONFIRMED_SKIPPED,
                    ruleSource = RuleSource.BUILTIN
                ) {
                    GuardianForegroundService.sync(this, allowStartNew = false)
                }
                repo.recordDiagnosticAsync(
                    packageName = pullback.sourcePackage,
                    activityName = currentActivityName,
                    stage = "VERIFIER",
                    outcomeCode = VerificationOutcome.CONFIRMED_SKIPPED.name,
                    reasonCode = "mistap_pullback_executed",
                    ruleSource = RuleSource.BUILTIN,
                    ruleLabel = "开屏广告跨应用拉回"
                )
                showSubtleToast("已拦截误触跳转（$targetLabel）", config.toastFeedbackEnabled)
            }
            return
        }

        if (shouldSkipScanningPackage(activePkg, config.whitelistPackages)) {
            if (activePkg in launcherPackages) {
                warmResumeTracker.reset()
            }
            ocrCoordinator?.onSessionInvalidated("ignored_pkg")
            recycleSingleLegacyNode(root)
            return
        }

        val sessionTrigger = warmResumeTracker.onForegroundChanged(
            packageName = activePkg,
            activityName = currentActivityName,
            nowMs = elapsedNow,
            warmResumeEnabled = config.warmResumeSkipEnabled,
            miniProgramEnabled = config.miniProgramOcrEnabled
        )

        if (isOcrFallbackActive(config)) {
            when {
                sessionTrigger == SessionTrigger.MINI_PROGRAM_ENTERED && config.miniProgramOcrEnabled -> {
                    ocrCoordinator?.onPackageEntered(activePkg, elapsedNow)
                }

                sessionTrigger == SessionTrigger.WARM_RESUME -> {
                    ocrCoordinator?.onPackageEntered(activePkg, elapsedNow)
                }

                packageChanged -> {
                    val isMiniProgram = warmResumeTracker.isMiniProgramHost(activePkg, currentActivityName)
                    val withinSplash = mistapJumpGuard.isWithinSplashWindow(activePkg, elapsedNow)
                    val withinWarm = config.warmResumeSkipEnabled &&
                        warmResumeTracker.isWithinWarmResumeWindow(activePkg, elapsedNow)
                    val withinMini = config.miniProgramOcrEnabled &&
                        warmResumeTracker.isWithinMiniProgramWindow(activePkg, currentActivityName, elapsedNow)
                    val shouldEnterOcr = if (isMiniProgram) {
                        withinMini
                    } else {
                        withinSplash || withinWarm
                    }
                    if (shouldEnterOcr) {
                        ocrCoordinator?.onPackageEntered(activePkg, elapsedNow)
                    } else {
                        ocrCoordinator?.onSessionInvalidated("pkg_changed_outside_window")
                    }
                }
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

    @Suppress("DEPRECATION")
    private fun scopedVersion(pkg: String, candidate: SkipRuleMatcher): String? {
        if (!candidate.needsScopedVersion(pkg, scopedWindowActivity ?: currentActivityName)) return null
        return runCatching { packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull()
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
        val withinWarmResume = config.warmResumeSkipEnabled &&
            warmResumeTracker.isWithinWarmResumeWindow(pkg, elapsedNow)
        val isMiniProgram = warmResumeTracker.isMiniProgramHost(pkg, currentActivityName)
        val withinMiniProgram = config.miniProgramOcrEnabled &&
            warmResumeTracker.isWithinMiniProgramWindow(pkg, currentActivityName, elapsedNow)
        val effectiveSplashWindow = withinSplash || withinWarmResume || withinMiniProgram
        val withinDialog = mistapJumpGuard.isWithinDialogWindow(pkg, elapsedNow, config.mistapWindowSeconds)

        if ((!config.splashSkipEnabled || (!effectiveSplashWindow && !activeMatcher.isAdActivity(currentActivityName))) &&
            (!config.mistapGuardEnabled || (!withinSplash && !withinDialog))
        ) {
            recycleSingleLegacyNode(root)
            return
        }
        val rootWindowId = root.windowId
        val snapshotResult = AccessibilityNodeMapper.capture(root)
        try {
            if (ImageViewerContextDetector.isImageViewerContext(pkg, currentActivityName, snapshotResult.nodes)) {
                ocrCoordinator?.onLayer1SafetyVeto()
                return
            }
            val (screenW, screenH) = getRealScreenSize()
            val hasJumpAdEvidence = activeMatcher.hasJumpAdEvidence(snapshotResult.nodes)
            val isAdAct = activeMatcher.isAdActivity(currentActivityName)
            // Keep MisTapJumpGuard pullback strictly within cold-launch splash window (never warm resume/picker).
            if (config.mistapGuardEnabled && withinSplash) {
                mistapJumpGuard.observeAd(pkg, elapsedNow, hasJumpAdEvidence || isAdAct)
            }
            val decision = activeMatcher.findMatch(
                packageName = pkg,
                activityName = currentActivityName,
                nodes = snapshotResult.nodes,
                screenWidth = screenW,
                screenHeight = screenH,
                splashSkipEnabled = config.splashSkipEnabled,
                mistapGuardEnabled = config.mistapGuardEnabled,
                withinSplashWindow = effectiveSplashWindow,
                withinMistapDialogWindow = withinDialog,
                scopedLaunchActivity = scopedWindowActivity.takeIf {
                    rootWindowId == scopedWindowId && !snapshotResult.hasPasswordOrEditable && snapshotResult.isComplete &&
                        mistapJumpGuard.canTryScopedRule(pkg, elapsedNow)
                },
                scopedAppVersion = scopedVersion(pkg, activeMatcher)
            )

            fun maybeFallbackToOcr() {
                val hasProtectedAccessibilityNode = snapshotResult.hasPasswordOrEditable ||
                    activeMatcher.hasProtectedAccessibilitySignal(snapshotResult.nodes)
                val ocrWindowAllowed = if (isMiniProgram) {
                    config.miniProgramOcrEnabled && withinMiniProgram
                } else {
                    withinSplash || withinWarmResume
                }
                if (hasProtectedAccessibilityNode ||
                    activeMatcher.isSplashTemplateSafetyVetoed(pkg, snapshotResult.nodes, screenW, screenH)
                ) {
                    ocrCoordinator?.onLayer1SafetyVeto()
                } else if (isOcrFallbackActive(config) &&
                    AccessibilityScreenCapture.isDeviceSupported() &&
                    isScreenshotCapable &&
                    ocrWindowAllowed &&
                    !hasPendingVerificationFor(pkg) &&
                    cooldownTracker.canTrigger("$pkg:${BlockType.SPLASH_SKIP.dbValue}", elapsedNow, 2_000L)
                ) {
                    ocrCoordinator?.maybeScheduleFallback(
                        service = this,
                        packageName = pkg,
                        activityName = currentActivityName,
                        elapsedNow = elapsedNow,
                        hasAccessibilityAdEvidence = hasJumpAdEvidence ||
                            activeMatcher.hasStandaloneSplashEvidence(snapshotResult.nodes),
                        isAdActivity = isAdAct,
                        hasProtectedAccessibilityNode = false,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        onScreenshotCapableChanged = { capable -> isScreenshotCapable = capable },
                        onTapDecision = { sessionId, targetPkg, ocrDecision ->
                            handleOcrTapDecision(sessionId, targetPkg, ocrDecision)
                        },
                        isMiniProgramHost = isMiniProgram,
                        customOcrRules = repo.mergedRuleState.value.effectiveCustomOcrRules
                    )
                }
            }

            if (decision == MatchDecision.None) {
                maybeFallbackToOcr()
                return
            }

            val type: BlockType
            val label: String
            val actedBounds: UiRect?
            val perform: ((() -> Unit)) -> Boolean
            var usedA11yClick = false
            var escalatedToGesture = false
            when (decision) {
                is MatchDecision.ClickNode -> {
                    type = decision.blockType
                    label = decision.ruleLabel
                    val clickBounds = decision.bounds
                    actedBounds = clickBounds
                    if (type == BlockType.SPLASH_SKIP && hasPendingVerificationFor(pkg)) return
                    val node = snapshotResult.rawNodes.getOrNull(decision.nodeIndex)
                    val escalationDirective = if (type == BlockType.SPLASH_SKIP) {
                        noEffectEscalationTracker.evaluate(
                            packageName = pkg,
                            windowId = rootWindowId,
                            candidateBounds = clickBounds,
                            screenWidth = screenW,
                            screenHeight = screenH,
                            nowMs = elapsedNow
                        )
                    } else {
                        NoEffectEscalationDirective.NORMAL
                    }
                    if (escalationDirective == NoEffectEscalationDirective.EXHAUSTED) {
                        maybeFallbackToOcr()
                        return
                    }
                    val canEscalateToGesture = escalationDirective == NoEffectEscalationDirective.ESCALATE_TO_GESTURE &&
                        decision.allowGestureEscalationOnNoEffect &&
                        clickBounds.isNonEmpty &&
                        clickBounds.width <= screenW * 0.45f &&
                        clickBounds.height <= screenH * 0.14f &&
                        clickBounds.centerX in 1 until screenW &&
                        clickBounds.centerY in 1 until screenH

                    if (canEscalateToGesture) {
                        escalatedToGesture = true
                        usedA11yClick = false
                        perform = { done ->
                            if (decision.semanticOnly) {
                                tapVerifiedSemanticNodeIfStillSafe(
                                    pkg = pkg,
                                    original = node,
                                    matcher = activeMatcher,
                                    decision = decision,
                                    screenW = screenW,
                                    screenH = screenH,
                                    done = done
                                )
                            } else {
                                dispatchTapGesture(clickBounds.centerX, clickBounds.centerY, done)
                            }
                        }
                    } else {
                        perform = { done ->
                            decision.executeClick(
                                verifiedSemanticClick = {
                                    val clicked = clickCurrentSemanticNode(pkg, node, activeMatcher, decision)
                                    if (clicked) usedA11yClick = true
                                    clicked
                                },
                                legacyClick = {
                                    performClickOrGesture(
                                        node,
                                        decision.bounds.centerX,
                                        decision.bounds.centerY,
                                        screenW,
                                        screenH,
                                        onActionKind = { usedAccessibility -> usedA11yClick = usedAccessibility },
                                        done = done
                                    )
                                },
                                onSemanticSuccess = done
                            )
                        }
                    }
                }

                is MatchDecision.TapNormalized -> {
                    type = decision.blockType
                    label = decision.ruleLabel
                    if (type == BlockType.SPLASH_SKIP && hasPendingVerificationFor(pkg)) return
                    val x = (decision.xRatio * screenW).toInt()
                    val y = (decision.yRatio * screenH).toInt()
                    actedBounds = makeTapBounds(x, y, screenW, screenH)
                    perform = { done -> x in 1 until screenW && y in 1 until screenH && dispatchTapGesture(x, y, done) }
                }

                MatchDecision.None -> return
            }
            val key = "$pkg:${type.dbValue}"
            val cooldown = when {
                escalatedToGesture -> 450L
                decision is MatchDecision.TapNormalized -> 2_000L
                else -> 1_500L
            }
            if (!cooldownTracker.canTrigger(key, elapsedNow, cooldown)) return

            if (type == BlockType.DIALOG_CANCEL) {
                if (perform {
                        repo.recordBlockAsync(
                            packageName = pkg,
                            blockType = type,
                            ruleLabel = label,
                            timestampMs = System.currentTimeMillis(),
                            verificationOutcome = VerificationOutcome.CONFIRMED_SKIPPED,
                            ruleSource = RuleSource.BUILTIN
                        ) {
                            GuardianForegroundService.sync(this, allowStartNew = false)
                        }
                        repo.recordDiagnosticAsync(
                            packageName = pkg,
                            activityName = currentActivityName,
                            stage = "VERIFIER",
                            outcomeCode = VerificationOutcome.CONFIRMED_SKIPPED.name,
                            reasonCode = "dialog_cancel_executed",
                            ruleSource = RuleSource.BUILTIN,
                            ruleLabel = label
                        )
                        showSubtleToast("已执行取消跳转", config.toastFeedbackEnabled)
                    }
                ) {
                    cooldownTracker.record(key, elapsedNow)
                    ocrCoordinator?.onLayer1Handled()
                }
            } else {
                val actionId = verificationActionCounter.incrementAndGet()
                val sourceActivity = currentActivityName
                val ruleSource = when (decision) {
                    is MatchDecision.ClickNode -> decision.ruleSource
                    is MatchDecision.TapNormalized -> decision.ruleSource
                    MatchDecision.None -> RuleSource.BUILTIN
                }
                if (perform {
                        val snapshot = PendingActionSnapshot(
                            actionId = actionId,
                            sourcePackage = pkg,
                            sourceActivity = sourceActivity,
                            windowId = rootWindowId,
                            blockType = type,
                            ruleLabel = label,
                            ruleSource = ruleSource,
                            actedBounds = actedBounds,
                            wasOcr = false,
                            actionElapsedMs = SystemClock.elapsedRealtime(),
                            usedAccessibilityClick = usedA11yClick
                        )
                        schedulePostActionVerification(snapshot, ocrSessionId = null)
                    }
                ) {
                    cooldownTracker.record(key, elapsedNow)
                    if (escalatedToGesture) {
                        noEffectEscalationTracker.markGestureAttempted(
                            packageName = pkg,
                            windowId = rootWindowId,
                            actedBounds = actedBounds,
                            screenWidth = screenW,
                            screenHeight = screenH,
                            nowMs = elapsedNow
                        )
                    }
                }
            }
        } finally {
            snapshotResult.recycleLegacyNodes()
        }
    }

    override fun onInterrupt() {
        scopedWindowActivity = null
        mainHandler.removeCallbacks(trailingScanRunnable)
        ocrCoordinator?.onSessionInvalidated("service_interrupt")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        scopedWindowActivity = null
        cancelPendingVerification(settleAsUnverified = true, reasonCode = "service_unbound")
        unregisterScreenStateReceiver()
        warmResumeTracker.reset()
        noEffectEscalationTracker.clear()
        initGate.reset()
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
        scopedWindowActivity = null
        cancelPendingVerification(settleAsUnverified = true, reasonCode = "service_destroyed")
        unregisterScreenStateReceiver()
        warmResumeTracker.reset()
        noEffectEscalationTracker.clear()
        initGate.reset()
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

    private fun registerScreenStateReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(screenStateReceiver, filter)
            }
            screenReceiverRegistered = true
        } catch (_: Throwable) {
            screenReceiverRegistered = false
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: IllegalArgumentException) {
        } finally {
            screenReceiverRegistered = false
        }
    }

    private fun hasPendingVerificationFor(packageName: String): Boolean {
        return synchronized(verificationLock) {
            pendingVerification?.sourcePackage == packageName
        }
    }

    private fun schedulePostActionVerification(
        snapshot: PendingActionSnapshot,
        ocrSessionId: Long?
    ) {
        // Settle any previous dangling verification before tracking a new one.
        cancelPendingVerification(settleAsUnverified = true, reasonCode = "superseded")

        val runnable = Runnable {
            val current = synchronized(verificationLock) {
                pendingVerification?.takeIf { it.actionId == snapshot.actionId }
            } ?: return@Runnable
            val observation = buildPostActionObservation(current)
            val result = ActionOutcomeVerifier.evaluate(current, observation)
            settlePendingVerification(
                expectedActionId = current.actionId,
                result = result,
                observedActivity = observation.observedActivity
            )
        }

        synchronized(verificationLock) {
            pendingVerification = snapshot
            pendingOcrSessionId = ocrSessionId
            pendingVerifyRunnable = runnable
        }
        mainHandler.postDelayed(runnable, ActionOutcomeVerifier.DEFAULT_VERIFY_DELAY_MS)
    }

    private fun maybeEarlySettleVerification(
        activePkg: String,
        observedActivity: String?,
        observedWindowId: Int?,
        isWindowStateChanged: Boolean,
        safeBridgePackages: Set<String>
    ) {
        val snapshot = synchronized(verificationLock) { pendingVerification } ?: return

        if (activePkg != snapshot.sourcePackage) {
            if (isTransientSystemPackageForVerification(activePkg)) return
            val isExternal = ActionOutcomeVerifier.isExternalLandingPackage(
                pkg = activePkg,
                sourcePkg = snapshot.sourcePackage,
                launcherPackages = launcherPackages,
                safeBridgePackages = safeBridgePackages
            )
            if (!isExternal) return
            val obs = PostActionObservation(
                observedPackage = activePkg,
                observedActivity = observedActivity,
                observedWindowId = observedWindowId,
                isScreenInteractive = isScreenInteractive(),
                isExternalLandingPackage = true,
                isTransientSystemPackage = false,
                sameAdCandidateStillPresent = false,
                adEvidenceNearActedBounds = false,
                rootAvailable = true
            )
            val result = ActionOutcomeVerifier.evaluate(snapshot, obs)
            settlePendingVerification(snapshot.actionId, result, observedActivity)
            return
        }

        if (isWindowStateChanged &&
            snapshot.sourceActivity != null &&
            !observedActivity.isNullOrBlank() &&
            observedActivity != snapshot.sourceActivity
        ) {
            val obs = PostActionObservation(
                observedPackage = activePkg,
                observedActivity = observedActivity,
                observedWindowId = observedWindowId,
                isScreenInteractive = isScreenInteractive(),
                isExternalLandingPackage = false,
                isTransientSystemPackage = false,
                sameAdCandidateStillPresent = false,
                adEvidenceNearActedBounds = false,
                rootAvailable = true
            )
            val result = ActionOutcomeVerifier.evaluate(snapshot, obs)
            settlePendingVerification(snapshot.actionId, result, observedActivity)
        }
    }

    private fun buildPostActionObservation(snapshot: PendingActionSnapshot): PostActionObservation {
        if (!isScreenInteractive()) {
            return PostActionObservation(
                observedPackage = lastTrackedPackage,
                observedActivity = currentActivityName,
                observedWindowId = null,
                isScreenInteractive = false,
                isExternalLandingPackage = false,
                isTransientSystemPackage = false,
                sameAdCandidateStillPresent = false,
                adEvidenceNearActedBounds = false,
                rootAvailable = false
            )
        }

        val repo = QingPingApp.from(this).repository
        val root = rootInActiveWindow
        if (root == null) {
            val obsPkg = lastTrackedPackage
            val isTransient = obsPkg != null && isTransientSystemPackageForVerification(obsPkg)
            val isExternal = ActionOutcomeVerifier.isExternalLandingPackage(
                pkg = obsPkg,
                sourcePkg = snapshot.sourcePackage,
                launcherPackages = launcherPackages,
                safeBridgePackages = repo.ruleConfig.defaultSafeBridgePackages
            )
            return PostActionObservation(
                observedPackage = obsPkg,
                observedActivity = currentActivityName,
                observedWindowId = null,
                isScreenInteractive = true,
                isExternalLandingPackage = isExternal,
                isTransientSystemPackage = isTransient,
                sameAdCandidateStillPresent = false,
                adEvidenceNearActedBounds = false,
                rootAvailable = false
            )
        }

        val windowType = root.window?.type
        val observedWindowId = root.windowId
        val observedPkg = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: lastTrackedPackage

        if (windowType != null && windowType != AccessibilityWindowInfo.TYPE_APPLICATION) {
            recycleSingleLegacyNode(root)
            return PostActionObservation(
                observedPackage = observedPkg,
                observedActivity = currentActivityName,
                observedWindowId = observedWindowId,
                isScreenInteractive = true,
                isExternalLandingPackage = false,
                isTransientSystemPackage = true,
                sameAdCandidateStillPresent = false,
                adEvidenceNearActedBounds = false,
                rootAvailable = false
            )
        }

        if (observedPkg != null && isTransientSystemPackageForVerification(observedPkg)) {
            recycleSingleLegacyNode(root)
            return PostActionObservation(
                observedPackage = observedPkg,
                observedActivity = currentActivityName,
                observedWindowId = observedWindowId,
                isScreenInteractive = true,
                isExternalLandingPackage = false,
                isTransientSystemPackage = true,
                sameAdCandidateStillPresent = false,
                adEvidenceNearActedBounds = false,
                rootAvailable = true
            )
        }

        if (observedPkg != snapshot.sourcePackage) {
            recycleSingleLegacyNode(root)
            val isExternal = ActionOutcomeVerifier.isExternalLandingPackage(
                pkg = observedPkg,
                sourcePkg = snapshot.sourcePackage,
                launcherPackages = launcherPackages,
                safeBridgePackages = repo.ruleConfig.defaultSafeBridgePackages
            )
            return PostActionObservation(
                observedPackage = observedPkg,
                observedActivity = currentActivityName,
                observedWindowId = observedWindowId,
                isScreenInteractive = true,
                isExternalLandingPackage = isExternal,
                isTransientSystemPackage = false,
                sameAdCandidateStillPresent = false,
                adEvidenceNearActedBounds = false,
                rootAvailable = true
            )
        }

        val fresh = AccessibilityNodeMapper.capture(root)
        return try {
            val activeMatcher = matcher
            val (screenW, screenH) = getRealScreenSize()
            val obsActivity = currentActivityName
            var sameCandidate = false
            var adEvidenceNearBounds = false

            if (activeMatcher != null) {
                val rematch = activeMatcher.findMatch(
                    packageName = snapshot.sourcePackage,
                    activityName = obsActivity,
                    nodes = fresh.nodes,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    splashSkipEnabled = true,
                    mistapGuardEnabled = false,
                    withinSplashWindow = true,
                    withinMistapDialogWindow = false,
                    scopedLaunchActivity = scopedWindowActivity.takeIf {
                        observedWindowId == scopedWindowId && !fresh.hasPasswordOrEditable && fresh.isComplete
                    },
                    scopedAppVersion = scopedVersion(snapshot.sourcePackage, activeMatcher)
                )
                when (rematch) {
                    is MatchDecision.ClickNode -> {
                        sameCandidate = snapshot.actedBounds == null ||
                            ActionOutcomeVerifier.isNearBounds(
                                snapshot.actedBounds,
                                rematch.bounds,
                                screenW,
                                screenH
                            ) ||
                            rematch.ruleLabel == snapshot.ruleLabel
                    }

                    is MatchDecision.TapNormalized -> {
                        val rx = (rematch.xRatio * screenW).toInt()
                        val ry = (rematch.yRatio * screenH).toInt()
                        val rematchRect = makeTapBounds(rx, ry, screenW, screenH)
                        sameCandidate = snapshot.actedBounds == null ||
                            ActionOutcomeVerifier.isNearBounds(
                                snapshot.actedBounds,
                                rematchRect,
                                screenW,
                                screenH
                            )
                    }

                    MatchDecision.None -> {
                        sameCandidate = false
                    }
                }

                if (!sameCandidate && snapshot.actedBounds != null && activeMatcher.hasLaunchAdEvidence(fresh.nodes)) {
                    adEvidenceNearBounds = fresh.nodes.any { node ->
                        node.isVisibleToUser &&
                            node.bounds.isNonEmpty &&
                            node.candidateLabels.isNotEmpty() &&
                            node.bounds.width <= screenW * 0.6f &&
                            node.bounds.height <= screenH * 0.25f &&
                            ActionOutcomeVerifier.isNearBounds(
                                snapshot.actedBounds,
                                node.bounds,
                                screenW,
                                screenH
                            )
                    }
                }
            }

            PostActionObservation(
                observedPackage = observedPkg,
                observedActivity = obsActivity,
                observedWindowId = observedWindowId,
                isScreenInteractive = true,
                isExternalLandingPackage = false,
                isTransientSystemPackage = false,
                sameAdCandidateStillPresent = sameCandidate,
                adEvidenceNearActedBounds = adEvidenceNearBounds,
                rootAvailable = true
            )
        } finally {
            fresh.recycleLegacyNodes()
        }
    }

    private fun settlePendingVerification(
        expectedActionId: Long,
        result: VerificationResult,
        observedActivity: String?
    ) {
        val snapshot: PendingActionSnapshot
        val ocrSessionId: Long?
        synchronized(verificationLock) {
            val current = pendingVerification ?: return
            if (current.actionId != expectedActionId) return
            snapshot = current
            ocrSessionId = pendingOcrSessionId
            pendingVerification = null
            pendingOcrSessionId = null
            pendingVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingVerifyRunnable = null
        }

        val repo = QingPingApp.from(this).repository
        val config = repo.config.value

        if (result.outcome.countsTowardSuccess) {
            noEffectEscalationTracker.clearPackage(snapshot.sourcePackage)
            if (snapshot.wasOcr) {
                ocrSessionId?.let { ocrCoordinator?.markTapResult(it, true) }
                showSubtleToast("已执行本地OCR跳过", config.toastFeedbackEnabled)
            } else {
                ocrCoordinator?.onLayer1Handled()
                showSubtleToast("已执行跳过操作", config.toastFeedbackEnabled)
            }
        } else if (result.outcome == VerificationOutcome.SUSPECTED_MISCLICK) {
            noEffectEscalationTracker.clearPackage(snapshot.sourcePackage)
            if (snapshot.wasOcr) {
                ocrSessionId?.let { ocrCoordinator?.markTapResult(it, false) }
            }
            ocrCoordinator?.onLayer1SafetyVeto()
        } else {
            if (snapshot.wasOcr) {
                ocrSessionId?.let { ocrCoordinator?.markTapResult(it, false) }
            } else if (result.outcome == VerificationOutcome.NO_EFFECT &&
                snapshot.blockType == BlockType.SPLASH_SKIP
            ) {
                val (screenW, screenH) = getRealScreenSize()
                if (snapshot.usedAccessibilityClick) {
                    val firstNoEffect = noEffectEscalationTracker.recordAccessibilityNoEffect(
                        screenWidth = screenW,
                        screenHeight = screenH,
                        packageName = snapshot.sourcePackage,
                        windowId = snapshot.windowId,
                        actedBounds = snapshot.actedBounds,
                        nowMs = SystemClock.elapsedRealtime()
                    )
                    if (firstNoEffect && snapshot.sourcePackage == lastTrackedPackage && isScreenInteractive()) {
                        mainHandler.removeCallbacks(trailingScanRunnable)
                        mainHandler.postDelayed(trailingScanRunnable, 120L)
                    }
                } else {
                    // Terminal for this Layer 1 candidate. A future real window event may independently
                    // reach guarded OCR; do not generate another input/scan on a silent screen.
                    noEffectEscalationTracker.recordGestureNoEffect(
                        packageName = snapshot.sourcePackage,
                        windowId = snapshot.windowId,
                        actedBounds = snapshot.actedBounds,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        nowMs = SystemClock.elapsedRealtime()
                    )
                }
            }
        }

        repo.recordBlockAsync(
            packageName = snapshot.sourcePackage,
            blockType = snapshot.blockType,
            ruleLabel = snapshot.ruleLabel,
            timestampMs = System.currentTimeMillis(),
            verificationOutcome = result.outcome,
            ruleSource = snapshot.ruleSource
        ) {
            GuardianForegroundService.sync(this, allowStartNew = false)
        }

        repo.recordDiagnosticAsync(
            packageName = snapshot.sourcePackage,
            activityName = observedActivity ?: snapshot.sourceActivity,
            stage = "VERIFIER",
            outcomeCode = result.outcome.name,
            reasonCode = result.reasonCode,
            ruleSource = snapshot.ruleSource,
            ruleLabel = snapshot.ruleLabel
        )
    }

    private fun cancelPendingVerification(
        settleAsUnverified: Boolean,
        reasonCode: String
    ) {
        val snapshot: PendingActionSnapshot?
        val ocrSessionId: Long?
        synchronized(verificationLock) {
            snapshot = pendingVerification
            ocrSessionId = pendingOcrSessionId
            pendingVerification = null
            pendingOcrSessionId = null
            pendingVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingVerifyRunnable = null
        }
        if (snapshot == null) return
        if (snapshot.wasOcr) {
            ocrSessionId?.let { ocrCoordinator?.markTapResult(it, false) }
        }
        if (settleAsUnverified) {
            val repo = QingPingApp.from(this).repository
            repo.recordBlockAsync(
                packageName = snapshot.sourcePackage,
                blockType = snapshot.blockType,
                ruleLabel = snapshot.ruleLabel,
                timestampMs = System.currentTimeMillis(),
                verificationOutcome = VerificationOutcome.UNVERIFIED,
                ruleSource = snapshot.ruleSource
            )
            repo.recordDiagnosticAsync(
                packageName = snapshot.sourcePackage,
                activityName = snapshot.sourceActivity,
                stage = "VERIFIER",
                outcomeCode = VerificationOutcome.UNVERIFIED.name,
                reasonCode = reasonCode,
                ruleSource = snapshot.ruleSource,
                ruleLabel = snapshot.ruleLabel
            )
        }
    }

    private fun isTransientSystemPackageForVerification(pkg: String): Boolean {
        if (pkg in imePackages || isSystemSelection(pkg)) return true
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

    private fun makeTapBounds(x: Int, y: Int, screenW: Int, screenH: Int): UiRect {
        val half = 24
        val left = (x - half).coerceIn(0, (screenW - 1).coerceAtLeast(0))
        val top = (y - half).coerceIn(0, (screenH - 1).coerceAtLeast(0))
        val right = (x + half).coerceIn(left + 1, screenW.coerceAtLeast(left + 1))
        val bottom = (y + half).coerceIn(top + 1, screenH.coerceAtLeast(top + 1))
        return UiRect(left, top, right, bottom)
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

    private fun isWithinEffectiveSplashWindow(pkg: String, elapsedNow: Long, config: AppConfig): Boolean {
        return mistapJumpGuard.isWithinSplashWindow(pkg, elapsedNow) ||
            (config.warmResumeSkipEnabled && warmResumeTracker.isWithinWarmResumeWindow(pkg, elapsedNow)) ||
            (config.miniProgramOcrEnabled && warmResumeTracker.isWithinMiniProgramWindow(pkg, currentActivityName, elapsedNow))
    }

    // Re-match the current window. A stale node may have been recycled into the VIP or ordinary UI.
    private fun clickCurrentSemanticNode(pkg: String, original: AccessibilityNodeInfo?, matcher: SkipRuleMatcher, decision: MatchDecision.ClickNode): Boolean {
        val config = QingPingApp.from(this).repository.config.value
        if (!config.masterEnabled || !config.splashSkipEnabled) return false
        if (original == null || !isWithinEffectiveSplashWindow(pkg, SystemClock.elapsedRealtime(), config)) return false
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
                splashSkipEnabled = true, mistapGuardEnabled = false, withinSplashWindow = true,
                scopedLaunchActivity = scopedWindowActivity.takeIf {
                    root.windowId == scopedWindowId && !fresh.hasPasswordOrEditable && fresh.isComplete &&
                        mistapJumpGuard.canTryScopedRule(pkg, SystemClock.elapsedRealtime())
                }, scopedAppVersion = scopedVersion(pkg, matcher)) as? MatchDecision.ClickNode
                ?: return false
            if (!verified.semanticOnly || verified.ruleLabel != decision.ruleLabel || verified.scopedRule != decision.scopedRule) return false
            val target = fresh.rawNodes.getOrNull(verified.nodeIndex) ?: return false
            if (target != original || !target.isVisibleToUser || !target.isEnabled || !target.isClickable) return false
            if (decision.scopedRule && !mistapJumpGuard.reserveScopedAttempt(pkg, SystemClock.elapsedRealtime())) return false
            return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } finally {
            fresh.recycleLegacyNodes()
        }
    }

    private fun tapVerifiedSemanticNodeIfStillSafe(
        pkg: String,
        original: AccessibilityNodeInfo?,
        matcher: SkipRuleMatcher,
        decision: MatchDecision.ClickNode,
        screenW: Int,
        screenH: Int,
        done: () -> Unit
    ): Boolean {
        val config = QingPingApp.from(this).repository.config.value
        if (!config.masterEnabled || !config.splashSkipEnabled) return false
        if (!decision.allowGestureEscalationOnNoEffect) return false
        if (original == null || !isWithinEffectiveSplashWindow(pkg, SystemClock.elapsedRealtime(), config)) return false
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != pkg || root.windowId != original.windowId ||
            root.window?.type != AccessibilityWindowInfo.TYPE_APPLICATION
        ) {
            recycleSingleLegacyNode(root)
            return false
        }
        val fresh = AccessibilityNodeMapper.capture(root)
        try {
            if (fresh.hasPasswordOrEditable ||
                matcher.hasProtectedAccessibilitySignal(fresh.nodes) ||
                matcher.isSplashTemplateSafetyVetoed(pkg, fresh.nodes, screenW, screenH)
            ) {
                return false
            }
            val verified = matcher.findMatch(
                pkg,
                currentActivityName,
                fresh.nodes,
                screenW,
                screenH,
                splashSkipEnabled = true,
                mistapGuardEnabled = false,
                withinSplashWindow = true,
                scopedLaunchActivity = scopedWindowActivity.takeIf {
                    root.windowId == scopedWindowId && !fresh.hasPasswordOrEditable && fresh.isComplete &&
                        mistapJumpGuard.canTryScopedRule(pkg, SystemClock.elapsedRealtime())
                },
                scopedAppVersion = scopedVersion(pkg, matcher)
            ) as? MatchDecision.ClickNode ?: return false
            if (!verified.semanticOnly ||
                !verified.allowGestureEscalationOnNoEffect ||
                verified.ruleLabel != decision.ruleLabel ||
                verified.scopedRule != decision.scopedRule
            ) {
                return false
            }
            val target = fresh.rawNodes.getOrNull(verified.nodeIndex) ?: return false
            if (target != original || !target.isVisibleToUser || !target.isEnabled || !target.isClickable) return false
            val bounds = verified.bounds
            if (!bounds.isNonEmpty ||
                bounds.width > screenW * 0.45f ||
                bounds.height > screenH * 0.14f ||
                bounds.centerX !in 1 until screenW ||
                bounds.centerY !in 1 until screenH
            ) {
                return false
            }
            if (decision.scopedRule && !mistapJumpGuard.reserveScopedAttempt(pkg, SystemClock.elapsedRealtime())) return false
            return dispatchTapGesture(bounds.centerX, bounds.centerY, done)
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
        onActionKind: (usedAccessibilityClick: Boolean) -> Unit = {},
        done: () -> Unit
    ): Boolean {
        if (node != null && node.isClickable) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                onActionKind(true)
                done()
                return true
            }
        }
        return if (centerX in 1 until screenW && centerY in 1 until screenH) {
            onActionKind(false)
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

        val rootWindowId = root.windowId
        val (screenW, screenH) = getRealScreenSize()
        val fresh = AccessibilityNodeMapper.capture(root)
        val blockedByFreshTree = try {
            fresh.hasPasswordOrEditable ||
                ImageViewerContextDetector.isImageViewerContext(targetPackage, currentActivityName, fresh.nodes) ||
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

        val snapshot = PendingActionSnapshot(
            actionId = verificationActionCounter.incrementAndGet(),
            sourcePackage = targetPackage,
            sourceActivity = currentActivityName,
            windowId = rootWindowId,
            blockType = BlockType.OCR_SPLASH_SKIP,
            ruleLabel = decision.ruleLabel,
            ruleSource = decision.ruleSource,
            actedBounds = makeTapBounds(decision.tapX, decision.tapY, screenW, screenH),
            wasOcr = true,
            actionElapsedMs = now
        )

        // 6. Dispatch tap gesture and verify outcome after gesture completion
        val submitted = dispatchTapGesture(
            x = decision.tapX,
            y = decision.tapY,
            done = {
                schedulePostActionVerification(snapshot, ocrSessionId = sessionId)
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
