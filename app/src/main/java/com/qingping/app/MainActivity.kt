package com.qingping.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.qingping.app.service.AccessibilitySelfHealer
import com.qingping.app.service.KeepAliveInspector
import com.qingping.app.ui.MainViewModel
import com.qingping.app.ui.components.RuleImportPreviewDialog
import com.qingping.app.ui.components.ScreenshotTeachSheet
import com.qingping.app.ui.screens.GuardScreen
import com.qingping.app.ui.screens.SettingsScreen
import com.qingping.app.ui.screens.StatsScreen
import com.qingping.app.ui.theme.LocalQingPingColors
import com.qingping.app.ui.theme.QingPingTheme
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class BottomTab(val label: String) {
    GUARD("守护"),
    STATS("统计"),
    SETTINGS("设置")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            QingPingTheme {
                QingPingRoot()
            }
        }
    }
}

@Composable
private fun QingPingRoot(viewModel: MainViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsState()
    val colors = LocalQingPingColors.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var activeTab by rememberSaveable { mutableStateOf(BottomTab.GUARD) }
    var showScreenshotTeachSheet by remember { mutableStateOf(false) }

    fun showFeedback(message: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Short
            )
        }
    }

    // 跳转到外部系统设置页时用 Toast 提示，确保切出清屏后用户依然能看到操作指引
    fun showExternalGuideToast(message: String) {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }

    fun openAccessibilityWithGuide() {
        KeepAliveInspector.openAccessibilitySettings(context)
        val guide = if (state.keepAlive.accessibilityEnabled && !state.keepAlive.accessibilityServiceAlive) {
            "请在无障碍列表中先关闭再重新开启「清屏」"
        } else {
            "请在无障碍列表中找到并开启「清屏」"
        }
        showExternalGuideToast(guide)
    }

    fun copyAdbCommand() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard != null) {
            clipboard.setPrimaryClip(
                ClipData.newPlainText("清屏 ADB 授权命令", AccessibilitySelfHealer.ADB_GRANT_COMMAND)
            )
            showFeedback("已复制 ADB 授权命令")
        } else {
            showFeedback("未能访问系统剪贴板，请手动复制命令")
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.statusMessage.collect { msg ->
            showFeedback(msg)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshStatus()
        if (granted) {
            showFeedback("已开启常驻守护通知")
        } else {
            KeepAliveInspector.openNotificationSettings(context)
            showExternalGuideToast("请在系统通知页中允许「清屏」发送通知")
        }
    }

    val importRulesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.previewExternalRuleFromUri(uri)
        }
    }

    val exportRulePackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            viewModel.exportRulePackToUri(uri)
        }
    }

    val exportLogLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            viewModel.exportDiagnosticLogToUri(uri)
        }
    }

    fun launchImportRules() {
        try {
            importRulesLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        } catch (_: ActivityNotFoundException) {
            showFeedback("当前系统未找到可用的文件选择器")
        }
    }

    fun launchExportRulePack() {
        try {
            exportRulePackLauncher.launch("qingping-rules-v2.json")
        } catch (_: ActivityNotFoundException) {
            showFeedback("当前系统未找到可用的文件保存器")
        }
    }

    fun openScreenshotTeachSheet() {
        viewModel.loadInstalledApps(forceRefresh = false)
        showScreenshotTeachSheet = true
    }

    fun launchExportDiagnostics() {
        try {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            exportLogLauncher.launch("qingping_diagnostic_$timestamp.json")
        } catch (_: ActivityNotFoundException) {
            showFeedback("当前系统未找到可用的文件保存器")
        }
    }

    fun requestOrOpenNotificationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            KeepAliveInspector.openNotificationSettings(context)
            showExternalGuideToast("请在系统通知页中保持「清屏」通知开启")
        }
    }

    // 每次从系统设置页切回清屏，立刻刷新全部保活权限与当日统计状态
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas),
        containerColor = colors.canvas,
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = colors.inkPrimary,
                    contentColor = colors.surface,
                    shape = RoundedCornerShape(10.dp)
                )
            }
        },
        bottomBar = {
            CleanBottomNavBar(
                activeTab = activeTab,
                onSelect = { activeTab = it }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(bottom = innerPadding.calculateBottomPadding())
        ) {
            when (activeTab) {
                BottomTab.GUARD -> GuardScreen(
                    state = state,
                    onToggleMaster = { showFeedback(viewModel.setMasterEnabled(it)) },
                    onToggleSplash = { showFeedback(viewModel.setSplashSkipEnabled(it)) },
                    onSetWarmResumeSkip = { showFeedback(viewModel.setWarmResumeSkipEnabled(it)) },
                    onSetOcrFallback = { enabled, consentAccepted ->
                        showFeedback(viewModel.setOcrFallbackEnabled(enabled, consentAccepted))
                    },
                    onSetMiniProgramOcr = { showFeedback(viewModel.setMiniProgramOcrEnabled(it)) },
                    onOpenScreenshotTeach = { openScreenshotTeachSheet() },
                    onToggleMistap = { showFeedback(viewModel.setMistapGuardEnabled(it)) },
                    onSelectMistapWindow = { showFeedback(viewModel.setMistapWindowSeconds(it)) },
                    onToggleToast = { showFeedback(viewModel.setToastFeedbackEnabled(it)) },
                    onOpenAccessibility = { openAccessibilityWithGuide() },
                    onTriggerSelfHeal = { viewModel.triggerManualSelfHeal() },
                    onOpenSettingsTab = { activeTab = BottomTab.SETTINGS },
                    onJumpToKeepAlive = { activeTab = BottomTab.SETTINGS },
                    onJumpToStats = { activeTab = BottomTab.STATS }
                )

                BottomTab.STATS -> StatsScreen(
                    state = state,
                    appResolver = viewModel.appResolver,
                    onSelectRange = { viewModel.selectStatsRange(it) },
                    onClearAll = { viewModel.clearAllStats { showFeedback(it) } },
                    onClearApp = { pkg -> viewModel.clearAppStats(pkg) { showFeedback(it) } },
                    onToggleWhitelist = { pkg -> showFeedback(viewModel.toggleWhitelist(pkg)) },
                    loadRecentEvents = { pkg -> viewModel.loadRecentEvents(pkg) }
                )

                BottomTab.SETTINGS -> SettingsScreen(
                    state = state,
                    appResolver = viewModel.appResolver,
                    onOpenAccessibility = { openAccessibilityWithGuide() },
                    onTriggerSelfHeal = { viewModel.triggerManualSelfHeal() },
                    onRequestShizukuGrant = { viewModel.requestShizukuAutoGrant() },
                    onOpenShizukuDownload = {
                        if (!KeepAliveInspector.openShizukuDownloadPage(context)) {
                            showFeedback("未找到可用浏览器，请手动访问 shizuku.rikka.app")
                        }
                    },
                    onOpenShizukuReleases = {
                        if (!KeepAliveInspector.openShizukuReleasesPage(context)) {
                            showFeedback("未找到可用浏览器，请手动访问 github.com/RikkaApps/Shizuku")
                        }
                    },
                    onOpenShizukuStore = {
                        if (!KeepAliveInspector.openShizukuInStore(context)) {
                            showFeedback("未找到可用应用商店或浏览器，请手动访问 shizuku.rikka.app")
                        }
                    },
                    onRefreshStatus = {
                        viewModel.refreshStatus()
                        showFeedback("已刷新状态")
                    },
                    onCopyAdbCommand = { copyAdbCommand() },
                    onOpenBatteryOptimization = { alreadyIgnored ->
                        if (alreadyIgnored) {
                            showFeedback("已开启忽略电池优化，无需重复设置")
                        } else {
                            KeepAliveInspector.openBatteryOptimizationSettings(context, alreadyIgnored = false)
                            showExternalGuideToast("请允许「清屏」忽略电池优化")
                        }
                    },
                    onOpenNotificationSettings = { requestOrOpenNotificationSettings() },
                    onOpenAutoStart = {
                        val hitVendor = KeepAliveInspector.openAutoStartSettings(context)
                        if (hitVendor) {
                            showExternalGuideToast("已跳转系统自启动管理，请允许「清屏」自启动")
                        } else {
                            showExternalGuideToast("已打开应用详情页，请按指引开启自启动与无限制省电")
                        }
                    },
                    onOpenAppDetails = {
                        KeepAliveInspector.openAppDetailsSettings(context)
                        showExternalGuideToast("请点右上角菜单选择「允许受限设置」")
                    },
                    onToggleAutoStartConfirmed = {
                        showFeedback(viewModel.setAutoStartConfirmed(it))
                    },
                    onToggleKeepAliveNotification = { enabled ->
                        val (msg, needsPermission) = viewModel.setKeepAliveNotificationEnabled(enabled)
                        showFeedback(msg)
                        if (needsPermission) {
                            requestOrOpenNotificationSettings()
                        }
                    },
                    onLoadInstalledApps = { viewModel.loadInstalledApps(forceRefresh = true) },
                    onToggleWhitelist = { pkg -> showFeedback(viewModel.toggleWhitelist(pkg)) },
                    onToggleRule = { ruleKey, enabled ->
                        showFeedback(viewModel.setRuleEnabled(ruleKey, enabled))
                    },
                    excludedSkipPhrases = viewModel.builtinExcludedPhrases,
                    onRequestImportRules = { launchImportRules() },
                    onRequestExportRulePack = { launchExportRulePack() },
                    onOpenScreenshotTeach = { openScreenshotTeachSheet() },
                    onAddCustomOcrWord = { pkg, appName, word, isSkipWord, regionHint ->
                        viewModel.addCustomOcrWord(pkg, appName, word, isSkipWord, regionHint)
                    },
                    onRemoveCustomOcrWord = { pkg, word, isSkipWord ->
                        viewModel.removeCustomOcrWord(pkg, word, isSkipWord)
                    },
                    onDeleteLocalCustomOcrRule = { pkg ->
                        viewModel.deleteLocalCustomOcrRule(pkg)
                    },
                    onClearExternalRules = { showFeedback(viewModel.clearExternalRules()) },
                    onResetRuleGovernance = { showFeedback(viewModel.resetRuleGovernance()) },
                    onExportDiagnostics = { launchExportDiagnostics() },
                    onClearDiagnostics = { viewModel.clearDiagnosticLogs() }
                )
            }
        }
    }

    val pendingImportPreview = state.pendingImportPreview
    if (pendingImportPreview != null) {
        RuleImportPreviewDialog(
            preview = pendingImportPreview,
            onDismiss = { viewModel.dismissImportPreview() },
            onConfirmImport = { viewModel.confirmExternalRuleImport() }
        )
    }

    if (showScreenshotTeachSheet) {
        ScreenshotTeachSheet(
            installedApps = state.installedApps,
            installedAppsLoaded = state.installedAppsLoaded,
            appResolver = viewModel.appResolver,
            existingCustomOcrRules = state.ruleState.effectiveCustomOcrRules,
            localRules = state.ruleState.localCustomOcrRules,
            excludedSkipPhrases = viewModel.builtinExcludedPhrases,
            onLoadInstalledApps = { viewModel.loadInstalledApps(forceRefresh = false) },
            onDismiss = { showScreenshotTeachSheet = false },
            onSaveRule = { pkg, appName, skips, evidences, regionHint ->
                viewModel.saveScreenshotTeachRule(
                    packageName = pkg,
                    appName = appName,
                    skipKeywords = skips,
                    adEvidenceKeywords = evidences,
                    regionHint = regionHint
                )
            }
        )
    }
}

@Composable
private fun CleanBottomNavBar(
    activeTab: BottomTab,
    onSelect: (BottomTab) -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .navigationBarsPadding()
    ) {
        HorizontalDivider(thickness = 1.dp, color = colors.hairline)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BottomTab.entries.forEach { tab ->
                val selected = tab == activeTab
                val textColor by animateColorAsState(
                    targetValue = if (selected) colors.cobalt else colors.inkSecondary,
                    label = "tab_text"
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(54.dp)
                        .clickable {
                            if (!selected) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(tab)
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tab.label,
                        color = textColor,
                        fontSize = 14.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                    )
                }
            }
        }
    }
}
