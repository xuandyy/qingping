package com.qingping.app.data

import android.content.Context
import android.os.Build
import com.qingping.app.engine.SkipRuleConfig
import com.qingping.app.engine.rules.ExternalRuleBundle
import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.MergedRuleState
import com.qingping.app.engine.rules.RuleImportPreview
import com.qingping.app.engine.rules.RuleMerger
import com.qingping.app.model.AppBlockStat
import com.qingping.app.model.AppConfig
import com.qingping.app.model.BlockEvent
import com.qingping.app.model.BlockType
import com.qingping.app.model.DiagnosticEvent
import com.qingping.app.model.KeepAliveStatus
import com.qingping.app.model.RuleSource
import com.qingping.app.model.StatsRange
import com.qingping.app.model.StatsSummary
import com.qingping.app.model.VerificationOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors

class QingPingRepository(context: Context, private val db: QingPingDatabaseHelper = QingPingDatabaseHelper(context.applicationContext)) {

    private val appContext = context.applicationContext
    val prefs = QingPingPrefs(appContext)
    val appResolver = InstalledAppResolver(appContext)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val ruleLock = Any()

    val builtinRuleConfig: SkipRuleConfig = loadBundledRules()
    private val ruleGovernanceStore = RuleGovernanceStore(appContext)
    private var externalRuleBundle: ExternalRuleBundle? = ruleGovernanceStore.loadExternalBundle()

    private val _mergedRuleState = MutableStateFlow(
        RuleMerger.merge(builtinRuleConfig, externalRuleBundle, prefs.config.value.disabledRuleKeys)
    )
    val mergedRuleState: StateFlow<MergedRuleState> = _mergedRuleState.asStateFlow()

    val ruleConfig: SkipRuleConfig
        get() = _mergedRuleState.value.effectiveConfig

    @Volatile private var displayTotals: Pair<Long, StatsSummary>? = null
    fun notificationTotals(): StatsSummary? = displayTotals?.takeIf {
        it.first == QingPingDatabaseHelper.startOfDayMs(System.currentTimeMillis())
    }?.second
    private val _writeIssue = MutableStateFlow(false)
    val writeIssue: StateFlow<Boolean> = _writeIssue.asStateFlow()
    private val _statsVersion = MutableStateFlow(0L)
    val statsVersion: StateFlow<Long> = _statsVersion.asStateFlow()
    private val _diagnosticVersion = MutableStateFlow(0L)
    val diagnosticVersion: StateFlow<Long> = _diagnosticVersion.asStateFlow()

    val config: StateFlow<AppConfig> = prefs.config

    private fun loadBundledRules(): SkipRuleConfig {
        val raw = appContext.assets.open("skip_rules.json").bufferedReader().use { it.readText() }
        return SkipRuleConfig.fromJson(raw)
    }

    fun updateConfig(transform: (AppConfig) -> AppConfig): AppConfig {
        return prefs.update(transform)
    }

    fun setOcrFallbackEnabled(enabled: Boolean, consentAccepted: Boolean): AppConfig {
        return prefs.update { current ->
            current.copy(
                ocrConsentAccepted = consentAccepted,
                ocrFallbackEnabled = consentAccepted && enabled
            )
        }
    }

    fun toggleWhitelist(packageName: String): Boolean {
        var added = false
        prefs.update { current ->
            val next = current.whitelistPackages.toMutableSet()
            if (next.contains(packageName)) {
                next.remove(packageName)
                added = false
            } else {
                next.add(packageName)
                added = true
            }
            current.copy(whitelistPackages = next)
        }
        return added
    }

