package com.qingping.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.engine.rules.OcrRegionHint
import com.qingping.app.model.ShizukuAvailability
import com.qingping.app.service.AccessibilitySelfHealer
import com.qingping.app.service.KeepAliveInspector
import com.qingping.app.ui.MainUiState
import com.qingping.app.ui.components.AppIconBox
import com.qingping.app.ui.components.CobaltSwitch
import com.qingping.app.ui.components.rememberBottomSheetListNestedScrollConnection
import com.qingping.app.ui.components.HairlineDivider
import com.qingping.app.ui.components.RuleGovernanceSheet
import com.qingping.app.ui.components.SectionLabel
import com.qingping.app.ui.components.UtilitySurfaceCard
import com.qingping.app.ui.theme.LocalQingPingColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    appResolver: InstalledAppResolver,
    onOpenAccessibility: () -> Unit,
    onTriggerSelfHeal: () -> Unit,
    onRequestShizukuGrant: () -> Unit,
    onOpenShizukuDownload: () -> Unit = {},
    onOpenShizukuReleases: () -> Unit = {},
    onOpenShizukuStore: () -> Unit = {},
    onRefreshStatus: () -> Unit = {},
    onCopyAdbCommand: () -> Unit,
    onOpenBatteryOptimization: (alreadyIgnored: Boolean) -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onOpenAutoStart: () -> Unit,
    onOpenAppDetails: () -> Unit,
    onToggleAutoStartConfirmed: (Boolean) -> Unit,
    onToggleKeepAliveNotification: (Boolean) -> Unit,
    onLoadInstalledApps: () -> Unit,
    onToggleWhitelist: (String) -> Unit,
    onToggleRule: (ruleKey: String, enabled: Boolean) -> Unit,
    excludedSkipPhrases: Collection<String> = emptyList(),
    onRequestImportRules: () -> Unit,
    onRequestExportRulePack: () -> Unit = {},
    onOpenScreenshotTeach: () -> Unit = {},
    onAddCustomOcrWord: (
        packageName: String?,
        appName: String,
        word: String,
        isSkipWord: Boolean,
        regionHint: OcrRegionHint
    ) -> String? = { _, _, _, _, _ -> null },
    onRemoveCustomOcrWord: (packageName: String?, word: String, isSkipWord: Boolean) -> Unit = { _, _, _ -> },
    onDeleteLocalCustomOcrRule: (packageName: String?) -> Unit = {},
    onClearExternalRules: () -> Unit,
    onResetRuleGovernance: () -> Unit,
    onExportDiagnostics: () -> Unit,
    onClearDiagnostics: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current

    var showWhitelistSheet by remember { mutableStateOf(false) }
    var showRuleGovernanceSheet by remember { mutableStateOf(false) }
    var showClearDiagnosticsDialog by remember { mutableStateOf(false) }
    var showRestrictedGuide by remember { mutableStateOf(false) }
    val whitelistNames = state.whitelistPreviewNames

    val notificationStatusLabel = when {
        !state.keepAlive.notificationAllowed -> "未授权"
        !state.config.keepAliveNotificationEnabled -> "已关闭"
        !state.keepAlive.foregroundServiceRunning -> "未运行"
        else -> "运行中"
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        item {
            Column {
                Text(
                    text = "保活体检",
                    color = colors.inkPrimary,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "完成以下系统设置，降低清理后台与重启手机后失效的概率",
                    color = colors.inkSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            }
        }

        item {
            val canAutoHealAccessibility = state.keepAlive.accessibilityEnabled &&
                !state.keepAlive.accessibilityServiceAlive &&
                state.keepAlive.writeSecureSettingsGranted
            val accessibilityHealing = canAutoHealAccessibility && state.keepAlive.selfHealInProgress
            UtilitySurfaceCard {
                CheckItemRow(
                    title = "无障碍服务",
                    subtitle = "核心拦截与自动跳过所需权限",
                    isReady = state.keepAlive.accessibilityReady,
                    statusLabel = when {
                        state.keepAlive.accessibilityServiceAlive -> "已连接"
                        accessibilityHealing -> "重连中…"
                        state.keepAlive.accessibilityEnabled -> "已授权 · 未连接"
                        else -> "未授权"
                    },
                    actionLabel = when {
                        accessibilityHealing -> "重连中…"
                        canAutoHealAccessibility -> "自动重连"
                        state.keepAlive.accessibilityReady -> "查看"
                        else -> "去设置"
                    },
                    actionEnabled = !accessibilityHealing,
                    onAction = if (canAutoHealAccessibility) onTriggerSelfHeal else onOpenAccessibility
                )
                HairlineDivider()
                CheckItemRow(
                    title = "忽略电池优化",
                    subtitle = "避免锁屏或闲置后被系统省电冻结",
                    isReady = state.keepAlive.batteryOptimizationIgnored,
                    statusLabel = if (state.keepAlive.batteryOptimizationIgnored) "已开启" else "未开启",
                    actionLabel = if (state.keepAlive.batteryOptimizationIgnored) "查看" else "去设置",
                    onAction = { onOpenBatteryOptimization(state.keepAlive.batteryOptimizationIgnored) }
                )
                HairlineDivider()
                CheckItemRow(
                    title = "常驻守护通知",
                    subtitle = state.keepAlive.lastRecovery ?: "显示可见的守护通知；不代表无障碍服务已连接",
                    isReady = state.keepAlive.notificationReady,
                    statusLabel = notificationStatusLabel,
                    actionLabel = if (state.keepAlive.notificationReady) "查看" else "去设置",
                    onAction = onOpenNotificationSettings
                )
                HairlineDivider()
                CheckItemRow(
                    title = "开机自启动",
                    subtitle = "手动确认的厂商设置；不代表系统已恢复服务",
                    isReady = state.keepAlive.autoStartConfirmed,
                    statusLabel = if (state.keepAlive.autoStartConfirmed) "已确认" else "待设置",
                    actionLabel = "去设置",
                    onAction = onOpenAutoStart
                )
                HairlineDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.subtleBlock.copy(alpha = 0.55f))
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Text(
                        text = KeepAliveInspector.deviceBrandHint(),
                        color = colors.inkSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "已在系统设置中开启自启动并锁定后台",
                            color = colors.inkPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        CobaltSwitch(
                            checked = state.config.autoStartConfirmed,
                            onCheckedChange = onToggleAutoStartConfirmed
                        )
                    }
                }
            }
        }

        item {
            AutoReconnectCard(
                state = state,
                onRequestShizukuGrant = onRequestShizukuGrant,
                onOpenShizukuDownload = onOpenShizukuDownload,
                onOpenShizukuReleases = onOpenShizukuReleases,
                onOpenShizukuStore = onOpenShizukuStore,
                onRefreshStatus = onRefreshStatus,
                onCopyAdbCommand = onCopyAdbCommand,
                onTriggerSelfHeal = onTriggerSelfHeal
            )
        }

        item {
            UtilitySurfaceCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showRestrictedGuide = !showRestrictedGuide
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "安卓 13 及以上无障碍开关置灰怎么办？",
                        color = colors.inkPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = if (showRestrictedGuide) "收起" else "展开",
                        color = colors.cobalt,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (showRestrictedGuide) {
                    HairlineDivider(startIndent = 0.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "1. 点击下方按钮打开「清屏」的系统应用详情页。",
                            color = colors.inkSecondary,
                            fontSize = 12.sp
                        )
                        Text(
                            text = "2. 点击右上角「⋮」更多菜单，选择「允许受限设置」并验证锁屏密码。",
                            color = colors.inkSecondary,
                            fontSize = 12.sp
                        )
                        Text(
                            text = "3. 返回系统「无障碍」页面，即可正常开启「清屏」。",
                            color = colors.inkSecondary,
                            fontSize = 12.sp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.cobaltSoft)
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onOpenAppDetails()
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "打开清屏应用详情页",
                                color = colors.cobalt,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        item {
            Column {
                SectionLabel("应用白名单")
                UtilitySurfaceCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onLoadInstalledApps()
                                showWhitelistSheet = true
                            }
                            .padding(horizontal = 16.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (whitelistNames.isEmpty()) {
                                    "管理不拦截的应用"
                                } else {
                                    "已保护 ${whitelistNames.size} 个应用"
                                },
                                color = colors.inkPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = if (whitelistNames.isEmpty()) {
                                    "白名单内的应用不执行点击与拉回（微信、支付宝等已默认免误触拉回）"
                                } else {
                                    whitelistNames.take(5).joinToString("、") +
                                        if (whitelistNames.size > 5) " 等" else ""
                                },
                                color = colors.inkSecondary,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "管理 ›",
                            color = colors.cobalt,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        item {
            Column {
                SectionLabel("规则治理与外部导入")
                UtilitySurfaceCard {
                    val customOcrWordCount = state.ruleState.effectiveCustomOcrRules.sumOf {
                        it.skipKeywords.size + it.adEvidenceKeywords.size
                    }
                    val ruleSummary = buildString {
                        append("已启用 ${state.ruleState.activeCount} 条规则 · $customOcrWordCount 条 OCR 自定义词")
                        if (state.ruleState.externalCount > 0) {
                            append("（含外部 ${state.ruleState.externalCount} 条）")
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onLoadInstalledApps()
                                showRuleGovernanceSheet = true
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "规则管理与自定义词",
                                color = colors.inkPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = ruleSummary,
                                color = colors.inkSecondary,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "管理 ›",
                            color = colors.cobalt,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    HairlineDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenScreenshotTeach()
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "选图教清屏",
                                color = colors.inkPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "选一张漏拦截图本地识别试跑，并保存专属识别词",
                                color = colors.inkSecondary,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "去教一次 ›",
                            color = colors.cobalt,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        item {
            Column {
                SectionLabel("后台与隐私")
                UtilitySurfaceCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "显示常驻守护通知",
                                color = colors.inkPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "在通知栏展示今日拦截次数并增强保活",
                                color = colors.inkSecondary,
                                fontSize = 12.sp
                            )
                        }
                        CobaltSwitch(
                            checked = state.config.keepAliveNotificationEnabled,
                            onCheckedChange = onToggleKeepAliveNotification
                        )
                    }
                    HairlineDivider()
                    val ocrStatusText = when {
                        !state.keepAlive.ocrSupportedOnDevice -> "系统不支持"
                        !state.config.ocrFallbackEnabled -> "未开启"
                        state.keepAlive.accessibilityServiceAlive && !state.keepAlive.ocrScreenshotCapable -> "待重开无障碍"
                        else -> "已开启"
                    }
                    val ocrStatusColor = when {
                        !state.keepAlive.ocrSupportedOnDevice -> colors.inkTertiary
                        !state.config.ocrFallbackEnabled -> colors.inkSecondary
                        state.keepAlive.accessibilityServiceAlive && !state.keepAlive.ocrScreenshotCapable -> colors.pendingText
                        else -> colors.cobalt
                    }
                    val ocrStatusDesc = when {
                        !state.keepAlive.ocrSupportedOnDevice ->
                            "需要 Android 11 及以上系统，当前仅使用无障碍识别"
                        !state.config.ocrFallbackEnabled ->
                            "默认关闭，可在「守护」页阅读说明后手动开启"
                        state.keepAlive.accessibilityServiceAlive && !state.keepAlive.ocrScreenshotCapable ->
                            "已开启，需在系统无障碍中重开「清屏」激活取帧能力"
                        else ->
                            "已开启，仅在开屏窗口且无障碍未命中时短暂本地识别"
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "本地 OCR 兜底状态",
                                color = colors.inkPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = ocrStatusDesc,
                                color = colors.inkSecondary,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = ocrStatusText,
                            color = ocrStatusColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    HairlineDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "隐私诊断日志",
                                color = colors.inkPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "本地保留 ${state.diagnosticCount} 条脱敏诊断（最多 7 天 / 500 条，不含页面文字与截图）",
                                color = colors.inkSecondary,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 36.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.cobaltSoft)
                                    .border(1.dp, colors.cobalt.copy(alpha = 0.25f), RoundedCornerShape(8.dp))
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onExportDiagnostics()
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "导出脱敏日志",
                                    color = colors.cobalt,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            val canClearLogs = state.diagnosticCount > 0
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 36.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (canClearLogs) colors.subtleBlock else colors.subtleBlock.copy(alpha = 0.55f))
                                    .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                                    .clickable(enabled = canClearLogs) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        showClearDiagnosticsDialog = true
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "清空日志",
                                    color = if (canClearLogs) colors.danger else colors.inkTertiary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                    HairlineDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "纯本地离线运行 · 零联网权限",
                            color = colors.inkPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "清屏未申请网络权限（无 INTERNET）且已关闭系统云端自动备份。即使开启本地 OCR 兜底，开屏识别画面也仅在内存中短暂存在并用完即释放，绝不保存或上传。",
                            color = colors.inkSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
            }
        }
    }

    if (showWhitelistSheet) {
        WhitelistPickerSheet(
            state = state,
            appResolver = appResolver,
            onDismiss = { showWhitelistSheet = false },
            onToggleWhitelist = onToggleWhitelist
        )
    }

    if (showRuleGovernanceSheet) {
        RuleGovernanceSheet(
            ruleState = state.ruleState,
            installedApps = state.installedApps,
            installedAppsLoaded = state.installedAppsLoaded,
            appResolver = appResolver,
            excludedSkipPhrases = excludedSkipPhrases,
            onLoadInstalledApps = onLoadInstalledApps,
            onDismiss = { showRuleGovernanceSheet = false },
            onToggleRule = onToggleRule,
            onRequestImportRules = onRequestImportRules,
            onRequestExportRulePack = onRequestExportRulePack,
            onOpenScreenshotTeach = {
                showRuleGovernanceSheet = false
                onOpenScreenshotTeach()
            },
            onAddCustomOcrWord = onAddCustomOcrWord,
            onRemoveCustomOcrWord = onRemoveCustomOcrWord,
            onDeleteLocalCustomOcrRule = onDeleteLocalCustomOcrRule,
            onClearExternalRules = onClearExternalRules,
            onResetRuleGovernance = onResetRuleGovernance
        )
    }

    if (showClearDiagnosticsDialog) {
        AlertDialog(
            onDismissRequest = { showClearDiagnosticsDialog = false },
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = { Text("清空本地脱敏诊断日志？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "将删除本地保留的 ${state.diagnosticCount} 条脱敏诊断记录，不影响拦截统计与规则设置。",
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        showClearDiagnosticsDialog = false
                        onClearDiagnostics()
                    }
                ) {
                    Text("确认清空", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDiagnosticsDialog = false }) {
                    Text("取消", color = colors.inkSecondary)
                }
            }
        )
    }
}

@Composable
private fun AutoReconnectCard(
    state: MainUiState,
    onRequestShizukuGrant: () -> Unit,
    onOpenShizukuDownload: () -> Unit,
    onOpenShizukuReleases: () -> Unit,
    onOpenShizukuStore: () -> Unit,
    onRefreshStatus: () -> Unit,
    onCopyAdbCommand: () -> Unit,
    onTriggerSelfHeal: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val darkTheme = isSystemInDarkTheme()
    var showShizukuInstallDialog by remember { mutableStateOf(false) }
    val keepAlive = state.keepAlive
    val granted = keepAlive.writeSecureSettingsGranted
    val disconnected = keepAlive.accessibilityEnabled && !keepAlive.accessibilityServiceAlive

    val badgeBg = if (granted) {
        if (darkTheme) Color(0xFF052E16) else Color(0xFFDCFCE7)
    } else {
        colors.subtleBlock
    }
    val badgeText = if (granted) {
        if (darkTheme) Color(0xFF4ADE80) else Color(0xFF15803D)
    } else {
        colors.inkSecondary
    }

    UtilitySurfaceCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "断连自动重连（高级 · 可选）",
                    color = colors.inkPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeBg)
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = if (granted) "已授权 · 断连自动重连" else "未开启 · 可选",
                        color = badgeText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "仅用于在划掉后台或重启后自动重新连接已开启的无障碍服务，授权一次即可长期生效（即使关闭 Shizuku 或拔掉数据线也有效），绝不会在您主动关闭无障碍时越权打开。",
                color = colors.inkSecondary,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )

            if (!granted) {
                Spacer(modifier = Modifier.height(14.dp))
                HairlineDivider(startIndent = 0.dp)
                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = "方式一：通过 Shizuku 免电脑授权",
                    color = colors.inkPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(8.dp))

                val shizukuButtonText = when (keepAlive.shizukuAvailability) {
                    ShizukuAvailability.READY -> "通过 Shizuku 一键授权"
                    ShizukuAvailability.NEED_PERMISSION -> "向 Shizuku 申请并一键授权"
                    ShizukuAvailability.NOT_RUNNING -> "先打开 Shizuku 启动服务"
                    ShizukuAvailability.NOT_INSTALLED -> "获取 Shizuku（免电脑授权）"
                }
                val isPrimaryCta = keepAlive.shizukuAvailability == ShizukuAvailability.READY ||
                    keepAlive.shizukuAvailability == ShizukuAvailability.NEED_PERMISSION
                val shizukuBtnBg = if (isPrimaryCta) colors.cobalt else colors.cobaltSoft
                val shizukuBtnBorder = if (isPrimaryCta) colors.cobalt else colors.cobalt.copy(alpha = 0.25f)
                val shizukuBtnTextColor = if (isPrimaryCta) colors.cobaltOnAccent else colors.cobalt

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(shizukuBtnBg)
                        .border(1.dp, shizukuBtnBorder, RoundedCornerShape(8.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (keepAlive.shizukuAvailability == ShizukuAvailability.NOT_INSTALLED) {
                                showShizukuInstallDialog = true
                            } else {
                                onRequestShizukuGrant()
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = shizukuButtonText,
                        color = shizukuBtnTextColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "方式二：使用电脑 ADB 单次授权",
                    color = colors.inkPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.subtleBlock)
                        .border(1.dp, colors.hairline, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = AccessibilitySelfHealer.ADB_GRANT_COMMAND,
                        color = colors.inkPrimary,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = 32.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(colors.surface)
                                .border(1.dp, colors.hairline, RoundedCornerShape(7.dp))
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onCopyAdbCommand()
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "复制命令",
                                color = colors.cobalt,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "已具备免重开自愈能力，打开清屏或开机后如检测到断连将自动重连。",
                    color = colors.inkPrimary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Medium
                )
                if (disconnected) {
                    val healing = keepAlive.selfHealInProgress
                    Spacer(modifier = Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .heightIn(min = 38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (healing) colors.cobalt.copy(alpha = 0.55f) else colors.cobalt)
                            .clickable(enabled = !healing) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onTriggerSelfHeal()
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (healing) "重连中…" else "立即尝试自动重连",
                            color = colors.cobaltOnAccent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }

    if (showShizukuInstallDialog) {
        ShizukuInstallGuideDialog(
            onDismiss = { showShizukuInstallDialog = false },
            onOpenShizukuDownload = {
                showShizukuInstallDialog = false
                onOpenShizukuDownload()
            },
            onOpenShizukuStore = {
                showShizukuInstallDialog = false
                onOpenShizukuStore()
            },
            onOpenShizukuReleases = {
                showShizukuInstallDialog = false
                onOpenShizukuReleases()
            },
            onRefreshStatus = {
                showShizukuInstallDialog = false
                onRefreshStatus()
            }
        )
    }
}

@Composable
private fun ShizukuInstallGuideDialog(
    onDismiss: () -> Unit,
    onOpenShizukuDownload: () -> Unit,
    onOpenShizukuStore: () -> Unit,
    onOpenShizukuReleases: () -> Unit,
    onRefreshStatus: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        titleContentColor = colors.inkPrimary,
        textContentColor = colors.inkSecondary,
        title = {
            Text(
                text = "安装 Shizuku（免电脑授权）",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "清屏保持零联网权限，不内置第三方安装包。点击下方入口将调起系统浏览器或应用商店，前往 Shizuku 官方渠道安装最新版。",
                    color = colors.inkSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.subtleBlock)
                        .border(1.dp, colors.hairline, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "① 前往官方渠道安装 Shizuku",
                        color = colors.inkPrimary,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp
                    )
                    Text(
                        text = "② 在 Shizuku 中按提示用无线调试启动服务",
                        color = colors.inkPrimary,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp
                    )
                    Text(
                        text = "③ 返回清屏点击「通过 Shizuku 一键授权」（授权一次长期生效，之后关闭或卸载 Shizuku 也不影响自动重连）",
                        color = colors.inkPrimary,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Button(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onOpenShizukuDownload()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.cobalt,
                        contentColor = colors.cobaltOnAccent
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "前往 Shizuku 官网下载",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenShizukuStore()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 38.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, colors.hairline),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "应用商店查找",
                            color = colors.inkPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenShizukuReleases()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 38.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, colors.hairline),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "GitHub 发布页",
                            color = colors.inkPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onRefreshStatus()
                }
            ) {
                Text(
                    text = "已装好，刷新检测",
                    color = colors.cobalt,
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "取消",
                    color = colors.inkSecondary
                )
            }
        }
    )
}

