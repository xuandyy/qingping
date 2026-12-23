package com.qingping.app.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.model.AppBlockStat
import com.qingping.app.model.BlockEvent
import com.qingping.app.model.StatsRange
import com.qingping.app.ui.MainUiState
import com.qingping.app.ui.components.AppIconBox
import com.qingping.app.ui.components.HairlineDivider
import com.qingping.app.ui.components.SegmentedSelector
import com.qingping.app.ui.components.UtilitySurfaceCard
import com.qingping.app.ui.theme.LocalQingPingColors
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(
    state: MainUiState,
    appResolver: InstalledAppResolver,
    onSelectRange: (StatsRange) -> Unit,
    onClearAll: () -> Unit,
    onClearApp: (String) -> Unit,
    onToggleWhitelist: (String) -> Unit,
    loadRecentEvents: suspend (String) -> List<BlockEvent>
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val numberFormat = NumberFormat.getIntegerInstance(Locale.US)

    var showClearAllDialog by remember { mutableStateOf(false) }
    var inspectedStat by remember { mutableStateOf<AppBlockStat?>(null) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 顶部标题与清空操作
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "拦截统计",
                    color = colors.inkPrimary,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp
                )
                if (state.summary.totalCount > 0) {
                    Text(
                        text = "清空",
                        color = colors.inkSecondary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showClearAllDialog = true
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // 时间分段选择器：今日 / 近7天 / 全部
        item {
            SegmentedSelector(
                items = StatsRange.entries,
                selected = state.selectedRange,
                labelOf = { it.label },
                onSelect = onSelectRange
            )
        }

        // 核心汇总数字（大号等宽字体 + 拆分行）
        item {
            Column(modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = numberFormat.format(state.rangeTotal),
                        color = colors.inkPrimary,
                        fontSize = 36.sp,
                        fontWeight = FontWeight.Bold,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "次",
                        color = colors.inkSecondary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(bottom = 5.dp)
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "开屏跳过 ${numberFormat.format(state.rangeSplash)} · 误触拦截 ${numberFormat.format(state.rangeMistap)}",
                    color = colors.inkSecondary,
                    fontSize = 13.sp,
                    style = TextStyle(fontFeatureSettings = "tnum")
                )
            }
        }

        // 按 App 排行列表（每行显示真实 App 图标）
        if (state.appStats.isEmpty()) {
            item {
                UtilitySurfaceCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "暂无拦截记录",
                            color = colors.inkPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "开启无障碍守护后，打开其他应用产生的跳过和防误触会自动记录在这里",
                            color = colors.inkSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        } else {
            item {
                UtilitySurfaceCard {
                    state.appStats.forEachIndexed { index, stat ->
                        val appName = remember(stat.packageName) {
                            appResolver.resolveAppName(stat.packageName)
                        }
                        AppStatRow(
                            rank = index + 1,
                            stat = stat,
                            appName = appName,
                            appResolver = appResolver,
                            numberFormat = numberFormat,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                inspectedStat = stat
                            }
                        )
                        if (index < state.appStats.lastIndex) {
                            HairlineDivider(startIndent = 72.dp)
                        }
                    }
                }
            }
        }
    }

    if (showClearAllDialog) {
        AlertDialog(
            onDismissRequest = { showClearAllDialog = false },
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = { Text("清空全部拦截统计？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = { Text("清空后无法恢复，但不会影响你的开关设置和白名单。", fontSize = 14.sp) },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        showClearAllDialog = false
                        onClearAll()
                    }
                ) {
                    Text("确认清空", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllDialog = false }) {
                    Text("取消", color = colors.inkSecondary)
                }
            }
        )
    }

    val currentInspect = inspectedStat
    if (currentInspect != null) {
        AppStatDetailSheet(
            stat = currentInspect,
            appName = appResolver.resolveAppName(currentInspect.packageName),
            appResolver = appResolver,
            isWhitelisted = currentInspect.packageName in state.config.whitelistPackages,
            loadRecentEvents = loadRecentEvents,
            onDismiss = { inspectedStat = null },
            onToggleWhitelist = {
                onToggleWhitelist(currentInspect.packageName)
            },
            onClearThisApp = {
                inspectedStat = null
                onClearApp(currentInspect.packageName)
            }
        )
    }
}

@Composable
private fun AppStatRow(
    rank: Int,
    stat: AppBlockStat,
    appName: String,
    appResolver: InstalledAppResolver,
    numberFormat: NumberFormat,
    onClick: () -> Unit
) {
    val colors = LocalQingPingColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = rank.toString(),
            color = if (rank <= 3) colors.inkPrimary else colors.inkTertiary,
            fontSize = 14.sp,
            fontWeight = if (rank <= 3) FontWeight.Bold else FontWeight.Medium,
            style = TextStyle(fontFeatureSettings = "tnum"),
            modifier = Modifier.width(22.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        AppIconBox(
            packageName = stat.packageName,
            appName = appName,
            appResolver = appResolver,
            size = 38.dp
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = appName,
                color = colors.inkPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "开屏 ${stat.splashCount} · 误触 ${stat.mistapCount}",
                color = colors.inkSecondary,
                fontSize = 12.sp,
                style = TextStyle(fontFeatureSettings = "tnum")
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "${numberFormat.format(stat.totalCount)} 次",
            color = colors.inkPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            style = TextStyle(fontFeatureSettings = "tnum")
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppStatDetailSheet(
    stat: AppBlockStat,
    appName: String,
    appResolver: InstalledAppResolver,
    isWhitelisted: Boolean,
    loadRecentEvents: suspend (String) -> List<BlockEvent>,
    onDismiss: () -> Unit,
    onToggleWhitelist: () -> Unit,
    onClearThisApp: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var recentEvents by remember(stat.packageName) { mutableStateOf<List<BlockEvent>>(emptyList()) }
    val timeFormatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA) }

    LaunchedEffect(stat.packageName) {
        recentEvents = loadRecentEvents(stat.packageName)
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
                .padding(bottom = 28.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIconBox(
                    packageName = stat.packageName,
                    appName = appName,
                    appResolver = appResolver,
                    size = 44.dp
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = appName,
                        color = colors.inkPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stat.packageName,
                        color = colors.inkTertiary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.subtleBlock)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleWhitelist()
                        }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isWhitelisted) "移出白名单" else "加入白名单",
                        color = colors.cobalt,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.subtleBlock)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onClearThisApp()
                        }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "清空此应用记录",
                        color = colors.danger,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
            Text(
                text = "最近拦截明细",
                color = colors.inkSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(8.dp))

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
            ) {
                itemsIndexed(recentEvents) { idx, event ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = event.blockType.displayName,
                                color = colors.inkPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = event.ruleLabel,
                                color = colors.inkSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = timeFormatter.format(Date(event.timestampMs)),
                            color = colors.inkTertiary,
                            fontSize = 11.sp,
                            style = TextStyle(fontFeatureSettings = "tnum")
                        )
                    }
                    if (idx < recentEvents.lastIndex) {
                        HairlineDivider(startIndent = 0.dp)
                    }
                }
            }
        }
    }
}
