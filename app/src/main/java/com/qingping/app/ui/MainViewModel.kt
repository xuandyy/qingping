package com.qingping.app.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.qingping.app.BuildConfig
import com.qingping.app.QingPingApp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.engine.SkipRuleConfig
import com.qingping.app.engine.rules.MergedRuleState
import com.qingping.app.engine.rules.OcrRegionHint
import com.qingping.app.engine.rules.RuleImportPreview
import com.qingping.app.engine.rules.customOcrRuleKey
import java.util.Locale
import com.qingping.app.model.AppBlockStat
import com.qingping.app.model.AppConfig
import com.qingping.app.model.BlockEvent
import com.qingping.app.model.InstalledAppInfo
import com.qingping.app.model.KeepAliveStatus
import com.qingping.app.model.ShizukuAvailability
import com.qingping.app.model.StatsRange
import com.qingping.app.model.StatsSummary
import com.qingping.app.ocr.AccessibilityScreenCapture
import com.qingping.app.service.AccessibilitySelfHealer
import com.qingping.app.service.AccessibilitySelfHealer.SelfHealResult
import com.qingping.app.service.GuardianForegroundService
import com.qingping.app.service.KeepAliveInspector
import com.qingping.app.service.QingPingAccessibilityService
import com.qingping.app.service.ShizukuGrantHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

private val EmptySkipRuleConfig = SkipRuleConfig(
    version = 2,
    globalSkipKeywords = emptyList(),
    excludedSkipPhrases = emptyList(),
    jumpDialogHints = emptyList(),
    jumpDialogSafeTargetHints = emptyList(),
    jumpDialogCancelLabels = emptyList(),
    defaultSafeBridgePackages = emptySet(),
    appRulesByPackage = emptyMap()
)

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
    val splashRuleCount: Int = 0,
    val ruleState: MergedRuleState = MergedRuleState(EmptySkipRuleConfig, emptyList(), 0, 0, 0, 0, 0),
    val diagnosticCount: Int = 0,
    val pendingImportPreview: RuleImportPreview? = null
)

