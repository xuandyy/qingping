package com.qingping.app.data

import android.content.Context
import android.os.Build
import com.qingping.app.engine.SkipRuleConfig
import com.qingping.app.engine.rules.CustomOcrRule
import com.qingping.app.engine.rules.CustomOcrRuleOrigin
import com.qingping.app.engine.rules.ExternalRuleBundle
import com.qingping.app.engine.rules.ExternalRuleJsonCodec
import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.MergedRuleState
import com.qingping.app.engine.rules.OcrCustomRuleValidator
import com.qingping.app.engine.rules.OcrRegionHint
import com.qingping.app.engine.rules.RuleImportPreview
import com.qingping.app.engine.rules.RuleMerger
import com.qingping.app.engine.rules.customOcrRuleKey
import java.util.Locale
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
    private var externalRuleBundle: ExternalRuleBundle? =
        ruleGovernanceStore.loadExternalBundle(builtinRuleConfig)
    private var localCustomOcrRules: List<CustomOcrRule> =
        ruleGovernanceStore.loadLocalCustomOcrRules(builtinRuleConfig)

    private val _mergedRuleState = MutableStateFlow(
        RuleMerger.merge(
            builtinConfig = builtinRuleConfig,
            externalBundle = externalRuleBundle,
            disabledRuleKeys = prefs.config.value.disabledRuleKeys,
            localCustomOcrRules = localCustomOcrRules
        )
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

    private fun refreshMergedRuleStateLocked(
        disabledRuleKeys: Set<String> = prefs.config.value.disabledRuleKeys
    ): MergedRuleState {
        val merged = RuleMerger.merge(
            builtinConfig = builtinRuleConfig,
            externalBundle = externalRuleBundle,
            disabledRuleKeys = disabledRuleKeys,
            localCustomOcrRules = localCustomOcrRules
        )
        _mergedRuleState.value = merged
        return merged
    }

    fun commitExternalRuleImport(bundle: ExternalRuleBundle): Boolean {
        val saved = synchronized(ruleLock) {
            if (!ruleGovernanceStore.saveExternalBundle(bundle)) {
                false
            } else {
                externalRuleBundle = bundle
                refreshMergedRuleStateLocked()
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
            refreshMergedRuleStateLocked(updated.disabledRuleKeys)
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
                refreshMergedRuleStateLocked(updated.disabledRuleKeys)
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
                refreshMergedRuleStateLocked(updated.disabledRuleKeys)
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

    fun upsertLocalCustomOcrRule(
        packageName: String?,
        appName: String,
        skipKeywords: List<String>,
        adEvidenceKeywords: List<String>,
        regionHint: OcrRegionHint
    ): Result<CustomOcrRule> {
        val pkgResult = OcrCustomRuleValidator.validatePackageName(packageName)
        if (!pkgResult.valid) {
            return Result.failure(IllegalArgumentException(pkgResult.errorReason ?: "应用包名校验失败"))
        }
        val normalizedPkg = pkgResult.normalized.takeIf { it.isNotEmpty() }

        val validSkips = ArrayList<String>()
        val seenSkips = HashSet<String>()
        for (raw in skipKeywords) {
            val res = OcrCustomRuleValidator.validateSkipKeyword(raw, builtinRuleConfig.excludedSkipPhrases)
            if (!res.valid) {
                return Result.failure(IllegalArgumentException(res.errorReason ?: "跳过词校验失败"))
            }
            val key = res.normalized.replace(" ", "").lowercase(Locale.ROOT)
            if (seenSkips.add(key)) {
                validSkips.add(res.normalized)
            }
        }
        if (validSkips.size > OcrCustomRuleValidator.MAX_SKIP_KEYWORDS_PER_RULE) {
            return Result.failure(
                IllegalArgumentException("单个规则最多添加 ${OcrCustomRuleValidator.MAX_SKIP_KEYWORDS_PER_RULE} 个跳过词")
            )
        }

        val validEvidence = ArrayList<String>()
        val seenEvidence = HashSet<String>()
        for (raw in adEvidenceKeywords) {
            val res = OcrCustomRuleValidator.validateAdEvidenceKeyword(raw)
            if (!res.valid) {
                return Result.failure(IllegalArgumentException(res.errorReason ?: "广告特征词校验失败"))
            }
            val key = res.normalized.replace(" ", "").lowercase(Locale.ROOT)
            if (seenEvidence.add(key)) {
                validEvidence.add(res.normalized)
            }
        }
        if (validEvidence.size > OcrCustomRuleValidator.MAX_EVIDENCE_KEYWORDS_PER_RULE) {
            return Result.failure(
                IllegalArgumentException("单个规则最多添加 ${OcrCustomRuleValidator.MAX_EVIDENCE_KEYWORDS_PER_RULE} 个广告特征词")
            )
        }

        if (validSkips.isEmpty() && validEvidence.isEmpty()) {
            return Result.failure(IllegalArgumentException("请至少添加一个跳过词或广告特征词"))
        }

        val safeAppName = appName.trim().take(64)
        val rule = CustomOcrRule(
            packageName = normalizedPkg,
            appName = safeAppName,
            skipKeywords = validSkips,
            adEvidenceKeywords = validEvidence,
            regionHint = regionHint,
            enabled = true,
            origin = CustomOcrRuleOrigin.LOCAL
        )
        val targetScopeKey = customOcrRuleKey(normalizedPkg)

        return synchronized(ruleLock) {
            val next = localCustomOcrRules.toMutableList()
            val idx = next.indexOfFirst { customOcrRuleKey(it.packageName) == targetScopeKey }
            if (idx >= 0) {
                next[idx] = rule
            } else {
                if (next.size >= OcrCustomRuleValidator.MAX_CUSTOM_OCR_RULES) {
                    return@synchronized Result.failure(
                        IllegalStateException("自定义 OCR 规则已达上限（最多 ${OcrCustomRuleValidator.MAX_CUSTOM_OCR_RULES} 条）")
                    )
                }
                next.add(rule)
            }
            if (!ruleGovernanceStore.saveLocalCustomOcrRules(next)) {
                return@synchronized Result.failure(IllegalStateException("保存自定义规则失败，请稍后重试"))
            }
            localCustomOcrRules = next
            refreshMergedRuleStateLocked()
            Result.success(rule)
        }
    }

    fun addCustomOcrWord(
        packageName: String?,
        appName: String,
        word: String,
        isSkipWord: Boolean,
        regionHint: OcrRegionHint = OcrRegionHint.ANY_TOP
    ): Result<Unit> {
        val pkgResult = OcrCustomRuleValidator.validatePackageName(packageName)
        if (!pkgResult.valid) {
            return Result.failure(IllegalArgumentException(pkgResult.errorReason ?: "应用包名校验失败"))
        }
        val normalizedPkg = pkgResult.normalized.takeIf { it.isNotEmpty() }

        val wordResult = if (isSkipWord) {
            OcrCustomRuleValidator.validateSkipKeyword(word, builtinRuleConfig.excludedSkipPhrases)
        } else {
            OcrCustomRuleValidator.validateAdEvidenceKeyword(word)
        }
        if (!wordResult.valid) {
            return Result.failure(IllegalArgumentException(wordResult.errorReason ?: "关键词校验失败"))
        }
        val normalizedWord = wordResult.normalized
        val wordKey = normalizedWord.replace(" ", "").lowercase(Locale.ROOT)
        val targetScopeKey = customOcrRuleKey(normalizedPkg)

        return synchronized(ruleLock) {
            val next = localCustomOcrRules.toMutableList()
            val idx = next.indexOfFirst { customOcrRuleKey(it.packageName) == targetScopeKey }
            val existing = if (idx >= 0) next[idx] else null

            val mergedSkips = existing?.skipKeywords.orEmpty().toMutableList()
            val mergedEvidence = existing?.adEvidenceKeywords.orEmpty().toMutableList()

            if (isSkipWord) {
                val alreadyExists = mergedSkips.any { it.replace(" ", "").lowercase(Locale.ROOT) == wordKey }
                if (!alreadyExists) {
                    if (mergedSkips.size >= OcrCustomRuleValidator.MAX_SKIP_KEYWORDS_PER_RULE) {
                        return@synchronized Result.failure(
                            IllegalArgumentException("该应用最多添加 ${OcrCustomRuleValidator.MAX_SKIP_KEYWORDS_PER_RULE} 个跳过词")
                        )
                    }
                    mergedSkips.add(normalizedWord)
                }
            } else {
                val alreadyExists = mergedEvidence.any { it.replace(" ", "").lowercase(Locale.ROOT) == wordKey }
                if (!alreadyExists) {
                    if (mergedEvidence.size >= OcrCustomRuleValidator.MAX_EVIDENCE_KEYWORDS_PER_RULE) {
                        return@synchronized Result.failure(
                            IllegalArgumentException("该应用最多添加 ${OcrCustomRuleValidator.MAX_EVIDENCE_KEYWORDS_PER_RULE} 个广告特征词")
                        )
                    }
                    mergedEvidence.add(normalizedWord)
                }
            }

            val resolvedRegion = when {
                existing == null -> regionHint
                !isSkipWord -> existing.regionHint
                existing.skipKeywords.isEmpty() -> regionHint
                regionHint != OcrRegionHint.ANY_TOP -> regionHint
                else -> existing.regionHint
            }
            val resolvedAppName = appName.trim().take(64).ifEmpty { existing?.appName.orEmpty() }
            val updatedRule = CustomOcrRule(
                packageName = normalizedPkg,
                appName = resolvedAppName,
                skipKeywords = mergedSkips,
                adEvidenceKeywords = mergedEvidence,
                regionHint = resolvedRegion,
                enabled = true,
                origin = CustomOcrRuleOrigin.LOCAL
            )

            if (idx >= 0) {
                next[idx] = updatedRule
            } else {
                if (next.size >= OcrCustomRuleValidator.MAX_CUSTOM_OCR_RULES) {
                    return@synchronized Result.failure(
                        IllegalStateException("自定义 OCR 规则已达上限（最多 ${OcrCustomRuleValidator.MAX_CUSTOM_OCR_RULES} 条）")
                    )
                }
                next.add(updatedRule)
            }

            if (!ruleGovernanceStore.saveLocalCustomOcrRules(next)) {
                return@synchronized Result.failure(IllegalStateException("保存自定义规则失败，请稍后重试"))
            }
            localCustomOcrRules = next
            refreshMergedRuleStateLocked()
            Result.success(Unit)
        }
    }

    fun removeCustomOcrWord(
        packageName: String?,
        word: String,
        isSkipWord: Boolean
    ) {
        val targetScopeKey = customOcrRuleKey(packageName)
        val targetWordKey = word.trim().replace(" ", "").lowercase(Locale.ROOT)
        if (targetWordKey.isEmpty()) return

        synchronized(ruleLock) {
            val next = localCustomOcrRules.toMutableList()
            val idx = next.indexOfFirst { customOcrRuleKey(it.packageName) == targetScopeKey }
            if (idx < 0) return

            val existing = next[idx]
            val updatedSkips = if (isSkipWord) {
                existing.skipKeywords.filterNot { it.replace(" ", "").lowercase(Locale.ROOT) == targetWordKey }
            } else {
                existing.skipKeywords
            }
            val updatedEvidence = if (!isSkipWord) {
                existing.adEvidenceKeywords.filterNot { it.replace(" ", "").lowercase(Locale.ROOT) == targetWordKey }
            } else {
                existing.adEvidenceKeywords
            }

            if (updatedSkips.isEmpty() && updatedEvidence.isEmpty()) {
                next.removeAt(idx)
            } else {
                next[idx] = existing.copy(
                    skipKeywords = updatedSkips,
                    adEvidenceKeywords = updatedEvidence
                )
            }

            if (ruleGovernanceStore.saveLocalCustomOcrRules(next)) {
                localCustomOcrRules = next
                refreshMergedRuleStateLocked()
            }
        }
    }

    fun deleteLocalCustomOcrRule(packageName: String?) {
        val targetScopeKey = customOcrRuleKey(packageName)
        synchronized(ruleLock) {
            val next = localCustomOcrRules.filterNot { customOcrRuleKey(it.packageName) == targetScopeKey }
            if (next.size == localCustomOcrRules.size) return
            if (ruleGovernanceStore.saveLocalCustomOcrRules(next)) {
                localCustomOcrRules = next
                refreshMergedRuleStateLocked()
            }
        }
    }

    fun exportOcrAndExternalRulePackJson(): String {
        val (nodeRules, combinedOcrRules) = synchronized(ruleLock) {
            val extNodes = externalRuleBundle?.rules.orEmpty()
            val byScope = LinkedHashMap<String, CustomOcrRule>()
            for (rule in localCustomOcrRules + externalRuleBundle?.ocrRules.orEmpty()) {
                val sanitized = OcrCustomRuleValidator.sanitizeRule(
                    rule = rule,
                    extraExcluded = builtinRuleConfig.excludedSkipPhrases
                ) ?: continue
                val key = customOcrRuleKey(sanitized.packageName)
                val existing = byScope[key]
                if (existing == null) {
                    byScope[key] = sanitized
                } else {
                    val mergedSkips = (existing.skipKeywords + sanitized.skipKeywords)
                        .distinctBy { it.replace(" ", "").lowercase(Locale.ROOT) }
                        .take(OcrCustomRuleValidator.MAX_SKIP_KEYWORDS_PER_RULE)
                    val mergedEvidence = (existing.adEvidenceKeywords + sanitized.adEvidenceKeywords)
                        .distinctBy { it.replace(" ", "").lowercase(Locale.ROOT) }
                        .take(OcrCustomRuleValidator.MAX_EVIDENCE_KEYWORDS_PER_RULE)
                    byScope[key] = existing.copy(
                        appName = existing.appName.ifBlank { sanitized.appName },
                        skipKeywords = mergedSkips,
                        adEvidenceKeywords = mergedEvidence
                    )
                }
            }
            extNodes to byScope.values.toList()
        }
        return ExternalRuleJsonCodec.exportV2PackJson(
            bundleName = "清屏自定义规则包",
            bundleVersion = "1.0",
            nodeRules = nodeRules,
            ocrRules = combinedOcrRules
        )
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
