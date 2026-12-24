package com.qingping.app.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

object AccessibilitySelfHealer {

    const val ADB_GRANT_COMMAND =
        "adb shell pm grant com.qingping.app android.permission.WRITE_SECURE_SETTINGS"

    private const val AUTO_COOLDOWN_MS = 12_000L
    private const val FORCE_COOLDOWN_MS = 2_000L
    private const val TOGGLE_DELAY_MS = 180L
    private const val RECONNECT_WAIT_MS = 1_800L
    private const val RECONNECT_POLL_INTERVAL_MS = 100L

    private val _isHealing = MutableStateFlow(false)
    val isHealing: StateFlow<Boolean> = _isHealing.asStateFlow()

    private val inProgress = AtomicBoolean(false)

    @Volatile
    private var lastAttemptElapsedMs: Long = -1L

    sealed class SelfHealResult {
        data object AlreadyAlive : SelfHealResult()
        data object NotEnabledInSettings : SelfHealResult()
        data object MissingPermission : SelfHealResult()
        data object CooldownActive : SelfHealResult()
        data object AlreadyInProgress : SelfHealResult()
        data class Triggered(val reconnected: Boolean) : SelfHealResult()
        data class Failed(val reason: String) : SelfHealResult()
    }

    internal fun componentShortName(pkg: String, cls: String): String {
        val cleanPkg = pkg.trim()
        val cleanCls = cls.trim()
        val shortCls = if (cleanCls.startsWith("$cleanPkg.")) {
            cleanCls.substring(cleanPkg.length)
        } else {
            cleanCls
        }
        return "$cleanPkg/$shortCls"
    }

    internal fun parseServiceTokens(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    internal fun matchesTargetComponent(token: String, pkg: String, fullCls: String): Boolean {
        val normalizedToken = token.trim()
        if (normalizedToken.isEmpty()) return false
        val cleanPkg = pkg.trim()
        val cleanFullCls = expandClassName(cleanPkg, fullCls)
        val expectedFull = "$cleanPkg/$cleanFullCls"
        val expectedShort = componentShortName(cleanPkg, cleanFullCls)
        return normalizedToken.equals(expectedFull, ignoreCase = true) ||
            normalizedToken.equals(expectedShort, ignoreCase = true)
    }

    internal fun containsService(raw: String?, pkg: String, fullCls: String): Boolean {
        return parseServiceTokens(raw).any { token ->
            matchesTargetComponent(token, pkg, fullCls)
        }
    }

    internal fun removeServiceFromSetting(raw: String?, pkg: String, fullCls: String): String {
        val seen = LinkedHashSet<String>()
        val kept = mutableListOf<String>()
        for (token in parseServiceTokens(raw)) {
            if (matchesTargetComponent(token, pkg, fullCls)) continue
            val key = canonicalTokenKey(token)
            if (seen.add(key)) {
                kept.add(token)
            }
        }
        return kept.joinToString(":")
    }

    internal fun addServiceToSetting(raw: String?, pkg: String, fullCls: String): String {
        val cleanPkg = pkg.trim()
        val cleanFullCls = expandClassName(cleanPkg, fullCls)
        val targetEntry = "$cleanPkg/$cleanFullCls"
        val others = removeServiceFromSetting(raw, cleanPkg, cleanFullCls)
        return if (others.isEmpty()) {
            targetEntry
        } else {
            "$others:$targetEntry"
        }
    }

    private fun expandClassName(pkg: String, cls: String): String {
        val trimmed = cls.trim()
        return if (trimmed.startsWith(".")) "$pkg$trimmed" else trimmed
    }

    private fun canonicalTokenKey(token: String): String {
        val trimmed = token.trim()
        val slashIndex = trimmed.indexOf('/')
        if (slashIndex <= 0 || slashIndex == trimmed.lastIndex) {
            return trimmed.lowercase()
        }
        val tokenPkg = trimmed.substring(0, slashIndex)
        val tokenCls = trimmed.substring(slashIndex + 1)
        val expandedCls = expandClassName(tokenPkg, tokenCls)
        return "$tokenPkg/$expandedCls".lowercase()
    }

    fun hasWriteSecureSettings(context: Context): Boolean {
        return try {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun attemptRebindIfNeeded(context: Context, force: Boolean = false): SelfHealResult {
        if (QingPingAccessibilityService.isRunning.value) {
            return SelfHealResult.AlreadyAlive
        }
        val appContext = context.applicationContext
        // 铁律：仅在系统无障碍开关仍处于开启状态时触发自愈重连，绝不越权替用户开启无障碍
        if (!KeepAliveInspector.isAccessibilityServiceEnabled(appContext)) {
            return SelfHealResult.NotEnabledInSettings
        }
        if (!hasWriteSecureSettings(appContext)) {
            return SelfHealResult.MissingPermission
        }
        if (!inProgress.compareAndSet(false, true)) {
            return SelfHealResult.AlreadyInProgress
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val cooldownMs = if (force) FORCE_COOLDOWN_MS else AUTO_COOLDOWN_MS
        val lastElapsed = lastAttemptElapsedMs
        if (lastElapsed >= 0L && nowElapsed - lastElapsed < cooldownMs) {
            inProgress.set(false)
            return SelfHealResult.CooldownActive
        }

        lastAttemptElapsedMs = nowElapsed
        _isHealing.value = true

        return try {
            val pkg = appContext.packageName
            val fullCls = QingPingAccessibilityService::class.java.name

            val earlyResult = withContext(Dispatchers.IO) {
                withContext(NonCancellable) {
                    val cr = appContext.contentResolver
                    val originalRaw = Settings.Secure.getString(
                        cr,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                    )
                    if (!containsService(originalRaw, pkg, fullCls)) {
                        return@withContext SelfHealResult.NotEnabledInSettings
                    }
                    val withoutSelf = removeServiceFromSetting(originalRaw, pkg, fullCls)
                    val withSelf = addServiceToSetting(originalRaw, pkg, fullCls)

                    var wroteWithoutSelf = false
                    var restoreSucceeded = true
                    try {
                        Settings.Secure.putString(
                            cr,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            withoutSelf
                        )
                        wroteWithoutSelf = true
                        delay(TOGGLE_DELAY_MS)
                    } finally {
                        if (wroteWithoutSelf) {
                            restoreSucceeded = Settings.Secure.putString(
                                cr,
                                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                                withSelf
                            )
                            Settings.Secure.putInt(
                                cr,
                                Settings.Secure.ACCESSIBILITY_ENABLED,
                                1
                            )
                        }
                    }

                    if (!restoreSucceeded) {
                        SelfHealResult.Failed("系统拒绝写入无障碍服务配置")
                    } else {
                        null
                    }
                }
            }
            if (earlyResult != null) {
                return earlyResult
            }

            var reconnected = QingPingAccessibilityService.isRunning.value
            if (!reconnected) {
                val deadline = SystemClock.elapsedRealtime() + RECONNECT_WAIT_MS
                while (SystemClock.elapsedRealtime() < deadline) {
                    delay(RECONNECT_POLL_INTERVAL_MS)
                    if (QingPingAccessibilityService.isRunning.value) {
                        reconnected = true
                        break
                    }
                }
            }
            SelfHealResult.Triggered(reconnected = reconnected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            SelfHealResult.Failed(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
        } finally {
            _isHealing.value = false
            inProgress.set(false)
        }
    }
}
