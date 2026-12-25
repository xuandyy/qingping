package com.qingping.app.data

import com.qingping.app.model.BlockEvent
import com.qingping.app.model.DiagnosticEvent
import com.qingping.app.model.KeepAliveStatus
import java.time.Instant
import java.util.Locale

data class DiagnosticExportPayload(
    val exportedAtMs: Long,
    val appVersionName: String,
    val appVersionCode: Int,
    val androidSdkInt: Int,
    val deviceBrand: String,
    val deviceModel: String,
    val keepAlive: KeepAliveStatus,
    val builtinRuleCount: Int,
    val externalRuleCount: Int,
    val disabledRuleCount: Int,
    val conflictRuleCount: Int,
    val externalBundleName: String?,
    val externalBundleVersion: String?,
    val recentBlockEvents: List<BlockEvent>,
    val recentDiagnostics: List<DiagnosticEvent>
)

object DiagnosticLogExporter {
    const val EXPORT_SCHEMA_VERSION = 1
    const val MAX_RETENTION_DAYS = 7
    const val MAX_DIAGNOSTIC_ROWS = 500

    private val FILE_PATH_PATTERN = Regex(
        "(?i)(?:file|content)://\\S+|(?:/(?:data|storage|sdcard|mnt|users|var|tmp|home|system|vendor|proc)/\\S+)|(?:[A-Za-z]:\\\\\\S+)"
    )

    fun sanitizeCode(raw: String?, maxLen: Int = 64): String {
        if (raw.isNullOrBlank() || maxLen <= 0) return ""
        val withoutPaths = FILE_PATH_PATTERN.replace(raw, " ")
        val sb = StringBuilder(minOf(withoutPaths.length, maxLen))
        var pendingSpace = false
        for (ch in withoutPaths) {
            when {
                ch == '\r' || ch == '\n' || ch == '\t' || ch == ' ' -> {
                    if (sb.isNotEmpty()) pendingSpace = true
                }
                ch.code < 0x20 || ch.code == 0x7F || Character.isISOControl(ch) -> {
                    // Strip control characters completely.
                }
                isSafeLabelChar(ch) -> {
                    if (pendingSpace && sb.length < maxLen) {
                        sb.append(' ')
                        pendingSpace = false
                    }
                    if (sb.length < maxLen) {
                        sb.append(ch)
                    } else {
                        break
                    }
                }
            }
        }
        return sb.toString().trim().take(maxLen)
    }

    fun sanitizeActivitySimpleName(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (FILE_PATH_PATTERN.containsMatchIn(trimmed)) return null
        val componentToken = trimmed.takeWhile { ch ->
            ch in 'A'..'Z' ||
                ch in 'a'..'z' ||
                ch in '0'..'9' ||
                ch == '.' ||
                ch == '_' ||
                ch == '$' ||
                ch == '/'
        }
        if (componentToken.isEmpty()) return null
        val simple = componentToken
            .substringAfterLast('/')
            .substringAfterLast('.')
            .filter { ch ->
                ch in 'A'..'Z' ||
                    ch in 'a'..'z' ||
                    ch in '0'..'9' ||
                    ch == '_' ||
                    ch == '$'
            }
            .take(64)
        return simple.ifEmpty { null }
    }

    fun pruneRetention(
        events: List<DiagnosticEvent>,
        nowMs: Long,
        maxCount: Int = MAX_DIAGNOSTIC_ROWS,
        retentionMs: Long = MAX_RETENTION_DAYS * 86_400_000L
    ): List<DiagnosticEvent> {
        val safeMaxCount = maxCount.coerceAtLeast(0)
        if (safeMaxCount == 0 || events.isEmpty()) return emptyList()
        val cutoffMs = nowMs - retentionMs.coerceAtLeast(0L)
        return events
            .asSequence()
            .filter { it.timestampMs >= cutoffMs }
            .sortedWith(compareByDescending<DiagnosticEvent> { it.timestampMs }.thenByDescending { it.id })
            .take(safeMaxCount)
            .toList()
    }

