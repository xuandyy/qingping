package com.qingping.app.data

import android.content.Context
import com.qingping.app.engine.SkipRuleConfig
import com.qingping.app.model.AppBlockStat
import com.qingping.app.model.AppConfig
import com.qingping.app.model.BlockEvent
import com.qingping.app.model.BlockType
import com.qingping.app.model.StatsRange
import com.qingping.app.model.StatsSummary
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

    val ruleConfig: SkipRuleConfig = loadBundledRules()

    @Volatile private var displayTotals: Pair<Long, StatsSummary>? = null
    fun notificationTotals(): StatsSummary? = displayTotals?.takeIf {
        it.first == QingPingDatabaseHelper.startOfDayMs(System.currentTimeMillis())
    }?.second
    private val _writeIssue = MutableStateFlow(false)
    val writeIssue: StateFlow<Boolean> = _writeIssue.asStateFlow()
    private val _statsVersion = MutableStateFlow(0L)
    val statsVersion: StateFlow<Long> = _statsVersion.asStateFlow()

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

    fun recordBlockAsync(
        packageName: String,
        blockType: BlockType,
        ruleLabel: String,
        targetPackage: String? = null,
        timestampMs: Long = System.currentTimeMillis(),
        onRecorded: (() -> Unit)? = null
    ) {
        ioExecutor.execute {
            val rowId = try {
                db.insertEvent(BlockEvent(
                    packageName = packageName,
                    blockType = blockType,
                    ruleLabel = ruleLabel,
                    targetPackage = targetPackage,
                    timestampMs = timestampMs
                ))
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
