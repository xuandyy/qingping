package com.qingping.app.ui

import android.app.Application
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
import com.qingping.app.service.GuardianForegroundService
import com.qingping.app.service.KeepAliveInspector
import com.qingping.app.service.QingPingAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class MainUiState(
    val config: AppConfig = AppConfig(),
    val keepAlive: KeepAliveStatus = KeepAliveStatus(),
    val summary: StatsSummary = StatsSummary(),
    val selectedRange: StatsRange = StatsRange.ALL,
    val rangeTotal: Int = 0,
    val rangeSplash: Int = 0,
    val rangeMistap: Int = 0,
    val appStats: List<AppBlockStat> = emptyList(),
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val installedAppsLoaded: Boolean = false,
    val totalBuiltInRules: Int = 0
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repo = QingPingApp.from(appContext).repository
    val appResolver: InstalledAppResolver = repo.appResolver

    private val _selectedRange = MutableStateFlow(StatsRange.ALL)
    private val _keepAlive = MutableStateFlow(
        KeepAliveInspector.inspect(appContext, repo.config.value.autoStartConfirmed)
    )
    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    private val _installedAppsLoaded = MutableStateFlow(false)

    private val _uiState = MutableStateFlow(
        MainUiState(
            config = repo.config.value,
            keepAlive = _keepAlive.value,
            totalBuiltInRules = repo.ruleConfig.totalRuleCount
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                repo.config,
                repo.statsVersion,
                _selectedRange,
                _keepAlive,
                QingPingAccessibilityService.isRunning
            ) { config, _, range, keepAlive, serviceAlive ->
                Triple(config, range, keepAlive.copy(accessibilityServiceAlive = serviceAlive))
            }.collect { (config, range, keepAlive) ->
                val (summary, stats, totals) = withContext(Dispatchers.IO) {
                    Triple(
                        repo.getSummary(),
                        repo.getAppStats(range),
                        repo.getRangeTotals(range)
                    )
                }
                _uiState.value = _uiState.value.copy(
                    config = config,
                    keepAlive = keepAlive,
                    summary = summary,
                    selectedRange = range,
                    rangeTotal = totals.first,
                    rangeSplash = totals.second,
                    rangeMistap = totals.third,
                    appStats = stats,
                    installedApps = _installedApps.value,
                    installedAppsLoaded = _installedAppsLoaded.value,
                    totalBuiltInRules = repo.ruleConfig.totalRuleCount
                )
            }
        }
        refreshStatus()
    }

    fun refreshStatus() {
        val status = KeepAliveInspector.inspect(appContext, repo.config.value.autoStartConfirmed)
        _keepAlive.value = status
        GuardianForegroundService.sync(appContext)
    }

    fun loadInstalledAppsIfNeeded(force: Boolean = false) {
        if (_installedAppsLoaded.value && !force) return
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) {
                appResolver.listLaunchableApps(includeSystem = false)
            }
            _installedApps.value = apps
            _installedAppsLoaded.value = true
            _uiState.value = _uiState.value.copy(
                installedApps = apps,
                installedAppsLoaded = true
            )
        }
    }

    fun selectStatsRange(range: StatsRange) {
        _selectedRange.value = range
    }

    fun setMasterEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(masterEnabled = enabled) }
        GuardianForegroundService.sync(appContext)
        return if (enabled) "已开启全局守护" else "已暂停全局守护"
    }

    fun setSplashSkipEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(splashSkipEnabled = enabled) }
        return if (enabled) "已开启开屏广告自动跳过" else "已关闭开屏广告自动跳过"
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

    fun setKeepAliveNotificationEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(keepAliveNotificationEnabled = enabled) }
        GuardianForegroundService.sync(appContext)
        refreshStatus()
        return if (enabled) "已开启常驻守护通知" else "已关闭常驻守护通知"
    }

    fun setToastFeedbackEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(toastFeedbackEnabled = enabled) }
        return if (enabled) "拦截时将显示轻提示" else "已设为静默拦截"
    }

    fun setAutoStartConfirmed(confirmed: Boolean): String {
        repo.updateConfig { it.copy(autoStartConfirmed = confirmed) }
        refreshStatus()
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
            val appName = appResolver.resolveAppName(packageName)
            withContext(Dispatchers.IO) { repo.clearAppStats(packageName) }
            onDone("已清空「$appName」的拦截记录")
        }
    }

    fun clearAllStats(onDone: (String) -> Unit) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.clearAllStats() }
            GuardianForegroundService.sync(appContext)
            onDone("已清空全部拦截统计")
        }
    }
}
