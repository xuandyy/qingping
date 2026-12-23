package com.qingping.app.data

import android.content.Context
import com.qingping.app.model.AppConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class QingPingPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("qingping_prefs", Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    private fun loadConfig(): AppConfig {
        return AppConfig(
            masterEnabled = prefs.getBoolean(KEY_MASTER_ENABLED, true),
            splashSkipEnabled = prefs.getBoolean(KEY_SPLASH_ENABLED, true),
            mistapGuardEnabled = prefs.getBoolean(KEY_MISTAP_ENABLED, true),
            mistapWindowSeconds = prefs.getInt(KEY_MISTAP_WINDOW_SECONDS, 4).coerceIn(2, 8),
            keepAliveNotificationEnabled = prefs.getBoolean(KEY_KEEP_ALIVE_NOTIFICATION, true),
            toastFeedbackEnabled = prefs.getBoolean(KEY_TOAST_FEEDBACK, true),
            autoStartConfirmed = prefs.getBoolean(KEY_AUTO_START_CONFIRMED, false),
            whitelistPackages = prefs.getStringSet(KEY_WHITELIST, emptySet())?.toSet() ?: emptySet()
        )
    }

    @Synchronized
    fun update(transform: (AppConfig) -> AppConfig): AppConfig {
        val updated = transform(_config.value)
        prefs.edit()
            .putBoolean(KEY_MASTER_ENABLED, updated.masterEnabled)
            .putBoolean(KEY_SPLASH_ENABLED, updated.splashSkipEnabled)
            .putBoolean(KEY_MISTAP_ENABLED, updated.mistapGuardEnabled)
            .putInt(KEY_MISTAP_WINDOW_SECONDS, updated.mistapWindowSeconds.coerceIn(2, 8))
            .putBoolean(KEY_KEEP_ALIVE_NOTIFICATION, updated.keepAliveNotificationEnabled)
            .putBoolean(KEY_TOAST_FEEDBACK, updated.toastFeedbackEnabled)
            .putBoolean(KEY_AUTO_START_CONFIRMED, updated.autoStartConfirmed)
            .putStringSet(KEY_WHITELIST, updated.whitelistPackages.toSet())
            .apply()
        _config.value = updated
        return updated
    }

    companion object {
        private const val KEY_MASTER_ENABLED = "master_enabled"
        private const val KEY_SPLASH_ENABLED = "splash_enabled"
        private const val KEY_MISTAP_ENABLED = "mistap_enabled"
        private const val KEY_MISTAP_WINDOW_SECONDS = "mistap_window_seconds"
        private const val KEY_KEEP_ALIVE_NOTIFICATION = "keep_alive_notification"
        private const val KEY_TOAST_FEEDBACK = "toast_feedback"
        private const val KEY_AUTO_START_CONFIRMED = "auto_start_confirmed"
        private const val KEY_WHITELIST = "whitelist_packages"
    }
}
