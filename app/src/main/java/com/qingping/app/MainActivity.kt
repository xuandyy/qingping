package com.qingping.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import com.qingping.app.service.KeepAliveInspector
import com.qingping.app.ui.MainViewModel
import com.qingping.app.ui.screens.GuardScreen
import com.qingping.app.ui.screens.SettingsScreen
import com.qingping.app.ui.screens.StatsScreen
import com.qingping.app.ui.theme.LocalQingPingColors
import com.qingping.app.ui.theme.QingPingTheme
import kotlinx.coroutines.launch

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

    fun showFeedback(message: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Short
            )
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
            showFeedback("请在系统通知页中允许「清屏」发送通知")
        }
    }

    // 每次从系统设置页切回清屏，立刻刷新全部保活权限状态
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
                    onToggleMistap = { showFeedback(viewModel.setMistapGuardEnabled(it)) },
                    onSelectMistapWindow = { showFeedback(viewModel.setMistapWindowSeconds(it)) },
                    onToggleToast = { showFeedback(viewModel.setToastFeedbackEnabled(it)) },
                    onOpenAccessibility = {
                        KeepAliveInspector.openAccessibilitySettings(context)
                        showFeedback("请在无障碍列表中开启「清屏」")
                    },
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
                    onOpenAccessibility = {
                        KeepAliveInspector.openAccessibilitySettings(context)
                        showFeedback("请在无障碍列表中找到并开启「清屏」")
                    },
                    onOpenBatteryOptimization = {
                        KeepAliveInspector.openBatteryOptimizationSettings(context)
                        showFeedback("请允许「清屏」忽略电池优化")
                    },
                    onOpenNotificationSettings = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            KeepAliveInspector.openNotificationSettings(context)
                            showFeedback("已跳转系统通知设置")
                        }
                    },
                    onOpenAutoStart = {
                        val hitVendor = KeepAliveInspector.openAutoStartSettings(context)
                        if (hitVendor) {
                            showFeedback("已跳转系统自启动管理，请允许「清屏」")
                        } else {
                            showFeedback("已打开应用详情页，请按页面指引开启自启动与无限制省电")
                        }
                    },
                    onOpenAppDetails = {
                        KeepAliveInspector.openAppDetailsSettings(context)
                        showFeedback("请点右上角菜单选择「允许受限设置」")
                    },
                    onToggleAutoStartConfirmed = {
                        showFeedback(viewModel.setAutoStartConfirmed(it))
                    },
                    onToggleKeepAliveNotification = {
                        showFeedback(viewModel.setKeepAliveNotificationEnabled(it))
                    },
                    onLoadInstalledApps = { viewModel.loadInstalledAppsIfNeeded() },
                    onToggleWhitelist = { pkg -> showFeedback(viewModel.toggleWhitelist(pkg)) }
                )
            }
        }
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
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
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
}
