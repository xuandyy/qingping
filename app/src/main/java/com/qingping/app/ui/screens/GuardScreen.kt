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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
    onToggleMistap: (Boolean) -> Unit,
    onSelectMistapWindow: (Int) -> Unit,
    onToggleToast: (Boolean) -> Unit,
    onOpenAccessibility: () -> Unit,
    onJumpToKeepAlive: () -> Unit,
    onJumpToStats: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val numberFormat = remember { NumberFormat.getIntegerInstance(Locale.US) }

    val isGuarding = state.keepAlive.accessibilityReady && state.config.masterEnabled
    val statusText = when {
        !state.keepAlive.accessibilityReady && state.keepAlive.accessibilityEnabled -> "已授权，等待系统连接"
        !state.keepAlive.accessibilityReady -> "等待开启无障碍服务"
        !state.config.masterEnabled -> "守护已暂停"
        else -> "守护运行中"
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
                    SettingSwitchRow(
                        title = "开屏广告跳过",
                        subtitle = "启动 7 秒窗内自动跳过 · 内置 ${state.splashRuleCount} 条开屏规则",
                        checked = state.config.splashSkipEnabled,
                        enabled = state.config.masterEnabled,
                        onCheckedChange = onToggleSplash
                    )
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
