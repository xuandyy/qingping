package com.qingping.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qingping.app.ui.MainUiState
import com.qingping.app.ui.components.CobaltSwitch
import com.qingping.app.ui.components.HairlineDivider
import com.qingping.app.ui.components.SectionLabel
import com.qingping.app.ui.components.UtilitySurfaceCard
import com.qingping.app.ui.theme.LocalQingPingColors
import java.text.NumberFormat
import java.util.Locale

@Composable
fun GuardScreen(
    state: MainUiState,
    onToggleMaster: (Boolean) -> Unit,
    onToggleSplash: (Boolean) -> Unit,
    onSetWarmResumeSkip: (Boolean) -> Unit,
    onSetOcrFallback: (Boolean, Boolean) -> Unit,
    onSetMiniProgramOcr: (Boolean) -> Unit,
    onOpenScreenshotTeach: () -> Unit = {},
    onToggleMistap: (Boolean) -> Unit,
    onSelectMistapWindow: (Int) -> Unit,
    onToggleToast: (Boolean) -> Unit,
    onOpenAccessibility: () -> Unit,
    onTriggerSelfHeal: () -> Unit,
    onOpenSettingsTab: () -> Unit,
    onJumpToKeepAlive: () -> Unit,
    onJumpToStats: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val numberFormat = remember { NumberFormat.getIntegerInstance(Locale.US) }
    var showOcrConsentDialog by remember { mutableStateOf(false) }

    val isGuarding = state.keepAlive.accessibilityReady && state.config.masterEnabled
    val statusText = when {
        !state.keepAlive.accessibilityReady && state.keepAlive.accessibilityEnabled && state.keepAlive.selfHealInProgress ->
            "正在自动重连无障碍服务…"
        !state.keepAlive.accessibilityReady && state.keepAlive.accessibilityEnabled ->
            "无障碍服务已断开连接"
        !state.keepAlive.accessibilityReady ->
            "等待开启无障碍服务"
        !state.config.masterEnabled ->
            "守护已暂停"
        else ->
            "守护运行中"
    }
    val statusDotColor = when {
        isGuarding -> colors.cobalt
        !state.keepAlive.accessibilityReady -> colors.pendingText
        else -> colors.inkTertiary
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
                    text = "清屏",
                    color = colors.inkPrimary,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusDotColor)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = statusText,
                        color = if (isGuarding) colors.cobalt else colors.inkSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        if (!state.keepAlive.accessibilityReady && !state.keepAlive.accessibilityEnabled) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.cobaltSoft)
                        .border(1.dp, colors.cobalt.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenAccessibility()
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "尚未授予无障碍权限",
                            color = colors.inkPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "开启后才能自动跳过开屏与拦截误触跳转",
                            color = colors.inkSecondary,
                            fontSize = 12.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "去开启",
                        color = colors.cobalt,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        if (!state.keepAlive.accessibilityReady && state.keepAlive.accessibilityEnabled) {
            item {
                val canAutoHeal = state.keepAlive.writeSecureSettingsGranted
                val healing = state.keepAlive.selfHealInProgress
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.pendingBg)
                        .border(1.dp, colors.pendingText.copy(alpha = 0.32f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Text(
                        text = "无障碍服务已断开连接",
                        color = colors.inkPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (canAutoHeal) {
                            "系统在清理后台后断开了连接，可一键自动重连，或稍候自动恢复。"
                        } else {
                            "手动划掉后台后，系统不会自动重连无障碍。请先关闭再重新打开无障碍开关（建议在最近任务中锁定清屏，或在设置页开启免电脑自动重连）。"
                        },
                        color = colors.inkPrimary.copy(alpha = 0.82f),
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (canAutoHeal) {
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
                                    text = if (healing) "重连中…" else "立即自动重连",
                                    color = colors.cobaltOnAccent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.surface)
                                    .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onOpenAccessibility()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "手动去设置",
                                    color = colors.inkPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.cobalt)
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onOpenAccessibility()
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "去重开无障碍",
                                    color = colors.cobaltOnAccent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.surface)
                                    .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onOpenSettingsTab()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "开启自动重连",
                                    color = colors.cobalt,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            UtilitySurfaceCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "自动跳过与防误触",
                            color = colors.inkPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = if (state.config.masterEnabled) {
                                "开屏跳过与误触拦截已就绪"
                            } else {
                                "当前已暂停，不执行任何点击或返回"
                            },
                            color = colors.inkSecondary,
                            fontSize = 12.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    CobaltSwitch(
                        checked = state.config.masterEnabled,
                        onCheckedChange = onToggleMaster
                    )
                }
            }
        }

        item {
            Column {
                SectionLabel("今日概览")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MetricTile(
                        value = numberFormat.format(state.summary.todayCount),
                        label = "今日拦截",
                        onClick = onJumpToStats,
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        value = numberFormat.format(state.summary.totalCount),
                        label = "累计拦截",
                        onClick = onJumpToStats,
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        value = formatSavedTime(state.summary.savedSeconds),
                        label = "估算节省",
                        onClick = onJumpToStats,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        item {
            Column {
                SectionLabel("拦截策略")
                UtilitySurfaceCard {
                    val splashSubtitle = if (state.ruleState.externalCount > 0) {
                        "当前生效 ${state.splashRuleCount} 条规则（含外部 ${state.ruleState.externalCount} 条）"
                    } else {
                        "内置 ${state.splashRuleCount} 条开屏规则 + 通用模板"
                    }
                    SettingSwitchRow(
                        title = "开屏广告跳过",
                        subtitle = splashSubtitle,
                        checked = state.config.splashSkipEnabled,
                        enabled = state.config.masterEnabled,
                        onCheckedChange = onToggleSplash
                    )
                    HairlineDivider()
                    SettingSwitchRow(
                        title = "后台切回广告跳过",
                        subtitle = "从后台或锁屏返回应用时重新检查开屏广告，不影响系统选图",
                        checked = state.config.warmResumeSkipEnabled,
                        enabled = state.config.masterEnabled && state.config.splashSkipEnabled,
                        onCheckedChange = onSetWarmResumeSkip
                    )
                    HairlineDivider()
                    val status = state.keepAlive
                    val config = state.config
                    val ocrSwitchEnabled = config.masterEnabled &&
                        config.splashSkipEnabled &&
                        status.ocrSupportedOnDevice
                    val ocrSubtitle = when {
                        !status.ocrSupportedOnDevice ->
                            "需要 Android 11 及以上系统；当前设备继续使用无障碍识别"
                        config.ocrFallbackEnabled ->
                            "无障碍未命中时，仅在开屏窗口内本地短暂识别「跳过」与广告证据，画面用完即释放"
                        else ->
                            "默认关闭。开启后仅在无障碍未命中且处于开屏窗口内时本地分析，不保存不上传"
                    }
                    SettingSwitchRow(
                        title = "自绘广告本地识别（OCR 兜底）",
                        subtitle = ocrSubtitle,
                        checked = config.ocrFallbackEnabled && status.ocrSupportedOnDevice,
                        enabled = ocrSwitchEnabled,
                        onCheckedChange = { targetEnabled ->
                            if (targetEnabled) {
                                if (!config.ocrConsentAccepted) {
                                    showOcrConsentDialog = true
                                } else {
                                    onSetOcrFallback(true, true)
                                }
                            } else {
                                onSetOcrFallback(false, config.ocrConsentAccepted)
                            }
                        }
                    )
                    if (config.ocrFallbackEnabled &&
                        status.ocrSupportedOnDevice &&
                        status.accessibilityServiceAlive &&
                        !status.ocrScreenshotCapable
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(colors.pendingBg)
                                .border(
                                    1.dp,
                                    colors.pendingText.copy(alpha = 0.25f),
                                    RoundedCornerShape(10.dp)
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "无障碍截屏能力尚未激活（常见于覆盖升级后），当前已自动回退为无障碍识别。请在系统无障碍中关闭再重新开启「清屏」即可生效。",
                                color = colors.pendingText,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "去无障碍设置",
                                color = colors.cobalt,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onOpenAccessibility()
                                    }
                                    .padding(vertical = 4.dp, horizontal = 2.dp)
                            )
                        }
                    }
                    if (config.ocrFallbackEnabled && config.ocrConsentAccepted) {
                        HairlineDivider(startIndent = 28.dp)
                        SettingSwitchRow(
                            title = "微信/支付宝小程序开屏补查",
                            subtitle = "仅识别小程序左上角广告出口，严禁点击右上角退出胶囊",
                            checked = config.miniProgramOcrEnabled,
                            enabled = config.masterEnabled && config.splashSkipEnabled,
                            onCheckedChange = onSetMiniProgramOcr
                        )
                    }
                    HairlineDivider(startIndent = 28.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenScreenshotTeach()
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "漏拦自救 · 选一张截图教清屏认一次",
                                color = colors.inkPrimary,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "本地内存中识别并试跑，不保存图片",
                                color = colors.inkSecondary,
                                fontSize = 11.5.sp
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "去教一次 ›",
                            color = colors.cobalt,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    HairlineDivider()
                    SettingSwitchRow(
                        title = "误触跳转拦截与拉回",
                        subtitle = "拦截开屏期跳转弹窗与意外跳走（自动放行支付宝/微信支付）",
                        checked = state.config.mistapGuardEnabled,
                        enabled = state.config.masterEnabled,
                        onCheckedChange = onToggleMistap
                    )
                    if (state.config.mistapGuardEnabled) {
                        val chipsEnabled = state.config.masterEnabled
                        HairlineDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "开屏误触保护窗",
                                color = if (chipsEnabled) colors.inkSecondary else colors.inkTertiary,
                                fontSize = 13.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(2, 4, 6).forEach { sec ->
                                    val selected = state.config.mistapWindowSeconds == sec
                                    val chipBg = when {
                                        !chipsEnabled -> colors.subtleBlock.copy(alpha = 0.55f)
                                        selected -> colors.cobaltSoft
                                        else -> colors.subtleBlock
                                    }
                                    val chipBorder = when {
                                        !chipsEnabled -> colors.hairline
                                        selected -> colors.cobalt
                                        else -> colors.hairline
                                    }
                                    val chipText = when {
                                        !chipsEnabled -> colors.inkTertiary
                                        selected -> colors.cobalt
                                        else -> colors.inkSecondary
                                    }
                                    Box(
                                        modifier = Modifier
                                            .heightIn(min = 36.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(chipBg)
                                            .border(1.dp, chipBorder, RoundedCornerShape(8.dp))
                                            .clickable(enabled = chipsEnabled) {
                                                if (!selected) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    onSelectMistapWindow(sec)
                                                }
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "${sec}秒",
                                            color = chipText,
                                            fontSize = 12.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                        )
                                    }
                                }
                            }
                        }
                    }
                    HairlineDivider()
                    SettingSwitchRow(
                        title = "拦截时轻提示",
                        subtitle = "成功跳过广告或拉回误触时在底部短暂提示",
                        checked = state.config.toastFeedbackEnabled,
                        enabled = state.config.masterEnabled,
                        onCheckedChange = onToggleToast
                    )
                    HairlineDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onJumpToKeepAlive()
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "保活体检",
                                color = colors.inkPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (state.keepAlive.pendingCount == 0) {
                                    "4 项系统保活配置已全部完成"
                                } else {
                                    "${state.keepAlive.pendingCount} 项系统设置待处理，点此查看"
                                },
                                color = if (state.keepAlive.pendingCount == 0) colors.inkSecondary else colors.pendingText,
                                fontSize = 12.sp
                            )
                        }
                        Text(
                            text = "${state.keepAlive.readyCount}/4 ›",
                            color = if (state.keepAlive.pendingCount == 0) colors.inkSecondary else colors.cobalt,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = TextStyle(fontFeatureSettings = "tnum")
                        )
                    }
                }
            }
        }
    }

    if (showOcrConsentDialog) {
        AlertDialog(
            onDismissRequest = { showOcrConsentDialog = false },
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = {
                Text(
                    text = "开启自绘广告本地识别？",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OcrConsentPoint(
                        title = "1. 何时触发",
                        body = "仅在第一层无障碍控件未识别到跳过按钮时，于进入应用后的 9.5 秒开屏保护窗口内短暂采样（最多 5 帧，识别到常规页面即提前停止），绝不持续截屏。"
                    )
                    OcrConsentPoint(
                        title = "2. 如何防误触",
                        body = "同时结合「跳过」/倒计时文字、按钮轮廓与广告标识等多重证据，证据不足时宁可漏拦也不会点击。"
                    )
                    OcrConsentPoint(
                        title = "3. 隐私承诺",
                        body = "完全在手机本地离线识别，画面仅在内存中短暂存在并立即释放，不保存、不上传、零联网权限。"
                    )
                    OcrConsentPoint(
                        title = "4. 权限说明",
                        body = "依赖系统无障碍按需取帧能力（如系覆盖升级安装，可能需在系统无障碍中重开一次「清屏」生效）。"
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        showOcrConsentDialog = false
                        onSetOcrFallback(true, true)
                    }
                ) {
                    Text(
                        text = "同意并开启",
                        color = colors.cobalt,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showOcrConsentDialog = false }) {
                    Text(
                        text = "暂不开启",
                        color = colors.inkSecondary
                    )
                }
            }
        )
    }
}

@Composable
private fun OcrConsentPoint(
    title: String,
    body: String
) {
    val colors = LocalQingPingColors.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            color = colors.inkPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = body,
            color = colors.inkSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
    }
}

@Composable
private fun MetricTile(
    value: String,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
            .clickable {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(vertical = 14.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = value,
            color = colors.inkPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            style = TextStyle(fontFeatureSettings = "tnum")
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = label,
            color = colors.inkSecondary,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = LocalQingPingColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = if (enabled) colors.inkPrimary else colors.inkTertiary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = if (enabled) colors.inkSecondary else colors.inkTertiary,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        CobaltSwitch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange
        )
    }
}

private fun formatSavedTime(seconds: Int): String {
    return when {
        seconds < 60 -> "${seconds}秒"
        seconds < 3600 -> "${seconds / 60}分钟"
        else -> {
            val hours = seconds / 3600f
            String.format(Locale.US, "%.1f小时", hours)
        }
    }
}
