package com.qingping.app.data

import com.qingping.app.model.BlockEvent
import com.qingping.app.model.BlockType
import com.qingping.app.model.DiagnosticEvent
import com.qingping.app.model.KeepAliveStatus
import com.qingping.app.model.RuleSource
import com.qingping.app.model.ShizukuAvailability
import com.qingping.app.model.VerificationOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticLogExporterTest {

    @Test
    fun verificationOutcomeCountsTowardSuccessSemantics() {
        assertTrue(VerificationOutcome.CONFIRMED_SKIPPED.countsTowardSuccess)
        assertTrue(VerificationOutcome.LEGACY.countsTowardSuccess)
        assertFalse(VerificationOutcome.NO_EFFECT.countsTowardSuccess)
        assertFalse(VerificationOutcome.SUSPECTED_MISCLICK.countsTowardSuccess)
        assertFalse(VerificationOutcome.UNVERIFIED.countsTowardSuccess)

        assertEquals(VerificationOutcome.CONFIRMED_SKIPPED, VerificationOutcome.fromStorage("confirmed_skipped"))
        assertEquals(VerificationOutcome.NO_EFFECT, VerificationOutcome.fromStorage("NO_EFFECT"))
        assertEquals(VerificationOutcome.LEGACY, VerificationOutcome.fromStorage(null))
        assertEquals(VerificationOutcome.LEGACY, VerificationOutcome.fromStorage("unknown_value"))

        assertEquals(RuleSource.BUILTIN, RuleSource.fromStorage(null))
        assertEquals(RuleSource.EXTERNAL, RuleSource.fromStorage("external"))
        assertEquals(RuleSource.BUILTIN, RuleSource.fromStorage("unknown"))
    }

    @Test
    fun sanitizeCodeStripsControlCharsPathsAndTruncatesLongStrings() {
        assertEquals("SKIP_CLICK", DiagnosticLogExporter.sanitizeCode("  SKIP_CLICK\r\n\t\u0000 "))
        assertEquals("开屏跳过 按钮", DiagnosticLogExporter.sanitizeCode("开屏跳过\n\r\t按钮\u0007"))
        assertEquals("", DiagnosticLogExporter.sanitizeCode("/data/user/0/com.qingping.app/files/secret.db"))
        assertEquals(
            "load failed",
            DiagnosticLogExporter.sanitizeCode("load failed /storage/emulated/0/Download/rules.json")
        )
        assertEquals("", DiagnosticLogExporter.sanitizeCode("   \n\t  "))
        assertEquals("", DiagnosticLogExporter.sanitizeCode(null))

        val longText = "A".repeat(200)
        val truncated = DiagnosticLogExporter.sanitizeCode(longText, maxLen = 64)
        assertEquals(64, truncated.length)
        assertEquals("A".repeat(64), truncated)
    }

    @Test
    fun sanitizeActivitySimpleNameExtractsSimpleClassAndRejectsPaths() {
        assertEquals("SplashActivity", DiagnosticLogExporter.sanitizeActivitySimpleName("com.demo.app.SplashActivity"))
        assertEquals("LauncherUI", DiagnosticLogExporter.sanitizeActivitySimpleName("com.tencent.mm/.ui.LauncherUI"))
        assertEquals("AdActivity", DiagnosticLogExporter.sanitizeActivitySimpleName("com.demo.AdActivity\nsecret line"))
        assertEquals("AdActivity", DiagnosticLogExporter.sanitizeActivitySimpleName("com.demo.AdActivity?token=abc"))
        assertNull(DiagnosticLogExporter.sanitizeActivitySimpleName("/data/user/0/com.demo/cache/file"))
        assertNull(DiagnosticLogExporter.sanitizeActivitySimpleName("   "))
        assertNull(DiagnosticLogExporter.sanitizeActivitySimpleName(null))

        val longClass = "com.demo." + "X".repeat(120)
        assertEquals(64, DiagnosticLogExporter.sanitizeActivitySimpleName(longClass)?.length)
    }

    @Test
    fun pruneRetentionDropsExpiredEventsAndCapsAtMaxRows() {
        val nowMs = 1_750_000_000_000L
        val sevenDaysMs = DiagnosticLogExporter.MAX_RETENTION_DAYS * 86_400_000L

        val events = ArrayList<DiagnosticEvent>()
        // 3 expired events (older than 7 days)
        for (i in 1..3) {
            events.add(
                DiagnosticEvent(
                    id = i.toLong(),
                    timestampMs = nowMs - sevenDaysMs - i * 1000L,
                    packageName = "com.expired.app",
                    stage = "SPLASH",
                    outcomeCode = "NO_EFFECT",
                    reasonCode = "EXPIRED"
                )
            )
        }
        // 550 fresh events
        for (i in 1..550) {
            events.add(
                DiagnosticEvent(
                    id = 100L + i,
                    timestampMs = nowMs - (550 - i) * 1000L,
                    packageName = "com.fresh.app",
                    stage = "SPLASH",
                    outcomeCode = "CONFIRMED_SKIPPED",
                    reasonCode = "OK"
                )
            )
        }

        val pruned = DiagnosticLogExporter.pruneRetention(events, nowMs)
        assertEquals(DiagnosticLogExporter.MAX_DIAGNOSTIC_ROWS, pruned.size)
        assertTrue(pruned.none { it.packageName == "com.expired.app" })
        // Newest first
        assertEquals(650L, pruned.first().id)
        assertEquals(151L, pruned.last().id)
        assertTrue(pruned.first().timestampMs > pruned.last().timestampMs)
    }

    @Test
    fun buildRedactedJsonProducesValidEscapedJsonWithoutSensitiveFields() {
        val exportedAtMs = 1_750_000_000_000L
        val payload = DiagnosticExportPayload(
            exportedAtMs = exportedAtMs,
            appVersionName = "1.0.8",
            appVersionCode = 9,
            androidSdkInt = 35,
            deviceBrand = "Google",
            deviceModel = "Pixel \"9\"\\Pro\nHidden",
            keepAlive = KeepAliveStatus(
                accessibilityEnabled = true,
                accessibilityServiceAlive = true,
                batteryOptimizationIgnored = true,
                notificationAllowed = true,
                keepAliveNotificationEnabled = true,
                foregroundServiceRunning = true,
                lastRecovery = "/data/user/0/secret/recovery.log",
                autoStartConfirmed = true,
                ocrSupportedOnDevice = true,
                ocrScreenshotCapable = true,
                writeSecureSettingsGranted = false,
                shizukuAvailability = ShizukuAvailability.READY,
                selfHealInProgress = false
            ),
            builtinRuleCount = 42,
            externalRuleCount = 10,
            disabledRuleCount = 2,
            conflictRuleCount = 1,
            externalBundleName = "Community \"Pack\"\\v2",
            externalBundleVersion = "2026.12",
            recentBlockEvents = listOf(
                BlockEvent(
                    id = 1L,
                    packageName = "com.demo.video",
                    blockType = BlockType.SPLASH_SKIP,
                    ruleLabel = "开屏\"跳过\"按钮\n不应换行",
                    targetPackage = null,
                    timestampMs = exportedAtMs - 5_000L,
                    verificationOutcome = VerificationOutcome.NO_EFFECT,
                    ruleSource = RuleSource.EXTERNAL
                )
            ),
            recentDiagnostics = listOf(
                DiagnosticEvent(
                    id = 10L,
                    timestampMs = exportedAtMs - 1_000L,
                    packageName = "com.demo.video",
                    activitySimpleName = "com.demo.video.ui.SplashAdActivity",
                    stage = "VERIFY",
                    outcomeCode = "NO_EFFECT",
                    reasonCode = "WINDOW_UNCHANGED",
                    ruleSource = RuleSource.EXTERNAL,
                    ruleLabel = "规则/测试"
                )
            )
        )

        val json = DiagnosticLogExporter.buildRedactedJson(payload)

        // Verify valid JSON structure using a strict recursive descent parser (no org.json stub dependency)
        val parsed = StrictJsonParser(json).parseObject()
        assertEquals(DiagnosticLogExporter.EXPORT_SCHEMA_VERSION.toLong(), parsed["schemaVersion"])
        assertEquals(exportedAtMs, parsed["exportedAtMs"])
        assertTrue((parsed["exportedAtUtc"] as String).endsWith("Z"))

        @Suppress("UNCHECKED_CAST")
        val device = parsed["device"] as Map<String, Any?>
        assertEquals("Pixel \"9\"\\Pro Hidden", device["model"])

        @Suppress("UNCHECKED_CAST")
        val rules = parsed["rules"] as Map<String, Any?>
        assertEquals("Community \"Pack\"\\v2", rules["externalBundleName"])
        assertEquals(42L, rules["builtinRuleCount"])

        @Suppress("UNCHECKED_CAST")
        val events = parsed["recentBlockEvents"] as List<Map<String, Any?>>
        assertEquals(1, events.size)
        assertEquals("NO_EFFECT", events[0]["verificationOutcome"])
        assertEquals(false, events[0]["countsTowardSuccess"])
        assertEquals("EXTERNAL", events[0]["ruleSource"])
        assertEquals("开屏\"跳过\"按钮 不应换行", events[0]["ruleLabel"])

        @Suppress("UNCHECKED_CAST")
        val diagnostics = parsed["recentDiagnostics"] as List<Map<String, Any?>>
        assertEquals(1, diagnostics.size)
        assertEquals("SplashAdActivity", diagnostics[0]["activitySimpleName"])

        // Zero sensitive keys or leaked raw paths
        val lowered = json.lowercase()
        assertFalse(lowered.contains("imei"))
        assertFalse(lowered.contains("androidid"))
        assertFalse(lowered.contains("android_id"))
        assertFalse(lowered.contains("lastrecovery"))
        assertFalse(lowered.contains("/data/user/0"))
        assertFalse(lowered.contains("recovery.log"))
    }

    /**
     * Minimal RFC 8259 JSON parser for pure JVM unit testing without Android org.json stubs.
     */
    private class StrictJsonParser(private val src: String) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            skipWs()
            val obj = readObject()
            skipWs()
            if (pos != src.length) error("Trailing characters at $pos")
            return obj
        }

        private fun readValue(): Any? {
            skipWs()
            if (pos >= src.length) error("Unexpected EOF")
            return when (src[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> error("Unexpected char '${src[pos]}' at $pos")
            }
        }

        private fun readObject(): Map<String, Any?> {
            expect('{')
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (peek('}')) {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = readString()
                skipWs()
                expect(':')
                val value = readValue()
                map[key] = value
                skipWs()
                if (peek(',')) {
                    pos++
                } else if (peek('}')) {
                    pos++
                    return map
                } else {
                    error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            skipWs()
            val list = ArrayList<Any?>()
            if (peek(']')) {
                pos++
                return list
            }
            while (true) {
                list.add(readValue())
                skipWs()
                if (peek(',')) {
                    pos++
                } else if (peek(']')) {
                    pos++
                    return list
                } else {
                    error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= src.length) error("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = src.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> error("Invalid escape \\$esc")
                        }
                    }
                    ch.code < 0x20 -> error("Unescaped control char ${ch.code} at ${pos - 1}")
                    else -> sb.append(ch)
                }
            }
            error("Unterminated string")
        }

        private fun readNumber(): Long {
            val start = pos
            if (peek('-')) pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            return src.substring(start, pos).toLong()
        }

        private fun <T> readLiteral(lit: String, value: T): T {
            if (!src.startsWith(lit, pos)) error("Expected '$lit' at $pos")
            pos += lit.length
            return value
        }

        private fun skipWs() {
            while (pos < src.length && src[pos] in " \t\r\n") pos++
        }

        private fun peek(c: Char): Boolean = pos < src.length && src[pos] == c

        private fun expect(c: Char) {
            if (!peek(c)) error("Expected '$c' at $pos")
            pos++
        }
    }
}
