package com.qingping.app.ui

import android.app.Application
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.qingping.app.QingPingApp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.model.AppBlockStat
import com.qingping.app.model.AppConfig
import com.qingping.app.model.BlockEvent
import com.qingping.app.model.InstalledAppInfo
import com.qingping.app.model.KeepAliveStatus
import com.qingping.app.model.StatsRange
import com.qingping.app.model.StatsSummary
import com.qingping.app.ocr.AccessibilityScreenCapture
import com.qingping.app.service.GuardianForegroundService
import com.qingping.app.service.KeepAliveInspector
import com.qingping.app.service.QingPingAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MainUiState(
    val config: AppConfig = AppConfig(),
    val keepAlive: KeepAliveStatus = KeepAliveStatus(),
    val summary: StatsSummary = StatsSummary(),
    val statsReadIssue: Boolean = false,
    val statsWriteIssue: Boolean = false,
    val selectedRange: StatsRange = StatsRange.ALL,
    val rangeTotal: Int = 0,
    val rangeSplash: Int = 0,
    val rangeMistap: Int = 0,
    val appStats: List<AppBlockStat> = emptyList(),
    val whitelistPreviewNames: List<String> = emptyList(),
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val installedAppsLoaded: Boolean = false,
    val splashRuleCount: Int = 0
)