@Composable
private fun CheckItemRow(
    title: String,
    subtitle: String,
    isReady: Boolean,
    statusLabel: String,
    actionLabel: String,
    actionEnabled: Boolean = true,
    onAction: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = actionEnabled) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onAction()
            }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (isReady) colors.inkPrimary else colors.pendingBg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (isReady) "✓" else "!",
                color = if (isReady) colors.surface else colors.pendingText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = colors.inkPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = colors.inkSecondary,
                fontSize = 12.sp
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = statusLabel,
                color = if (isReady) colors.inkSecondary else colors.pendingText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            if (!isReady || actionLabel == "去设置") {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = actionLabel,
                    color = if (actionEnabled) colors.cobalt else colors.inkTertiary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WhitelistPickerSheet(
    state: MainUiState,
    appResolver: InstalledAppResolver,
    onDismiss: () -> Unit,
    onToggleWhitelist: (String) -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    val listNestedScroll = rememberBottomSheetListNestedScrollConnection(listState)
    var query by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(false) }

    // 打开面板时锁定初始白名单排序，避免用户点开关时列表行突然跳走
    val initialWhitelisted = remember { state.config.whitelistPackages }

    val filtered = remember(state.installedApps, query, showSystemApps, initialWhitelisted) {
        val q = query.trim()
        state.installedApps
            .filter { app ->
                val visibleByType = showSystemApps || !app.isSystemApp || app.packageName in initialWhitelisted
                val matchesQuery = q.isEmpty() ||
                    app.appName.contains(q, ignoreCase = true) ||
                    app.packageName.contains(q, ignoreCase = true)
                visibleByType && matchesQuery
            }
            .sortedWith(
                compareByDescending<com.qingping.app.model.InstalledAppInfo> { it.packageName in initialWhitelisted }
                    .thenBy { it.isSystemApp }
                    .thenBy { it.appName.lowercase() }
            )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "应用白名单",
                        color = colors.inkPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "开启开关的应用将完全跳过拦截与防误触检测",
                        color = colors.inkSecondary,
                        fontSize = 12.sp
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .heightIn(min = 36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (showSystemApps) colors.cobaltSoft else colors.subtleBlock)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showSystemApps = !showSystemApps
                        }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (showSystemApps) "隐藏系统应用" else "显示系统应用",
                        color = if (showSystemApps) colors.cobalt else colors.inkSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索应用名称或包名", color = colors.inkTertiary, fontSize = 14.sp) },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.cobalt,
                    unfocusedBorderColor = colors.hairline,
                    focusedContainerColor = colors.canvas,
                    unfocusedContainerColor = colors.canvas
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(12.dp))

            if (!state.installedAppsLoaded) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("正在读取已安装应用…", color = colors.inkSecondary, fontSize = 13.sp)
                }
            } else if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("未找到匹配的应用", color = colors.inkSecondary, fontSize = 13.sp)
                }
            } else {
                LazyColumn(
                    state = listState,
                    overscrollEffect = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 160.dp, max = 360.dp)
                        .nestedScroll(listNestedScroll)
                ) {
                    itemsIndexed(filtered, key = { _, item -> item.packageName }) { idx, app ->
                        val isProtected = app.packageName in state.config.whitelistPackages
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleWhitelist(app.packageName) }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppIconBox(
                                packageName = app.packageName,
                                appName = app.appName,
                                appResolver = appResolver,
                                size = 36.dp
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = app.appName,
                                    color = colors.inkPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = app.packageName,
                                    color = colors.inkTertiary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            CobaltSwitch(
                                checked = isProtected,
                                onCheckedChange = { onToggleWhitelist(app.packageName) }
                            )
                        }
                        if (idx < filtered.lastIndex) {
                            HairlineDivider(startIndent = 48.dp)
                        }
                    }
                }
            }
        }
    }
}
