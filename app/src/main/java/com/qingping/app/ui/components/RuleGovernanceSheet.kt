package com.qingping.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.engine.rules.GovernedAppRule
import com.qingping.app.engine.rules.MergedRuleState
import com.qingping.app.engine.rules.RuleImportPreview
import com.qingping.app.model.RuleSource
import com.qingping.app.ui.theme.LocalQingPingColors

private enum class RuleFilter(val label: String) {
    ALL("全部"),
    BUILTIN("内置"),
    EXTERNAL("外部"),
    DISABLED("已禁用"),
    CONFLICT("冲突")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleGovernanceSheet(
    ruleState: MergedRuleState,
    appResolver: InstalledAppResolver,
    onDismiss: () -> Unit,
    onToggleRule: (ruleKey: String, enabled: Boolean) -> Unit,
    onRequestImportRules: () -> Unit,
    onClearExternalRules: () -> Unit,
    onResetRuleGovernance: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    val listNestedScroll = rememberBottomSheetListNestedScrollConnection(listState)

    var query by remember { mutableStateOf("") }
    var activeFilter by remember { mutableStateOf(RuleFilter.ALL) }
    var showClearExternalDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }

    val filteredRules = remember(ruleState.governedRules, query, activeFilter) {
        val q = query.trim()
        ruleState.governedRules.filter { rule ->
            val matchesFilter = when (activeFilter) {
                RuleFilter.ALL -> true
                RuleFilter.BUILTIN -> rule.source == RuleSource.BUILTIN
                RuleFilter.EXTERNAL -> rule.source == RuleSource.EXTERNAL
                RuleFilter.DISABLED -> !rule.enabled
                RuleFilter.CONFLICT -> rule.conflictsWithBuiltin || rule.overriddenByExternal
            }
            val matchesQuery = q.isEmpty() ||
                rule.appName.contains(q, ignoreCase = true) ||
                rule.packageName.contains(q, ignoreCase = true)
            matchesFilter && matchesQuery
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
                .padding(bottom = 24.dp)
        ) {
            Text(
                text = "规则治理与外部导入",
                color = colors.inkPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "内置 ${ruleState.builtinCount} · 外部 ${ruleState.externalCount} · 已禁用 ${ruleState.disabledCount} · 冲突 ${ruleState.conflictCount}",
                color = colors.inkSecondary,
                fontSize = 12.sp,
                style = TextStyle(fontFeatureSettings = "tnum")
            )

            val bundleName = ruleState.externalBundleName?.takeIf { it.isNotBlank() }
            if (bundleName != null && ruleState.externalCount > 0) {
                val versionSuffix = ruleState.externalBundleVersion
                    ?.takeIf { it.isNotBlank() }
                    ?.let { " · v$it" }
                    .orEmpty()
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(colors.cobaltSoft)
                        .border(1.dp, colors.cobalt.copy(alpha = 0.25f), RoundedCornerShape(7.dp))
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "当前外部规则包：$bundleName$versionSuffix",
                        color = colors.cobalt,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 顶部操作栏：主按钮导入 + 次级清空外部/恢复默认
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(colors.cobalt)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onRequestImportRules()
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "导入本地规则（JSON）",
                    color = colors.cobaltOnAccent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val canClearExternal = ruleState.externalCount > 0
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (canClearExternal) colors.subtleBlock else colors.subtleBlock.copy(alpha = 0.55f))
                        .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                        .clickable(enabled = canClearExternal) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showClearExternalDialog = true
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "清空外部",
                        color = if (canClearExternal) colors.danger else colors.inkTertiary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.subtleBlock)
                        .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showResetDialog = true
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "恢复默认",
                        color = colors.inkPrimary,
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

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                RuleFilter.entries.forEach { filter ->
                    val selected = filter == activeFilter
                    val count = when (filter) {
                        RuleFilter.ALL -> ruleState.governedRules.size
                        RuleFilter.BUILTIN -> ruleState.builtinCount
                        RuleFilter.EXTERNAL -> ruleState.externalCount
                        RuleFilter.DISABLED -> ruleState.disabledCount
                        RuleFilter.CONFLICT -> ruleState.conflictCount
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(min = 32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) colors.cobaltSoft else colors.subtleBlock)
                            .border(
                                1.dp,
                                if (selected) colors.cobalt else colors.hairline,
                                RoundedCornerShape(8.dp)
                            )
                            .clickable {
                                if (!selected) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    activeFilter = filter
                                }
                            }
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${filter.label} $count",
                            color = if (selected) colors.cobalt else colors.inkSecondary,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            style = TextStyle(fontFeatureSettings = "tnum")
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (filteredRules.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "未找到匹配的规则",
                        color = colors.inkSecondary,
                        fontSize = 13.sp
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    overscrollEffect = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 160.dp, max = 340.dp)
                        .nestedScroll(listNestedScroll)
                ) {
                    itemsIndexed(filteredRules, key = { _, rule -> rule.ruleKey }) { idx, rule ->
                        GovernedRuleRow(
                            rule = rule,
                            appResolver = appResolver,
                            onToggle = { checked -> onToggleRule(rule.ruleKey, checked) }
                        )
                        if (idx < filteredRules.lastIndex) {
                            HairlineDivider(startIndent = 46.dp)
                        }
                    }
                }
            }
        }
    }

    if (showClearExternalDialog) {
        AlertDialog(
            onDismissRequest = { showClearExternalDialog = false },
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = { Text("清空外部规则？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "将移除已导入的 ${ruleState.externalCount} 条外部规则，恢复使用内置规则。",
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        showClearExternalDialog = false
                        onClearExternalRules()
                    }
                ) {
                    Text("确认清空", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearExternalDialog = false }) {
                    Text("取消", color = colors.inkSecondary)
                }
            }
        )
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = { Text("恢复默认规则配置？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "将清空所有外部规则，并重新启用全部内置开屏规则。",
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        showResetDialog = false
                        onResetRuleGovernance()
                    }
                ) {
                    Text("确认恢复", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text("取消", color = colors.inkSecondary)
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GovernedRuleRow(
    rule: GovernedAppRule,
    appResolver: InstalledAppResolver,
    onToggle: (Boolean) -> Unit
) {
    val colors = LocalQingPingColors.current
    val dimmed = !rule.enabled || rule.overriddenByExternal

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle(!rule.enabled) }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIconBox(
            packageName = rule.packageName,
            appName = rule.appName,
            appResolver = appResolver,
            size = 34.dp
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = rule.appName,
                color = if (dimmed) colors.inkSecondary else colors.inkPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = rule.packageName,
                color = colors.inkTertiary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(4.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val isExternal = rule.source == RuleSource.EXTERNAL
                RuleBadge(
                    label = rule.source.displayName,
                    background = if (isExternal) colors.cobaltSoft else colors.subtleBlock,
                    foreground = if (isExternal) colors.cobalt else colors.inkSecondary
                )
                if (rule.conflictsWithBuiltin) {
                    RuleBadge(
                        label = if (rule.enabled) "覆盖内置" else "已停用 · 内置生效",
                        background = if (rule.enabled) colors.pendingBg else colors.subtleBlock,
                        foreground = if (rule.enabled) colors.pendingText else colors.inkSecondary
                    )
                } else if (rule.overriddenByExternal) {
                    RuleBadge(
                        label = "已被外部覆盖",
                        background = colors.pendingBg,
                        foreground = colors.pendingText
                    )
                }
            }
            Spacer(modifier = Modifier.height(3.dp))
            val scopeSummary = rule.scopedSplash?.let { s ->
                buildList {
                    s.versionName?.let { add("限定版本 $it") }
                    s.activityName?.let { add("限定页面") }
                    s.evidenceViewId?.let { add("限定证据") }
                }.takeIf { it.isNotEmpty() }?.joinToString(" · ")
            }
            Text(
                text = buildString {
                    append("控件 ${rule.viewIds.size} · 关键词 ${rule.keywords.size}")
                    if (scopeSummary != null) {
                        append(" · ")
                        append(scopeSummary)
                    }
                },
                color = colors.inkSecondary,
                fontSize = 11.sp,
                style = TextStyle(fontFeatureSettings = "tnum")
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        CobaltSwitch(
            checked = rule.enabled,
            onCheckedChange = onToggle
        )
    }
}

@Composable
private fun RuleBadge(
    label: String,
    background: androidx.compose.ui.graphics.Color,
    foreground: androidx.compose.ui.graphics.Color
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(background)
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            color = foreground,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
fun RuleImportPreviewDialog(
    preview: RuleImportPreview,
    onDismiss: () -> Unit,
    onConfirmImport: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    var showRejectedDetails by remember(preview) { mutableStateOf(true) }

    val fatalError = preview.fatalError
    if (fatalError != null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = {
                Text(
                    text = "无法导入规则文件",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.danger.copy(alpha = 0.10f))
                            .border(1.dp, colors.danger.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = fatalError,
                            color = colors.danger,
                            fontSize = 13.sp,
                            lineHeight = 18.sp
                        )
                    }
                    Text(
                        text = "仅支持清屏原生 JSON 规则包格式，且不会修改任何内置防误触与支付保护策略。",
                        color = colors.inkSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = "知道了",
                        color = colors.cobalt,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        )
        return
    }

    val canConfirm = preview.candidateBundle != null && preview.acceptedCount > 0

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        titleContentColor = colors.inkPrimary,
        textContentColor = colors.inkSecondary,
        title = {
            Text(
                text = "外部规则导入预览",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.subtleBlock)
                        .border(1.dp, colors.hairline, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = preview.bundleName.ifBlank { "外部规则包" },
                        color = colors.inkPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (preview.bundleVersion.isNotBlank()) {
                        Text(
                            text = "版本：${preview.bundleVersion}",
                            color = colors.inkSecondary,
                            fontSize = 12.sp
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = "可导入 ${preview.acceptedCount} 条规则",
                        color = if (preview.acceptedCount > 0) colors.cobalt else colors.inkSecondary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )

                    if (preview.candidateBundle == null && preview.rejectedEntries.isNotEmpty()) {
                        Text(
                            text = "没有通过安全校验的规则条目，本次不会导入。",
                            color = colors.pendingText,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }

                    if (preview.rejectedEntries.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showRejectedDetails = !showRejectedDetails },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "已拦截/跳过 ${preview.rejectedEntries.size} 条",
                                color = colors.pendingText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                style = TextStyle(fontFeatureSettings = "tnum")
                            )
                            Text(
                                text = if (showRejectedDetails) "收起" else "查看原因",
                                color = colors.cobalt,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        if (showRejectedDetails) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.canvas)
                                    .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                preview.rejectedEntries.take(5).forEach { entry ->
                                    val prefix = entry.packageName.takeIf { it.isNotBlank() }
                                        ?.let { "$it：" }
                                        .orEmpty()
                                    Text(
                                        text = "• $prefix${entry.reason}",
                                        color = colors.inkSecondary,
                                        fontSize = 11.5.sp,
                                        lineHeight = 16.sp
                                    )
                                }
                                if (preview.rejectedEntries.size > 5) {
                                    Text(
                                        text = "其余 ${preview.rejectedEntries.size - 5} 条已省略",
                                        color = colors.inkTertiary,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            text = "已拦截/跳过 0 条",
                            color = colors.inkSecondary,
                            fontSize = 12.5.sp,
                            style = TextStyle(fontFeatureSettings = "tnum")
                        )
                    }

                    Text(
                        text = "覆盖内置规则 ${preview.conflictingPackages.size} 条",
                        color = if (preview.conflictingPackages.isNotEmpty()) colors.pendingText else colors.inkSecondary,
                        fontSize = 13.sp,
                        fontWeight = if (preview.conflictingPackages.isNotEmpty()) FontWeight.Medium else FontWeight.Normal,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                    if (preview.conflictingPackages.isNotEmpty()) {
                        val sample = preview.conflictingPackages.take(4).joinToString("、")
                        val suffix = if (preview.conflictingPackages.size > 4) " 等" else ""
                        Text(
                            text = "涉及包名：$sample$suffix",
                            color = colors.inkSecondary,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(colors.cobaltSoft)
                        .border(1.dp, colors.cobalt.copy(alpha = 0.25f), RoundedCornerShape(9.dp))
                        .padding(horizontal = 11.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = "内置防误触与支付保护不可被外部规则覆盖",
                        color = colors.cobalt,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 17.sp
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canConfirm,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onConfirmImport()
                }
            ) {
                Text(
                    text = "确认导入",
                    color = if (canConfirm) colors.cobalt else colors.inkTertiary,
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