private data class InstalledSnapshot(
    val apps: List<InstalledAppInfo>,
    val loaded: Boolean
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repo = QingPingApp.from(appContext).repository
    val appResolver: InstalledAppResolver = repo.appResolver
    val builtinExcludedPhrases: Set<String> = repo.builtinRuleConfig.excludedSkipPhrases.toSet()

    private val _selectedRange = MutableStateFlow(StatsRange.ALL)
    private val _refreshTick = MutableStateFlow(0L)
    private val _installed = MutableStateFlow(InstalledSnapshot(emptyList(), false))
    private val _pendingImportPreview = MutableStateFlow<RuleImportPreview?>(null)
    private val _statusMessage = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val statusMessage: SharedFlow<String> = _statusMessage.asSharedFlow()

    @Volatile
    private var pendingShizukuGrant = false
    private var unregisterShizukuCallbacks: (() -> Unit)? = null

    private val _uiState = MutableStateFlow(
        MainUiState(
            config = repo.config.value,
            keepAlive = inspectKeepAlive(repo.config.value),
            splashRuleCount = repo.mergedRuleState.value.activeCount,
            ruleState = repo.mergedRuleState.value
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        unregisterShizukuCallbacks = ShizukuGrantHelper.registerLifecycleCallbacks(
            onBinderChanged = {
                _refreshTick.update { it + 1L }
            },
            onPermissionResult = { granted ->
                _refreshTick.update { it + 1L }
                val shouldContinue = pendingShizukuGrant
                pendingShizukuGrant = false
                if (granted) {
                    if (shouldContinue) {
                        executeShizukuGrant()
                    }
                } else {
                    emitStatusMessage("未获得 Shizuku 授权，可稍后重试或改用电脑 ADB 命令")
                }
            }
        )

        // 1. 轻量内存状态流（配置、保活、规则与界面预览，不触发数据库查询）
        viewModelScope.launch {
            val statusFlow = combine(
                repo.config,
                _refreshTick,
                QingPingAccessibilityService.isRunning,
                GuardianForegroundService.isRunning,
                GuardianForegroundService.recoveryChange
            ) { config, _, _, _, _ ->
                config
            }

            val extraStatusFlow = combine(
                QingPingAccessibilityService.screenshotCapableFlow,
                AccessibilitySelfHealer.isHealing,
                repo.writeIssue,
                _installed
            ) { _, _, writeIssue, installed ->
                Pair(writeIssue, installed)
            }

            val governanceFlow = combine(
                repo.mergedRuleState,
                _pendingImportPreview
            ) { ruleState, pendingPreview ->
                Pair(ruleState, pendingPreview)
            }

            combine(
                statusFlow,
                extraStatusFlow,
                governanceFlow
            ) { config, (writeIssue, installed), (ruleState, pendingPreview) ->
                Triple(config, Pair(writeIssue, installed), Pair(ruleState, pendingPreview))
            }.collect { (config, extra, governance) ->
                val (writeIssue, installed) = extra
                val (ruleState, pendingPreview) = governance
                val keepAlive = inspectKeepAlive(config)
                _uiState.update {
                    it.copy(
                        config = config,
                        keepAlive = keepAlive,
                        statsWriteIssue = writeIssue,
                        installedApps = installed.apps,
                        installedAppsLoaded = installed.loaded,
                        splashRuleCount = ruleState.activeCount,
                        ruleState = ruleState,
                        pendingImportPreview = pendingPreview
                    )
                }
            }
        }

        // 2. 统计查询流（仅在统计写入、切换时间区间或手动/前台刷新时查询 SQLite）
        viewModelScope.launch {
            combine(
                repo.statsVersion,
                _selectedRange,
                _refreshTick
            ) { _, range, _ ->
                range
            }.collect { range ->
                val read = try {
                    withContext(Dispatchers.IO) {
                        val now = System.currentTimeMillis()
                        Pair(repo.getSummary(now), repo.getAppStats(range, now))
                    }
                } catch (_: android.database.SQLException) {
                    null
                }
                if (read == null) {
                    _uiState.update {
                        it.copy(
                            selectedRange = range,
                            statsReadIssue = true
                        )
                    }
                    return@collect
                }
                val (summary, stats) = read
                var rangeTotal = 0
                var rangeSplash = 0
                var rangeMistap = 0
                for (item in stats) {
                    rangeTotal += item.totalCount
                    rangeSplash += item.splashCount
                    rangeMistap += item.mistapCount
                }
                _uiState.update {
                    it.copy(
                        summary = summary,
                        statsReadIssue = false,
                        selectedRange = range,
                        rangeTotal = rangeTotal,
                        rangeSplash = rangeSplash,
                        rangeMistap = rangeMistap,
                        appStats = stats
                    )
                }
            }
        }

        // 3. 诊断计数流（仅诊断表变更时查询）
        viewModelScope.launch {
            repo.diagnosticVersion.collect {
                val diagCount = try {
                    withContext(Dispatchers.IO) { repo.getDiagnosticCount() }
                } catch (_: android.database.SQLException) {
                    return@collect
                }
                _uiState.update { it.copy(diagnosticCount = diagCount) }
            }
        }

        // 4. 白名单展示名称流（仅白名单集合变化时解析应用名）
        viewModelScope.launch {
            repo.config
                .map { it.whitelistPackages }
                .distinctUntilChanged()
                .collect { packages ->
                    val whitelistNames = withContext(Dispatchers.IO) {
                        packages.map { appResolver.resolveAppName(it) }.sorted()
                    }
                    _uiState.update { it.copy(whitelistPreviewNames = whitelistNames) }
                }
        }
        refreshStatus()
    }

    override fun onCleared() {
        unregisterShizukuCallbacks?.invoke()
        unregisterShizukuCallbacks = null
        super.onCleared()
    }

    private fun emitStatusMessage(message: String) {
        _statusMessage.tryEmit(message)
    }

    private fun inspectKeepAlive(config: AppConfig): KeepAliveStatus {
        return KeepAliveInspector.inspect(appContext, config).copy(
            ocrSupportedOnDevice = AccessibilityScreenCapture.isDeviceSupported(),
            ocrScreenshotCapable = QingPingAccessibilityService.isScreenshotCapable,
            selfHealInProgress = AccessibilitySelfHealer.isHealing.value
        )
    }

    fun refreshStatus(allowAutoSelfHeal: Boolean = true) {
        val accessibilityEnabled = KeepAliveInspector.isAccessibilityServiceEnabled(appContext)
        GuardianForegroundService.sync(appContext, allowStartNew = accessibilityEnabled)
        _refreshTick.update { it + 1L }

        if (allowAutoSelfHeal &&
            accessibilityEnabled &&
            !QingPingAccessibilityService.isRunning.value &&
            AccessibilitySelfHealer.hasWriteSecureSettings(appContext)
        ) {
            viewModelScope.launch {
                when (val result = AccessibilitySelfHealer.attemptRebindIfNeeded(appContext, force = false)) {
                    is SelfHealResult.Triggered -> {
                        if (result.reconnected) {
                            refreshStatus(allowAutoSelfHeal = false)
                            emitStatusMessage("已自动重连无障碍服务")
                        } else {
                            _refreshTick.update { it + 1L }
                        }
                    }
                    else -> {
                        _refreshTick.update { it + 1L }
                    }
                }
            }
        }
    }

    fun triggerManualSelfHeal() {
        viewModelScope.launch {
            when (val result = AccessibilitySelfHealer.attemptRebindIfNeeded(appContext, force = true)) {
                is SelfHealResult.Triggered -> {
                    refreshStatus(allowAutoSelfHeal = false)
                    if (result.reconnected) {
                        emitStatusMessage("已自动重连无障碍服务")
                    } else {
                        emitStatusMessage("已尝试自动重连但暂未恢复，请在系统无障碍中关闭再重新开启「清屏」")
                    }
                }
                SelfHealResult.AlreadyAlive -> {
                    _refreshTick.update { it + 1L }
                    emitStatusMessage("无障碍服务已在运行中")
                }
                SelfHealResult.NotEnabledInSettings -> {
                    _refreshTick.update { it + 1L }
                    emitStatusMessage("系统无障碍开关尚未开启，请先前往系统设置打开「清屏」")
                }
                SelfHealResult.MissingPermission -> {
                    _refreshTick.update { it + 1L }
                    emitStatusMessage("尚未授予断连自动重连权限，可在设置页通过 Shizuku 或 ADB 授权")
                }
                SelfHealResult.CooldownActive -> {
                    emitStatusMessage("刚刚已尝试重连，请稍候片刻再试")
                }
                SelfHealResult.AlreadyInProgress -> {
                    emitStatusMessage("正在尝试重连无障碍服务，请稍候")
                }
                is SelfHealResult.Failed -> {
                    _refreshTick.update { it + 1L }
                    val reason = result.reason.takeIf { it.isNotBlank() }
                    emitStatusMessage(
                        if (reason != null) {
                            "自动重连未成功（$reason），请手动重开一次无障碍开关"
                        } else {
                            "自动重连未成功，请手动重开一次无障碍开关"
                        }
                    )
                }
            }
        }
    }

    fun requestShizukuAutoGrant() {
        val keepAlive = inspectKeepAlive(repo.config.value)
        if (keepAlive.writeSecureSettingsGranted) {
            _refreshTick.update { it + 1L }
            emitStatusMessage("已具备断连自动重连权限，无需重复授权")
            return
        }
        when (keepAlive.shizukuAvailability) {
            ShizukuAvailability.READY -> {
                executeShizukuGrant()
            }
            ShizukuAvailability.NEED_PERMISSION -> {
                pendingShizukuGrant = true
                val requested = ShizukuGrantHelper.requestShizukuPermission()
                if (!requested) {
                    pendingShizukuGrant = false
                    emitStatusMessage("无法唤起 Shizuku 授权弹窗，请检查 Shizuku 运行状态后重试")
                }
            }
            ShizukuAvailability.NOT_RUNNING -> {
                KeepAliveInspector.openShizukuApp(appContext)
                emitStatusMessage("请先在 Shizuku 中通过无线调试启动服务，再返回点击一键授权")
            }
            ShizukuAvailability.NOT_INSTALLED -> {
                emitStatusMessage("未检测到 Shizuku，可先安装 Shizuku，或使用下方电脑 ADB 命令授权")
            }
        }
    }

    fun executeShizukuGrant() {
        viewModelScope.launch {
            val result = ShizukuGrantHelper.grantWriteSecureSettingsViaShizuku(appContext)
            result.onSuccess {
                refreshStatus(allowAutoSelfHeal = false)
                val disconnected = KeepAliveInspector.isAccessibilityServiceEnabled(appContext) &&
                    !QingPingAccessibilityService.isRunning.value
                if (disconnected) {
                    val healResult = AccessibilitySelfHealer.attemptRebindIfNeeded(appContext, force = true)
                    refreshStatus(allowAutoSelfHeal = false)
                    if (healResult is SelfHealResult.Triggered && healResult.reconnected) {
                        emitStatusMessage("授权成功并已自动重连无障碍！后续划掉后台再打开时会自动重连")
                    } else {
                        emitStatusMessage("授权成功！后续划掉后台再打开时会自动重连无障碍")
                    }
                } else {
                    emitStatusMessage("授权成功！后续划掉后台再打开时会自动重连无障碍")
                }
            }.onFailure { error ->
                _refreshTick.update { it + 1L }
                val reason = error.message?.takeIf { it.isNotBlank() }
                emitStatusMessage(
                    if (reason != null) {
                        "Shizuku 授权失败（$reason），可稍后重试或改用电脑 ADB 命令"
                    } else {
                        "Shizuku 授权失败，请检查 Shizuku 状态或改用电脑 ADB 命令"
                    }
                )
            }
        }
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

    fun setWarmResumeSkipEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(warmResumeSkipEnabled = enabled) }
        return if (enabled) "已开启后台切回广告跳过" else "已关闭后台切回广告跳过"
    }

    fun setMiniProgramOcrEnabled(enabled: Boolean): String {
        repo.updateConfig { it.copy(miniProgramOcrEnabled = enabled) }
        return if (enabled) "已开启微信/支付宝小程序开屏补查" else "已关闭小程序开屏补查"
    }

    fun setRuleEnabled(ruleKey: String, enabled: Boolean): String {
        repo.setRuleEnabled(ruleKey, enabled)
        return if (enabled) "已启用该规则" else "已禁用该规则"
    }

    fun clearExternalRules(): String {
        val cleared = repo.clearExternalRules()
        return if (cleared) "已清空外部规则" else "当前没有外部规则可清空"
    }

    fun resetRuleGovernance(): String {
        repo.resetRuleGovernance()
        return "已恢复默认规则配置"
    }

    fun previewExternalRuleFromUri(uri: Uri) {
        viewModelScope.launch {
            val preview = withContext(Dispatchers.IO) {
                val displayName = resolveDisplayName(uri)
                try {
                    val stream = appContext.contentResolver.openInputStream(uri)
                    if (stream == null) {
                        return@withContext RuleImportPreview(
                            bundleName = displayName,
                            bundleVersion = "",
                            acceptedCount = 0,
                            rejectedEntries = emptyList(),
                            conflictingPackages = emptyList(),
                            candidateBundle = null,
                            fatalError = "无法读取所选文件，请确认文件未被移动或删除"
                        )
                    }
                    val bytes = stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_EXTERNAL_RULE_READ_BYTES) {
                                return@withContext RuleImportPreview(
                                    bundleName = displayName,
                                    bundleVersion = "",
                                    acceptedCount = 0,
                                    rejectedEntries = emptyList(),
                                    conflictingPackages = emptyList(),
                                    candidateBundle = null,
                                    fatalError = "文件超出大小限制（上限 1 MB），仅支持导入清屏原生 JSON 规则包"
                                )
                            }
                            out.write(buf, 0, read)
                        }
                        out.toByteArray()
                    }
                    val rawJson = String(bytes, Charsets.UTF_8)
                    repo.previewExternalRuleImport(rawJson, displayName)
                } catch (_: Exception) {
                    RuleImportPreview(
                        bundleName = displayName,
                        bundleVersion = "",
                        acceptedCount = 0,
                        rejectedEntries = emptyList(),
                        conflictingPackages = emptyList(),
                        candidateBundle = null,
                        fatalError = "读取规则文件失败，请确认选择的是有效的 UTF-8 JSON 文件"
                    )
                }
            }
            _pendingImportPreview.value = preview
        }
    }

    fun dismissImportPreview() {
        _pendingImportPreview.value = null
    }

    fun confirmExternalRuleImport() {
        val preview = _pendingImportPreview.value ?: return
        val bundle = preview.candidateBundle ?: run {
            _pendingImportPreview.value = null
            return
        }
        _pendingImportPreview.value = null
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                repo.commitExternalRuleImport(bundle)
            }
            emitStatusMessage(
                if (saved) {
                    val pageCount = bundle.rules.size
                    val ocrCount = bundle.ocrRules.size
                    when {
                        pageCount > 0 && ocrCount > 0 ->
                            "已导入外部规则（页面 ${pageCount} 条 · OCR ${ocrCount} 条）"
                        ocrCount > 0 ->
                            "已导入外部 OCR 规则（${ocrCount} 条）"
                        else ->
                            "已导入外部规则（${pageCount} 条）"
                    }
                } else {
                    "外部规则写入失败，请检查本机可用空间后重试"
                }
            )
        }
    }

    fun saveScreenshotTeachRule(
        packageName: String,
        appName: String,
        skipKeywords: List<String>,
        adEvidenceKeywords: List<String>,
        regionHint: OcrRegionHint
    ): String? {
        val targetScopeKey = customOcrRuleKey(packageName)
        val existing = repo.mergedRuleState.value.localCustomOcrRules
            .firstOrNull { it.scopeKey == targetScopeKey }

        val mergedSkips = (existing?.skipKeywords.orEmpty() + skipKeywords)
            .distinctBy { it.trim().replace(" ", "").lowercase(Locale.ROOT) }
        val mergedEvidence = (existing?.adEvidenceKeywords.orEmpty() + adEvidenceKeywords)
            .distinctBy { it.trim().replace(" ", "").lowercase(Locale.ROOT) }
        val resolvedRegion = when {
            skipKeywords.isNotEmpty() -> regionHint
            existing != null -> existing.regionHint
            else -> regionHint
        }
        val resolvedAppName = appName.trim().ifEmpty {
            existing?.appName?.ifBlank { null } ?: appResolver.resolveAppName(packageName)
        }

        val result = repo.upsertLocalCustomOcrRule(
            packageName = packageName,
            appName = resolvedAppName,
            skipKeywords = mergedSkips,
            adEvidenceKeywords = mergedEvidence,
            regionHint = resolvedRegion
        )
        return result.fold(
            onSuccess = {
                emitStatusMessage("已为「$resolvedAppName」保存自定义 OCR 规则")
                null
            },
            onFailure = { err ->
                err.message ?: "保存自定义 OCR 规则失败"
            }
        )
    }

    fun addCustomOcrWord(
        packageName: String?,
        appName: String,
        word: String,
        isSkipWord: Boolean,
        regionHint: OcrRegionHint
    ): String? {
        val resolvedAppName = if (packageName.isNullOrBlank()) {
            ""
        } else {
            appName.trim().ifEmpty { appResolver.resolveAppName(packageName) }
        }
        val result = repo.addCustomOcrWord(
            packageName = packageName,
            appName = resolvedAppName,
            word = word,
            isSkipWord = isSkipWord,
            regionHint = regionHint
        )
        return result.fold(
            onSuccess = {
                val typeLabel = if (isSkipWord) "跳过词" else "广告证据词"
                emitStatusMessage("已添加$typeLabel「${word.trim()}」")
                null
            },
            onFailure = { err ->
                err.message ?: "添加自定义词失败"
            }
        )
    }

    fun removeCustomOcrWord(
        packageName: String?,
        word: String,
        isSkipWord: Boolean
    ) {
        repo.removeCustomOcrWord(packageName, word, isSkipWord)
        emitStatusMessage("已移除「$word」")
    }

    fun deleteLocalCustomOcrRule(packageName: String?) {
        repo.deleteLocalCustomOcrRule(packageName)
        emitStatusMessage("已删除自定义 OCR 规则")
    }

    fun exportRulePackToUri(uri: Uri) {
        viewModelScope.launch {
            val exported = withContext(Dispatchers.IO) {
                try {
                    val json = repo.exportOcrAndExternalRulePackJson()
                    val out = appContext.contentResolver.openOutputStream(uri, "wt")
                        ?: appContext.contentResolver.openOutputStream(uri)
                        ?: return@withContext false
                    out.use { stream ->
                        stream.write(json.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    }
                    true
                } catch (_: Exception) {
                    false
                }
            }
            emitStatusMessage(
                if (exported) "已导出规则包（仅含规则 JSON，不含图片）" else "导出规则包失败，请重试"
            )
        }
    }

    fun exportDiagnosticLogToUri(uri: Uri) {
        val keepAlive = _uiState.value.keepAlive
        viewModelScope.launch {
            val exported = withContext(Dispatchers.IO) {
                try {
                    val json = repo.buildDiagnosticExportJson(
                        keepAlive = keepAlive,
                        appVersionName = BuildConfig.VERSION_NAME,
                        appVersionCode = BuildConfig.VERSION_CODE
                    )
                    val out = appContext.contentResolver.openOutputStream(uri, "wt")
                        ?: appContext.contentResolver.openOutputStream(uri)
                        ?: return@withContext false
                    out.use { stream ->
                        stream.write(json.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    }
                    true
                } catch (_: Exception) {
                    false
                }
            }
            emitStatusMessage(
                if (exported) "已导出脱敏诊断日志" else "导出脱敏诊断日志失败，请重试"
            )
        }
    }

    fun clearDiagnosticLogs() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                repo.clearDiagnostics()
            }
            emitStatusMessage("已清空本地脱敏诊断日志")
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        val fallback = "外部规则包"
        return try {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val name = if (idx >= 0) cursor.getString(idx)?.trim() else null
                    if (!name.isNullOrBlank()) {
                        name.removeSuffix(".json").ifBlank { name }
                    } else {
                        fallback
                    }
                } else {
                    fallback
                }
            } ?: fallback
        } catch (_: Exception) {
            fallback
        }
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

    companion object {
        private const val MAX_EXTERNAL_RULE_READ_BYTES = 1_153_434 // ~1.1 MB 硬上限防止 OOM
    }
}
