package com.qingping.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.model.AppBlockStat
import com.qingping.app.model.BlockEvent
import com.qingping.app.model.BlockType
import com.qingping.app.model.RuleSource
import com.qingping.app.model.StatsRange
import com.qingping.app.model.VerificationOutcome
import com.qingping.app.ui.MainUiState
import com.qingping.app.ui.components.AppIconBox
import com.qingping.app.ui.components.HairlineDivider
import com.qingping.app.ui.components.SegmentedSelector
import com.qingping.app.ui.components.UtilitySurfaceCard
import com.qingping.app.ui.components.rememberBottomSheetListNestedScrollConnection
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
    val numberFormat = remember { NumberFormat.getIntegerInstance(Locale.US) }

    var showClearAllDialog by remember { mutableStateOf(false) }
    var inspectedStat by remember { mutableStateOf<AppBlockStat?>(null) }
    var pendingClearApp by remember { mutableStateOf<AppBlockStat?>(null) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp)
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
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
                    Box(
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showClearAllDialog = true
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "清空",
                            color = colors.inkSecondary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        item {
            SegmentedSelector(
                items = StatsRange.entries,
                selected = state.selectedRange,
                labelOf = { it.label },
                onSelect = onSelectRange,
                modifier = Modifier.padding(bottom = 16.dp)
            )
        }

        item {
            Column(modifier = Modifier.padding(top = 2.dp, bottom = 16.dp)) {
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

        if (state.statsReadIssue) {
            item { Text("暂时无法读取本机统计；当前显示的不是最新结果。", color = colors.inkSecondary) }
        }
        if (state.statsWriteIssue) {
            item { Text("最近一条记录未能保存，统计可能不完整。请检查本机可用空间。", color = colors.inkSecondary) }
        }
        if (state.appStats.isEmpty() && !state.statsReadIssue) {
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
            // 使用真实 LazyColumn 虚拟化列表项，同时保持分组卡片视觉圆角与细分割线
            itemsIndexed(
                items = state.appStats,
                key = { _, stat -> stat.packageName }
            ) { index, stat ->
                val isFirst = index == 0
                val isLast = index == state.appStats.lastIndex
                val shape = RoundedCornerShape(
                    topStart = if (isFirst) 14.dp else 0.dp,
                    topEnd = if (isFirst) 14.dp else 0.dp,
                    bottomStart = if (isLast) 14.dp else 0.dp,
                    bottomEnd = if (isLast) 14.dp else 0.dp
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(colors.surface)
                        .border(1.dp, colors.hairline, shape)
                ) {
                    AppStatRow(
                        rank = index + 1,
                        stat = stat,
                        appResolver = appResolver,
                        numberFormat = numberFormat,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            inspectedStat = stat
                        }
                    )
                    if (!isLast) {
                        HairlineDivider(startIndent = 72.dp)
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

    val confirmClearSingle = pendingClearApp
    if (confirmClearSingle != null) {
        AlertDialog(
            onDismissRequest = { pendingClearApp = null },
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = { Text("清空「${confirmClearSingle.appName}」的记录？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = { Text("仅删除该应用的拦截统计，不影响其他应用。", fontSize = 14.sp) },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        val pkg = confirmClearSingle.packageName
                        pendingClearApp = null
                        inspectedStat = null
                        onClearApp(pkg)
                    }
                ) {
                    Text("确认清空", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingClearApp = null }) {
                    Text("取消", color = colors.inkSecondary)
                }
            }
        )
    }

    val currentInspect = state.appStats.firstOrNull { it.packageName == inspectedStat?.packageName }
    if (currentInspect != null) {
        AppStatDetailSheet(
            stat = currentInspect,
            appResolver = appResolver,
            isWhitelisted = currentInspect.packageName in state.config.whitelistPackages,
            loadRecentEvents = loadRecentEvents,
            onDismiss = { inspectedStat = null },
            onToggleWhitelist = { onToggleWhitelist(currentInspect.packageName) },
            onRequestClearThisApp = { pendingClearApp = currentInspect }
        )
    }
}

@Composable
private fun AppStatRow(
    rank: Int,
    stat: AppBlockStat,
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
            appName = stat.appName,
            appResolver = appResolver,
            size = 38.dp
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stat.appName,
                color = colors.inkPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            val detailSummary = if (stat.unconfirmedCount > 0) {
                "开屏 ${stat.splashCount} · 误触 ${stat.mistapCount} · 未生效 ${stat.unconfirmedCount}"
            } else {
                "开屏 ${stat.splashCount} · 误触 ${stat.mistapCount}"
            }
            Text(
                text = detailSummary,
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AppStatDetailSheet(
    stat: AppBlockStat,
    appResolver: InstalledAppResolver,
    isWhitelisted: Boolean,
    loadRecentEvents: suspend (String) -> List<BlockEvent>,
    onDismiss: () -> Unit,
    onToggleWhitelist: () -> Unit,
    onRequestClearThisApp: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    val listNestedScroll = rememberBottomSheetListNestedScrollConnection(listState)
    var recentEvents by remember(stat.packageName) { mutableStateOf<List<BlockEvent>?>(null) }
    var detailReadError by remember(stat.packageName) { mutableStateOf(false) }
    val timeFormatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA) }

    LaunchedEffect(stat.packageName, stat.totalCount, stat.lastBlockedAt) {
        try {
            recentEvents = loadRecentEvents(stat.packageName)
            detailReadError = false
        } catch (_: android.database.SQLException) {
            detailReadError = true
        }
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
                    appName = stat.appName,
                    appResolver = appResolver,
                    size = 44.dp
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stat.appName,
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
                        .heightIn(min = 44.dp)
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
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.subtleBlock)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onRequestClearThisApp()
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
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "主统计仅计入已确认拦截；未生效与疑似误点仅保留在此供排查",
                color = colors.inkTertiary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            val loaded = recentEvents
            when {
                detailReadError -> Text("暂时无法读取本机明细。", color = colors.inkSecondary)
                loaded == null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("正在读取记录…", color = colors.inkSecondary, fontSize = 13.sp)
                    }
                }

                loaded.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("暂无拦截明细", color = colors.inkSecondary, fontSize = 13.sp)
                    }
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        overscrollEffect = null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .heightIn(min = 140.dp, max = 220.dp)
                            .nestedScroll(listNestedScroll)
                    ) {
                        itemsIndexed(loaded, key = { _, e -> e.id }) { idx, event ->
                            val (badgeBg, badgeFg) = when (event.blockType) {
                                BlockType.SPLASH_SKIP -> colors.subtleBlock to colors.inkPrimary
                                BlockType.OCR_SPLASH_SKIP -> colors.cobaltSoft to colors.cobalt
                                BlockType.DIALOG_CANCEL, BlockType.MISTAP_PULLBACK ->
                                    colors.pendingBg to colors.pendingText
                            }
                            val (outcomeBg, outcomeFg) = when (event.verificationOutcome) {
                                VerificationOutcome.CONFIRMED_SKIPPED -> colors.cobaltSoft to colors.cobalt
                                VerificationOutcome.LEGACY, VerificationOutcome.UNVERIFIED ->
                                    colors.subtleBlock to colors.inkSecondary
                                VerificationOutcome.NO_EFFECT -> colors.pendingBg to colors.pendingText
                                VerificationOutcome.SUSPECTED_MISCLICK ->
                                    colors.danger.copy(alpha = 0.14f) to colors.danger
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 9.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(badgeBg)
                                                .padding(horizontal = 7.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = event.blockType.displayName,
                                                color = badgeFg,
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        if (event.ruleSource != RuleSource.BUILTIN) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(colors.cobaltSoft)
                                                    .border(
                                                        0.5.dp,
                                                        colors.cobalt.copy(alpha = 0.30f),
                                                        RoundedCornerShape(6.dp)
                                                    )
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = event.ruleSource.displayName,
                                                    color = colors.cobalt,
                                                    fontSize = 10.5.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                        }
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(outcomeBg)
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = event.verificationOutcome.displayName,
                                                color = outcomeFg,
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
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
                            if (idx < loaded.lastIndex) {
                                HairlineDivider(startIndent = 0.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}