private data class InstalledSnapshot(
    val apps: List<InstalledAppInfo>,
    val loaded: Boolean
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repo = QingPingApp.from(appContext).repository
    val appResolver: InstalledAppResolver = repo.appResolver

    private val _selectedRange = MutableStateFlow(StatsRange.ALL)
    private val _refreshTick = MutableStateFlow(0L)
    private val _installed = MutableStateFlow(InstalledSnapshot(emptyList(), false))

    private val _uiState = MutableStateFlow(
        MainUiState(
            config = repo.config.value,
            keepAlive = inspectKeepAlive(repo.config.value),
            splashRuleCount = repo.ruleConfig.splashRuleCount
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val coreFlow = combine(
                repo.config,
                repo.statsVersion,
                _selectedRange,
                _refreshTick,
                QingPingAccessibilityService.isRunning
            ) { config, _, range, _, _ ->
                Pair(config, range)
            }

            val serviceStatus = combine(
                GuardianForegroundService.isRunning,
                GuardianForegroundService.recoveryChange,
                QingPingAccessibilityService.screenshotCapableFlow
            ) { running, change, screenshotCapable ->
                Triple(running, change, screenshotCapable)
            }
            combine(coreFlow, _installed, repo.writeIssue, serviceStatus) { core, installed, issue, _ ->
                Triple(core, installed, issue)
            }.collect { (core, installed, writeIssue) ->
                val (config, range) = core
                val keepAlive = inspectKeepAlive(config)
                val read = try { withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    Triple(
                        repo.getSummary(now),
                        repo.getAppStats(range, now),
                        config.whitelistPackages.map { appResolver.resolveAppName(it) }.sorted()
                    )
                } } catch (_: android.database.SQLException) { null }
                if (read == null) {
                    _uiState.update { it.copy(config = config, keepAlive = keepAlive, statsReadIssue = true, statsWriteIssue = writeIssue) }
                    return@collect
                }
                val (summary, stats, whitelistNames) = read

                var rangeTotal = 0
                var rangeSplash = 0
                var rangeMistap = 0
                for (item in stats) {
                    rangeTotal += item.totalCount
                    rangeSplash += item.splashCount
                    rangeMistap += item.mistapCount
                }

                _uiState.value = MainUiState(
                    config = config,
                    keepAlive = keepAlive,
                    summary = summary,
                    statsWriteIssue = writeIssue,
                    selectedRange = range,
                    rangeTotal = rangeTotal,
                    rangeSplash = rangeSplash,
                    rangeMistap = rangeMistap,
                    appStats = stats,
                    whitelistPreviewNames = whitelistNames,
                    installedApps = installed.apps,
                    installedAppsLoaded = installed.loaded,
                    splashRuleCount = repo.ruleConfig.splashRuleCount
                )
            }
        }
        refreshStatus()
    }

    private fun inspectKeepAlive(config: AppConfig): KeepAliveStatus {
        return KeepAliveInspector.inspect(appContext, config).copy(
            ocrSupportedOnDevice = AccessibilityScreenCapture.isDeviceSupported(),
            ocrScreenshotCapable = QingPingAccessibilityService.isScreenshotCapable
        )
    }

    fun refreshStatus() {
        val allowStart = KeepAliveInspector.isAccessibilityServiceEnabled(appContext)
        GuardianForegroundService.sync(appContext, allowStartNew = allowStart)
        _refreshTick.update { it + 1L }
    }

    fun loadInstalledApps(forceRefresh: Boolean = true) {
        if (_installed.value.loaded && !forceRefresh) return
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) {
                appResolver.listLaunchableApps(includeSystem = true)
            }
            _installed.value = InstalledSnapshot(apps = apps, loaded = true)
        }
    }

    fun selectStatsRange(range: StatsRange) {
        _selectedRange.value = range
    }

    fun setMasterEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(masterEnabled = enabled) }
        GuardianForegroundService.sync(appContext, allowStartNew = enabled)
        return if (enabled) "已开启全局守护" else "已暂停全局守护"
    }

    fun setSplashSkipEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(splashSkipEnabled = enabled) }
        return if (enabled) "已开启开屏广告自动跳过" else "已关闭开屏广告自动跳过"
    }

    fun setOcrFallbackEnabled(enabled: Boolean, consentAccepted: Boolean): String {
        val updated = repo.setOcrFallbackEnabled(enabled = enabled, consentAccepted = consentAccepted)
        refreshStatus()
        return when {
            updated.ocrFallbackEnabled &&
                AccessibilityScreenCapture.isDeviceSupported() &&
                QingPingAccessibilityService.isRunning.value &&
                !QingPingAccessibilityService.isScreenshotCapable ->
                "已开启本地 OCR 兜底，需在系统无障碍中重开「清屏」生效"
            updated.ocrFallbackEnabled ->
                "已开启自绘广告本地识别（OCR 兜底）"
            else ->
                "已关闭自绘广告本地识别（OCR 兜底）"
        }
    }

    fun setMistapGuardEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(mistapGuardEnabled = enabled) }
        return if (enabled) "已开启误触跳转拦截与拉回" else "已关闭误触跳转拦截"
    }

    fun setMistapWindowSeconds(seconds: Int): String {
        val clamped = seconds.coerceIn(2, 8)
        repo.updateConfig { it.copy(mistapWindowSeconds = clamped) }
        return "开屏保护窗已调整为 ${clamped} 秒"
    }

    /** 返回 Pair(提示文案, 是否需要向系统申请通知权限) */
    fun setKeepAliveNotificationEnabled(enabled: Boolean): Pair<String, Boolean> {
        repo.updateConfig { it.copy(keepAliveNotificationEnabled = enabled) }
        val systemAllowed = NotificationManagerCompat.from(appContext).areNotificationsEnabled()
        val allowStart = enabled && KeepAliveInspector.isAccessibilityServiceEnabled(appContext)
        GuardianForegroundService.sync(appContext, allowStartNew = allowStart)
        _refreshTick.update { it + 1L }
        return when {
            !enabled -> "已关闭常驻守护通知" to false
            !systemAllowed -> "请先授予系统通知权限，常驻守护通知才能显示" to true
            else -> "已开启常驻守护通知" to false
        }
    }

    fun setToastFeedbackEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(toastFeedbackEnabled = enabled) }
        return if (enabled) "拦截时将显示轻提示" else "已设为静默拦截"
    }

    fun setAutoStartConfirmed(confirmed: Boolean): String {
        repo.updateConfig { it.copy(autoStartConfirmed = confirmed) }
        _refreshTick.update { it + 1L }
        return if (confirmed) "已标记开机自启动为就绪" else "已取消自启动就绪标记"
    }

    fun toggleWhitelist(packageName: String): String {
        val added = repo.toggleWhitelist(packageName)
        val appName = appResolver.resolveAppName(packageName)
        return if (added) "已将「$appName」加入白名单" else "已将「$appName」移出白名单"
    }

    suspend fun loadRecentEvents(packageName: String): List<BlockEvent> {
        return withContext(Dispatchers.IO) {
            repo.getRecentEvents(packageName, limit = 15)
        }
    }

    fun clearAppStats(packageName: String, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val appName = withContext(Dispatchers.IO) {
                val label = appResolver.resolveAppName(packageName)
                repo.clearAppStats(packageName)
                label
            }
            GuardianForegroundService.sync(appContext, allowStartNew = false)
            onDone("已清空「$appName」的拦截记录")
        }
    }

    fun clearAllStats(onDone: (String) -> Unit) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.clearAllStats() }
            GuardianForegroundService.sync(appContext, allowStartNew = false)
            onDone("已清空全部拦截统计")
        }
    }
}
