package com.qingping.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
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

    private lateinit var matcher: SkipRuleMatcher
    private val cooldownTracker = CooldownTracker(defaultCooldownMs = 1_500L)
    private val mistapJumpGuard = MisTapJumpGuard(pullbackCooldownMs = 5_000L)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var currentActivityName: String? = null

    @Volatile
    private var lastContentScanAtMs: Long = 0L

    private var launcherPackages: Set<String> = emptySet()

    override fun onServiceConnected() {
        super.onServiceConnected()
        val repo = QingPingApp.from(this).repository
        matcher = SkipRuleMatcher(repo.ruleConfig)
        launcherPackages = repo.appResolver.resolveLauncherPackages()
        _isRunning.value = true
        GuardianForegroundService.sync(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventPkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        val repo = QingPingApp.from(this).repository
        val config = repo.config.value

        if (!config.masterEnabled) return

        val nowMs = System.currentTimeMillis()
        val root = rootInActiveWindow
        val activePkg = root?.packageName?.toString()?.takeIf { it.isNotBlank() } ?: eventPkg

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val clsName = event.className?.toString()
            if (!clsName.isNullOrBlank()) {
                currentActivityName = clsName
            }
        }

        // 以当前真实前台交互窗口包名为准做误触跳转检测（兼容 Android 14-17 热启动任务切换）
        val pullback = mistapJumpGuard.onForegroundPackageChanged(
            newPackage = activePkg,
            nowMs = nowMs,
            config = config,
            safeBridgePackages = repo.ruleConfig.defaultSafeBridgePackages,
            launcherPackages = launcherPackages
        )
        if (pullback is PullbackDecision.PullBack) {
            val ok = performGlobalAction(GLOBAL_ACTION_BACK)
            if (ok) {
                val targetLabel = repo.appResolver.resolveAppName(pullback.targetPackage)
                repo.recordBlock(
                    packageName = pullback.sourcePackage,
                    blockType = BlockType.MISTAP_PULLBACK,
                    ruleLabel = "误触跳转拉回 · 拦截前往 $targetLabel",
                    targetPackage = pullback.targetPackage,
                    timestampMs = nowMs
                )
                GuardianForegroundService.sync(this)
                showSubtleToast("已拦截误触跳转（$targetLabel）", config.toastFeedbackEnabled)
            }
            return
        }

        if (activePkg == applicationContext.packageName) return

        // 白名单与系统桌面直接放行，零开销
        if (activePkg in config.whitelistPackages || activePkg in launcherPackages) return
        if (activePkg == "com.android.systemui") return

        // 对高频内容刷新事件做 120ms 节流（事件驱动、无后台轮询）
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (nowMs - lastContentScanAtMs < 120L) return
        }
        lastContentScanAtMs = nowMs

        if (root == null) return
        val pkg = activePkg
        val snapshotResult = AccessibilityNodeMapper.capture(root)
        val dm = resources.displayMetrics

        val decision = matcher.findMatch(
            packageName = pkg,
            activityName = currentActivityName,
            nodes = snapshotResult.nodes,
            screenWidth = dm.widthPixels,
            screenHeight = dm.heightPixels,
            splashSkipEnabled = config.splashSkipEnabled,
            mistapGuardEnabled = config.mistapGuardEnabled
        )

        when (decision) {
            is MatchDecision.ClickNode -> {
                val cooldownKey = "$pkg:${decision.blockType.dbValue}"
                if (!cooldownTracker.canTrigger(cooldownKey, nowMs)) return

                val targetNode = snapshotResult.rawNodes.getOrNull(decision.nodeIndex)
                val clicked = performClickOrGesture(targetNode, decision.bounds.centerX, decision.bounds.centerY)
                if (clicked) {
                    cooldownTracker.record(cooldownKey, nowMs)
                    repo.recordBlock(
                        packageName = pkg,
                        blockType = decision.blockType,
                        ruleLabel = decision.ruleLabel,
                        timestampMs = nowMs
                    )
                    GuardianForegroundService.sync(this)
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
                if (!cooldownTracker.canTrigger(cooldownKey, nowMs, cooldownMs = 2_000L)) return
                val x = (decision.xRatio * dm.widthPixels).toInt()
                val y = (decision.yRatio * dm.heightPixels).toInt()
                val tapped = dispatchTapGesture(x, y)
                if (tapped) {
                    cooldownTracker.record(cooldownKey, nowMs)
                    repo.recordBlock(
                        packageName = pkg,
                        blockType = decision.blockType,
                        ruleLabel = decision.ruleLabel,
                        timestampMs = nowMs
                    )
                    GuardianForegroundService.sync(this)
                    showSubtleToast("已跳过开屏广告", config.toastFeedbackEnabled)
                }
            }

            MatchDecision.None -> Unit
        }
    }

    override fun onInterrupt() {
        // 系统短暂中断时不清空统计数据
    }

    override fun onDestroy() {
        _isRunning.value = false
        mistapJumpGuard.reset()
        cooldownTracker.clear()
        GuardianForegroundService.sync(this)
        super.onDestroy()
    }

    private fun performClickOrGesture(node: AccessibilityNodeInfo?, centerX: Int, centerY: Int): Boolean {
        if (node != null && node.isClickable) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        return if (centerX > 0 && centerY > 0) {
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