    fun previewExternalRuleImport(
        rawJson: String,
        fallbackBundleName: String = "外部规则包"
    ): RuleImportPreview {
        return ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = rawJson,
            builtinConfig = builtinRuleConfig,
            fallbackBundleName = fallbackBundleName
        )
    }

    fun commitExternalRuleImport(bundle: ExternalRuleBundle): Boolean {
        val saved = synchronized(ruleLock) {
            if (!ruleGovernanceStore.saveExternalBundle(bundle)) {
                false
            } else {
                externalRuleBundle = bundle
                _mergedRuleState.value = RuleMerger.merge(
                    builtinConfig = builtinRuleConfig,
                    externalBundle = externalRuleBundle,
                    disabledRuleKeys = prefs.config.value.disabledRuleKeys
                )
                true
            }
        }
        recordDiagnosticAsync(
            packageName = appContext.packageName,
            activityName = null,
            stage = "RULE_GOVERNANCE",
            outcomeCode = if (saved) "IMPORT_COMMITTED" else "IMPORT_FAILED",
            reasonCode = if (saved) "external_bundle_imported" else "storage_write_failed",
            ruleSource = RuleSource.EXTERNAL,
            ruleLabel = bundle.bundleName
        )
        return saved
    }

    fun setRuleEnabled(ruleKey: String, enabled: Boolean): MergedRuleState {
        return synchronized(ruleLock) {
            val updated = updateConfig { current ->
                val next = current.disabledRuleKeys.toMutableSet()
                if (enabled) {
                    next.remove(ruleKey)
                } else {
                    next.add(ruleKey)
                }
                current.copy(disabledRuleKeys = next)
            }
            val merged = RuleMerger.merge(
                builtinConfig = builtinRuleConfig,
                externalBundle = externalRuleBundle,
                disabledRuleKeys = updated.disabledRuleKeys
            )
            _mergedRuleState.value = merged
            merged
        }
    }

    fun clearExternalRules(): Boolean {
        val cleared = synchronized(ruleLock) {
            if (!ruleGovernanceStore.clearExternalBundle()) {
                false
            } else {
                externalRuleBundle = null
                val externalPrefix = "${RuleSource.EXTERNAL.name}:"
                val updated = updateConfig { current ->
                    val pruned = current.disabledRuleKeys
                        .filterNot { it.startsWith(externalPrefix) }
                        .toSet()
                    current.copy(disabledRuleKeys = pruned)
                }
                _mergedRuleState.value = RuleMerger.merge(
                    builtinConfig = builtinRuleConfig,
                    externalBundle = null,
                    disabledRuleKeys = updated.disabledRuleKeys
                )
                true
            }
        }
        recordDiagnosticAsync(
            packageName = appContext.packageName,
            activityName = null,
            stage = "RULE_GOVERNANCE",
            outcomeCode = if (cleared) "EXTERNAL_CLEARED" else "CLEAR_EXTERNAL_FAILED",
            reasonCode = if (cleared) "external_rules_cleared" else "storage_delete_failed",
            ruleSource = RuleSource.EXTERNAL
        )
        return cleared
    }

    fun resetRuleGovernance(): Boolean {
        val reset = synchronized(ruleLock) {
            if (!ruleGovernanceStore.clearExternalBundle()) {
                false
            } else {
                externalRuleBundle = null
                val updated = updateConfig { current ->
                    current.copy(disabledRuleKeys = emptySet())
                }
                _mergedRuleState.value = RuleMerger.merge(
                    builtinConfig = builtinRuleConfig,
                    externalBundle = null,
                    disabledRuleKeys = updated.disabledRuleKeys
                )
                true
            }
        }
        recordDiagnosticAsync(
            packageName = appContext.packageName,
            activityName = null,
            stage = "RULE_GOVERNANCE",
            outcomeCode = if (reset) "GOVERNANCE_RESET" else "RESET_FAILED",
            reasonCode = if (reset) "rule_governance_reset" else "storage_delete_failed",
            ruleSource = RuleSource.BUILTIN
        )
        return reset
    }

    fun resolveRuleSourceForPackage(
        packageName: String,
        scopedRuleMatched: Boolean = false,
        ruleLabel: String? = null
    ): RuleSource {
        val hasEnabledExternal = _mergedRuleState.value.governedRules.any {
            if (it.packageName != packageName || it.source != RuleSource.EXTERNAL || !it.enabled) {
                return@any false
            }
            val hasScopeConstraint = it.scopedSplash?.hasAnyConstraint == true
            if (!hasScopeConstraint || scopedRuleMatched) {
                true
            } else {
                !ruleLabel.isNullOrBlank() &&
                    (ruleLabel.startsWith("限定开屏规则 · ") || ruleLabel.startsWith("专属规则 · "))
            }
        }
        return if (hasEnabledExternal) RuleSource.EXTERNAL else RuleSource.BUILTIN
    }

    fun recordBlockAsync(
        packageName: String,
        blockType: BlockType,
        ruleLabel: String,
        targetPackage: String? = null,
        timestampMs: Long = System.currentTimeMillis(),
        verificationOutcome: VerificationOutcome = VerificationOutcome.CONFIRMED_SKIPPED,
        ruleSource: RuleSource = RuleSource.BUILTIN,
        onRecorded: (() -> Unit)? = null
    ) {
        ioExecutor.execute {
            val rowId = try {
                db.insertEvent(
                    BlockEvent(
                        packageName = packageName,
                        blockType = blockType,
                        ruleLabel = ruleLabel,
                        targetPackage = targetPackage,
                        timestampMs = timestampMs,
                        verificationOutcome = verificationOutcome,
                        ruleSource = ruleSource
                    )
                )
            } catch (e: android.database.SQLException) {
                android.util.Log.w("QingPingStats", "Record failed: " + e.javaClass.simpleName)
                -1L
            }
            if (rowId <= 0L) {
                _writeIssue.value = true
                return@execute
            }
            _writeIssue.value = false
            try { getSummary() } catch (_: android.database.SQLException) { displayTotals = null }
            _statsVersion.update { it + 1L }
            onRecorded?.invoke()
        }
    }

    fun recordDiagnosticAsync(
        packageName: String,
        activityName: String?,
        stage: String,
        outcomeCode: String,
        reasonCode: String,
        ruleSource: RuleSource = RuleSource.BUILTIN,
        ruleLabel: String = "",
        timestampMs: Long = System.currentTimeMillis()
    ) {
        ioExecutor.execute {
            val event = DiagnosticEvent(
                timestampMs = timestampMs,
                packageName = DiagnosticLogExporter.sanitizeCode(packageName, 128),
                activitySimpleName = DiagnosticLogExporter.sanitizeActivitySimpleName(activityName),
                stage = DiagnosticLogExporter.sanitizeCode(stage, 32),
                outcomeCode = DiagnosticLogExporter.sanitizeCode(outcomeCode, 40),
                reasonCode = DiagnosticLogExporter.sanitizeCode(reasonCode, 64),
                ruleSource = ruleSource,
                ruleLabel = DiagnosticLogExporter.sanitizeCode(ruleLabel, 64)
            )
            val rowId = try {
                db.insertDiagnostic(event, nowMs = timestampMs)
            } catch (e: android.database.SQLException) {
                android.util.Log.w("QingPingDiag", "Diagnostic insert failed: " + e.javaClass.simpleName)
                -1L
            }
            if (rowId > 0L) {
                _diagnosticVersion.update { it + 1L }
            }
        }
    }

    @Synchronized
    fun getDiagnosticCount(): Int = db.countDiagnostics()

    @Synchronized
    fun clearDiagnostics() {
        db.clearDiagnostics()
        _diagnosticVersion.update { it + 1L }
    }

    @Synchronized
    fun buildDiagnosticExportJson(
        keepAlive: KeepAliveStatus,
        appVersionName: String,
        appVersionCode: Int
    ): String {
        val state = _mergedRuleState.value
        val payload = DiagnosticExportPayload(
            exportedAtMs = System.currentTimeMillis(),
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            androidSdkInt = Build.VERSION.SDK_INT,
            deviceBrand = Build.BRAND.orEmpty(),
            deviceModel = Build.MODEL.orEmpty(),
            keepAlive = keepAlive,
            builtinRuleCount = state.builtinCount,
            externalRuleCount = state.externalCount,
            disabledRuleCount = state.disabledCount,
            conflictRuleCount = state.conflictCount,
            externalBundleName = state.externalBundleName,
            externalBundleVersion = state.externalBundleVersion,
            recentBlockEvents = db.queryRecentAllEvents(100),
            recentDiagnostics = db.queryRecentDiagnostics(200)
        )
        return DiagnosticLogExporter.buildRedactedJson(payload)
    }

    @Synchronized
    fun getSummary(nowMs: Long = System.currentTimeMillis()): StatsSummary =
        db.querySummary(nowMs).also { displayTotals = QingPingDatabaseHelper.startOfDayMs(nowMs) to it }

    fun getAppStats(range: StatsRange, nowMs: Long = System.currentTimeMillis()): List<AppBlockStat> {
        return db.queryAppStats(range, nowMs).map { stat ->
            stat.copy(appName = appResolver.resolveAppName(stat.packageName))
        }
    }

    fun getRecentEvents(packageName: String, limit: Int = 20): List<BlockEvent> =
        db.queryRecentEvents(packageName, limit)

    @Synchronized
    fun clearAppStats(packageName: String): Int {
        val deleted = db.deleteAppStats(packageName)
        if (deleted > 0) {
            displayTotals = null
            _statsVersion.update { it + 1L }
        }
        return deleted
    }

    @Synchronized
    fun clearAllStats(): Int {
        val deleted = db.clearAllStats()
        if (deleted > 0) {
            displayTotals = null
            _statsVersion.update { it + 1L }
        }
        return deleted
    }
}