    fun buildRedactedJson(payload: DiagnosticExportPayload): String {
        val diagnostics = pruneRetention(payload.recentDiagnostics, payload.exportedAtMs)
        val sb = StringBuilder(4096)
        sb.append("{\n")
        appendField(sb, 1, "schemaVersion", EXPORT_SCHEMA_VERSION, trailingComma = true)
        appendField(sb, 1, "exportedAtMs", payload.exportedAtMs, trailingComma = true)
        appendStringField(sb, 1, "exportedAtUtc", formatUtcIso(payload.exportedAtMs), trailingComma = true)

        // app
        appendIndent(sb, 1).append("\"app\": {\n")
        appendStringField(sb, 2, "versionName", sanitizeCode(payload.appVersionName, 32), trailingComma = true)
        appendField(sb, 2, "versionCode", payload.appVersionCode, trailingComma = false)
        appendIndent(sb, 1).append("},\n")

        // device
        appendIndent(sb, 1).append("\"device\": {\n")
        appendField(sb, 2, "androidSdkInt", payload.androidSdkInt, trailingComma = true)
        appendStringField(sb, 2, "brand", sanitizeCode(payload.deviceBrand, 32), trailingComma = true)
        appendStringField(sb, 2, "model", sanitizeCode(payload.deviceModel, 48), trailingComma = false)
        appendIndent(sb, 1).append("},\n")

        // keepAlive (boolean flags & summary counts only; never raw system messages)
        val ka = payload.keepAlive
        appendIndent(sb, 1).append("\"keepAlive\": {\n")
        appendField(sb, 2, "accessibilityEnabled", ka.accessibilityEnabled, trailingComma = true)
        appendField(sb, 2, "accessibilityServiceAlive", ka.accessibilityServiceAlive, trailingComma = true)
        appendField(sb, 2, "accessibilityReady", ka.accessibilityReady, trailingComma = true)
        appendField(sb, 2, "batteryOptimizationIgnored", ka.batteryOptimizationIgnored, trailingComma = true)
        appendField(sb, 2, "notificationAllowed", ka.notificationAllowed, trailingComma = true)
        appendField(sb, 2, "keepAliveNotificationEnabled", ka.keepAliveNotificationEnabled, trailingComma = true)
        appendField(sb, 2, "foregroundServiceRunning", ka.foregroundServiceRunning, trailingComma = true)
        appendField(sb, 2, "notificationReady", ka.notificationReady, trailingComma = true)
        appendField(sb, 2, "autoStartConfirmed", ka.autoStartConfirmed, trailingComma = true)
        appendField(sb, 2, "ocrSupportedOnDevice", ka.ocrSupportedOnDevice, trailingComma = true)
        appendField(sb, 2, "ocrScreenshotCapable", ka.ocrScreenshotCapable, trailingComma = true)
        appendField(sb, 2, "writeSecureSettingsGranted", ka.writeSecureSettingsGranted, trailingComma = true)
        appendField(sb, 2, "selfHealInProgress", ka.selfHealInProgress, trailingComma = true)
        appendStringField(sb, 2, "shizukuAvailability", ka.shizukuAvailability.name, trailingComma = true)
        appendField(sb, 2, "readyCount", ka.readyCount, trailingComma = true)
        appendField(sb, 2, "pendingCount", ka.pendingCount, trailingComma = false)
        appendIndent(sb, 1).append("},\n")

        // rules governance summary
        appendIndent(sb, 1).append("\"rules\": {\n")
        appendField(sb, 2, "builtinRuleCount", payload.builtinRuleCount, trailingComma = true)
        appendField(sb, 2, "externalRuleCount", payload.externalRuleCount, trailingComma = true)
        appendField(sb, 2, "disabledRuleCount", payload.disabledRuleCount, trailingComma = true)
        appendField(sb, 2, "conflictRuleCount", payload.conflictRuleCount, trailingComma = true)
        appendNullableStringField(
            sb,
            2,
            "externalBundleName",
            payload.externalBundleName?.let { sanitizeCode(it, 64).ifEmpty { null } },
            trailingComma = true
        )
        appendNullableStringField(
            sb,
            2,
            "externalBundleVersion",
            payload.externalBundleVersion?.let { sanitizeCode(it, 32).ifEmpty { null } },
            trailingComma = false
        )
        appendIndent(sb, 1).append("},\n")

        // recentBlockEvents
        appendIndent(sb, 1).append("\"recentBlockEvents\": [")
        if (payload.recentBlockEvents.isNotEmpty()) {
            sb.append('\n')
            payload.recentBlockEvents.forEachIndexed { index, event ->
                val isLast = index == payload.recentBlockEvents.lastIndex
                appendIndent(sb, 2).append("{\n")
                appendField(sb, 3, "id", event.id, trailingComma = true)
                appendField(sb, 3, "timestampMs", event.timestampMs, trailingComma = true)
                appendStringField(sb, 3, "timestampUtc", formatUtcIso(event.timestampMs), trailingComma = true)
                appendStringField(sb, 3, "packageName", sanitizeCode(event.packageName, 128), trailingComma = true)
                appendStringField(sb, 3, "blockType", event.blockType.dbValue, trailingComma = true)
                appendStringField(sb, 3, "verificationOutcome", event.verificationOutcome.name, trailingComma = true)
                appendField(
                    sb,
                    3,
                    "countsTowardSuccess",
                    event.verificationOutcome.countsTowardSuccess || event.blockType.isMistapCategory,
                    trailingComma = true
                )
                appendStringField(sb, 3, "ruleSource", event.ruleSource.name, trailingComma = true)
                appendStringField(sb, 3, "ruleLabel", sanitizeCode(event.ruleLabel, 64), trailingComma = true)
                appendNullableStringField(
                    sb,
                    3,
                    "targetPackage",
                    event.targetPackage?.let { sanitizeCode(it, 128).ifEmpty { null } },
                    trailingComma = false
                )
                appendIndent(sb, 2).append(if (isLast) "}\n" else "},\n")
            }
            appendIndent(sb, 1)
        }
        sb.append("],\n")

        // recentDiagnostics
        appendIndent(sb, 1).append("\"recentDiagnostics\": [")
        if (diagnostics.isNotEmpty()) {
            sb.append('\n')
            diagnostics.forEachIndexed { index, diag ->
                val isLast = index == diagnostics.lastIndex
                appendIndent(sb, 2).append("{\n")
                appendField(sb, 3, "id", diag.id, trailingComma = true)
                appendField(sb, 3, "timestampMs", diag.timestampMs, trailingComma = true)
                appendStringField(sb, 3, "timestampUtc", formatUtcIso(diag.timestampMs), trailingComma = true)
                appendStringField(sb, 3, "packageName", sanitizeCode(diag.packageName, 128), trailingComma = true)
                appendNullableStringField(
                    sb,
                    3,
                    "activitySimpleName",
                    sanitizeActivitySimpleName(diag.activitySimpleName),
                    trailingComma = true
                )
                appendStringField(sb, 3, "stage", sanitizeCode(diag.stage, 32), trailingComma = true)
                appendStringField(sb, 3, "outcomeCode", sanitizeCode(diag.outcomeCode, 40), trailingComma = true)
                appendStringField(sb, 3, "reasonCode", sanitizeCode(diag.reasonCode, 64), trailingComma = true)
                appendStringField(sb, 3, "ruleSource", diag.ruleSource.name, trailingComma = true)
                appendStringField(sb, 3, "ruleLabel", sanitizeCode(diag.ruleLabel, 64), trailingComma = false)
                appendIndent(sb, 2).append(if (isLast) "}\n" else "},\n")
            }
            appendIndent(sb, 1)
        }
        sb.append("]\n")
        sb.append("}")
        return sb.toString()
    }

    private fun isSafeLabelChar(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x20..0x7E) ||
            (code in 0x4E00..0x9FFF) ||
            (code in 0x3000..0x303F) ||
            (code in 0xFF00..0xFFEF)
    }

    private fun formatUtcIso(epochMs: Long): String {
        return Instant.ofEpochMilli(epochMs).toString()
    }

    private fun appendIndent(sb: StringBuilder, level: Int): StringBuilder {
        repeat(level) { sb.append("  ") }
        return sb
    }

    private fun appendField(sb: StringBuilder, indent: Int, key: String, value: Any, trailingComma: Boolean) {
        appendIndent(sb, indent)
        sb.append('"').append(escapeJson(key)).append("\": ").append(value)
        if (trailingComma) sb.append(',')
        sb.append('\n')
    }

    private fun appendStringField(sb: StringBuilder, indent: Int, key: String, value: String, trailingComma: Boolean) {
        appendIndent(sb, indent)
        sb.append('"').append(escapeJson(key)).append("\": \"").append(escapeJson(value)).append('"')
        if (trailingComma) sb.append(',')
        sb.append('\n')
    }

    private fun appendNullableStringField(
        sb: StringBuilder,
        indent: Int,
        key: String,
        value: String?,
        trailingComma: Boolean
    ) {
        appendIndent(sb, indent)
        sb.append('"').append(escapeJson(key)).append("\": ")
        if (value == null) {
            sb.append("null")
        } else {
            sb.append('"').append(escapeJson(value)).append('"')
        }
        if (trailingComma) sb.append(',')
        sb.append('\n')
    }

    private fun escapeJson(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }
}
