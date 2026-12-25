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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.engine.rules.CustomOcrRule
import com.qingping.app.engine.rules.CustomOcrRuleOrigin
import com.qingping.app.engine.rules.GovernedAppRule
import com.qingping.app.engine.rules.MergedRuleState
import com.qingping.app.engine.rules.OcrCustomRuleValidator
import com.qingping.app.engine.rules.OcrRegionHint
import com.qingping.app.engine.rules.RuleImportPreview
import com.qingping.app.model.InstalledAppInfo
import com.qingping.app.model.RuleSource
import com.qingping.app.ui.theme.LocalQingPingColors

private enum class GovernanceTab(val label: String) {
    APP_RULES("应用规则"),
    CUSTOM_OCR("OCR 自定义词")
}

private enum class RuleFilter(val label: String) {
    ALL("全部"),
    BUILTIN("内置"),
    EXTERNAL("外部"),
    DISABLED("已禁用"),
    CONFLICT("冲突")
}

private enum class OcrScopeMode(val label: String) {
    GLOBAL("全局生效"),
    SPECIFIC_APP("指定应用")
}

private enum class OcrWordKind(val label: String) {
    SKIP("补充跳过词"),
    AD_EVIDENCE("补充广告证据词")
}

private data class PrefilledWordScope(
    val packageName: String?,
    val appName: String
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleGovernanceSheet(
    ruleState: MergedRuleState,
    installedApps: List<InstalledAppInfo>,
    installedAppsLoaded: Boolean,
    appResolver: InstalledAppResolver,
    excludedSkipPhrases: Collection<String>,
    onLoadInstalledApps: () -> Unit,
    onDismiss: () -> Unit,
    onToggleRule: (ruleKey: String, enabled: Boolean) -> Unit,
    onRequestImportRules: () -> Unit,
    onRequestExportRulePack: () -> Unit,
    onOpenScreenshotTeach: () -> Unit,
    onAddCustomOcrWord: (
        packageName: String?,
        appName: String,
        word: String,
        isSkipWord: Boolean,
        regionHint: OcrRegionHint
    ) -> String?,
    onRemoveCustomOcrWord: (packageName: String?, word: String, isSkipWord: Boolean) -> Unit,
    onDeleteLocalCustomOcrRule: (packageName: String?) -> Unit,
    onClearExternalRules: () -> Unit,
    onResetRuleGovernance: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val appListState = rememberLazyListState()
    val appListNestedScroll = rememberBottomSheetListNestedScrollConnection(appListState)
    val ocrListState = rememberLazyListState()
    val ocrListNestedScroll = rememberBottomSheetListNestedScrollConnection(ocrListState)

    var activeTab by remember { mutableStateOf(GovernanceTab.APP_RULES) }
    var query by remember { mutableStateOf("") }
    var activeFilter by remember { mutableStateOf(RuleFilter.ALL) }
    var showClearExternalDialog by remember { mutableStateOf(false) }
    var showResetDialog by remember { mutableStateOf(false) }

    var showAddWordDialog by remember { mutableStateOf(false) }
    var prefilledScope by remember { mutableStateOf<PrefilledWordScope?>(null) }
    var pendingDeleteRule by remember { mutableStateOf<CustomOcrRule?>(null) }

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

    val combinedOcrRules = remember(ruleState.localCustomOcrRules, ruleState.externalOcrRules) {
        ruleState.localCustomOcrRules + ruleState.externalOcrRules
    }
    val canExportRules = ruleState.externalCount > 0 || combinedOcrRules.isNotEmpty()
    val hasExternalAny = ruleState.externalCount > 0 || ruleState.externalOcrRules.isNotEmpty()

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
                text = "规则管理与自定义词",
                color = colors.inkPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(10.dp))

            SegmentedSelector(
                items = GovernanceTab.entries,
                selected = activeTab,
                labelOf = { it.label },
                onSelect = { activeTab = it }
            )

            Spacer(modifier = Modifier.height(12.dp))

            when (activeTab) {
                GovernanceTab.APP_RULES -> {
                    Text(
                        text = "内置 ${ruleState.builtinCount} · 外部 ${ruleState.externalCount} · 已禁用 ${ruleState.disabledCount} · 冲突 ${ruleState.conflictCount}",
                        color = colors.inkSecondary,
                        fontSize = 12.sp,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )

                    val bundleName = ruleState.externalBundleName?.takeIf { it.isNotBlank() }
                    if (bundleName != null && hasExternalAny) {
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
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (hasExternalAny) colors.subtleBlock else colors.subtleBlock.copy(alpha = 0.55f))
                                .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                                .clickable(enabled = hasExternalAny) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showClearExternalDialog = true
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "清空外部",
                                color = if (hasExternalAny) colors.danger else colors.inkTertiary,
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
                            state = appListState,
                            overscrollEffect = null,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(min = 160.dp, max = 340.dp)
                                .nestedScroll(appListNestedScroll)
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

                GovernanceTab.CUSTOM_OCR -> {
                    Text(
                        text = "补充跳过词和广告证据词（底层已锁死敏感页保护、危险词拦截，且不做纯坐标盲点）",
                        color = colors.inkSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // Action buttons (2 rows × 2 columns for crisp, non-truncated labels)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 38.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(colors.cobalt)
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onOpenScreenshotTeach()
                                }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "选图教清屏",
                                color = colors.cobaltOnAccent,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 38.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(colors.cobaltSoft)
                                .border(1.dp, colors.cobalt.copy(alpha = 0.28f), RoundedCornerShape(9.dp))
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onLoadInstalledApps()
                                    prefilledScope = null
                                    showAddWordDialog = true
                                }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "新增词条",
                                color = colors.cobalt,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 36.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.subtleBlock)
                                .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                                .clickable(enabled = canExportRules) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onRequestExportRulePack()
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "导出规则包",
                                color = if (canExportRules) colors.inkPrimary else colors.inkTertiary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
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
                                    onRequestImportRules()
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "导入规则包",
                                color = colors.inkPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    if (combinedOcrRules.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.canvas)
                                .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
                                .padding(horizontal = 16.dp, vertical = 20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "还没有自定义 OCR 词条",
                                color = colors.inkPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "遇到漏拦开屏时，可选一张截图教清屏认一次，或手动补充跳过词和广告证据词。",
                                color = colors.inkSecondary,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(colors.cobalt)
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onOpenScreenshotTeach()
                                        }
                                        .padding(horizontal = 12.dp, vertical = 7.dp)
                                ) {
                                    Text(
                                        text = "选图教清屏",
                                        color = colors.cobaltOnAccent,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(colors.surface)
                                        .border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onLoadInstalledApps()
                                            prefilledScope = null
                                            showAddWordDialog = true
                                        }
                                        .padding(horizontal = 12.dp, vertical = 7.dp)
                                ) {
                                    Text(
                                        text = "新增词条",
                                        color = colors.inkPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            state = ocrListState,
                            overscrollEffect = null,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(min = 160.dp, max = 380.dp)
                                .nestedScroll(ocrListNestedScroll)
                        ) {
                            itemsIndexed(
                                combinedOcrRules,
                                key = { _, rule -> "${rule.origin.name}:${rule.scopeKey}" }
                            ) { _, rule ->
                                CustomOcrRuleCard(
                                    rule = rule,
                                    appResolver = appResolver,
                                    onRemoveWord = { word, isSkip ->
                                        onRemoveCustomOcrWord(rule.packageName, word, isSkip)
                                    },
                                    onQuickAddWord = {
                                        onLoadInstalledApps()
                                        val resolvedName = if (rule.isGlobal) {
                                            ""
                                        } else {
                                            val pkg = rule.packageName.orEmpty()
                                            rule.appName.ifBlank { appResolver.resolveAppName(pkg) }
                                        }
                                        prefilledScope = PrefilledWordScope(
                                            packageName = rule.packageName,
                                            appName = resolvedName
                                        )
                                        showAddWordDialog = true
                                    },
                                    onRequestDeleteRule = {
                                        pendingDeleteRule = rule
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddWordDialog) {
        AddCustomOcrWordDialog(
            installedApps = installedApps,
            installedAppsLoaded = installedAppsLoaded,
            appResolver = appResolver,
            excludedSkipPhrases = excludedSkipPhrases,
            prefilledScope = prefilledScope,
            onLoadInstalledApps = onLoadInstalledApps,
            onDismiss = { showAddWordDialog = false },
            onSave = { pkg, appName, word, isSkipWord, regionHint ->
                val err = onAddCustomOcrWord(pkg, appName, word, isSkipWord, regionHint)
                if (err == null) {
                    showAddWordDialog = false
                }
                err
            }
        )
    }

    val deleteTarget = pendingDeleteRule
    if (deleteTarget != null) {
        val targetLabel = if (deleteTarget.isGlobal) {
            "全局自定义 OCR 词条"
        } else {
            val pkg = deleteTarget.packageName.orEmpty()
            "「${deleteTarget.appName.ifBlank { appResolver.resolveAppName(pkg) }}」的自定义 OCR 词条"
        }
        AlertDialog(
            onDismissRequest = { pendingDeleteRule = null },
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = { Text("删除该自定义词条？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "将移除$targetLabel，不影响内置识别能力。",
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        pendingDeleteRule = null
                        onDeleteLocalCustomOcrRule(deleteTarget.packageName)
                    }
                ) {
                    Text("确认删除", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteRule = null }) {
                    Text("取消", color = colors.inkSecondary)
                }
            }
        )
    }

    if (showClearExternalDialog) {
        val externalDesc = buildString {
            append("将移除已导入的 ")
            if (ruleState.externalCount > 0 && ruleState.externalOcrRules.isNotEmpty()) {
                append("${ruleState.externalCount} 条外部应用规则与 ${ruleState.externalOcrRules.size} 条外部 OCR 规则")
            } else if (ruleState.externalOcrRules.isNotEmpty()) {
                append("${ruleState.externalOcrRules.size} 条外部 OCR 规则")
            } else {
                append("${ruleState.externalCount} 条外部规则")
            }
            append("，恢复使用内置规则（本地自定义 OCR 词不受影响）。")
        }
        AlertDialog(
            onDismissRequest = { showClearExternalDialog = false },
            containerColor = colors.surface,
            titleContentColor = colors.inkPrimary,
            textContentColor = colors.inkSecondary,
            title = { Text("清空外部规则？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = externalDesc,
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
private fun CustomOcrRuleCard(
    rule: CustomOcrRule,
    appResolver: InstalledAppResolver,
    onRemoveWord: (word: String, isSkipWord: Boolean) -> Unit,
    onQuickAddWord: () -> Unit,
    onRequestDeleteRule: () -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    val isLocal = rule.origin == CustomOcrRuleOrigin.LOCAL

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.canvas)
            .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Scope header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (rule.isGlobal) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RuleBadge(
                            label = "全局生效",
                            background = colors.cobaltSoft,
                            foreground = colors.cobalt
                        )
                        RuleBadge(
                            label = if (isLocal) "本地" else "外部导入",
                            background = if (isLocal) colors.subtleBlock else colors.pendingBg,
                            foreground = if (isLocal) colors.inkSecondary else colors.pendingText
                        )
                    }
                    Text(
                        text = "适用于所有非受保护应用",
                        color = colors.inkTertiary,
                        fontSize = 11.sp
                    )
                }
            } else {
                val pkg = rule.packageName.orEmpty()
                val displayName = rule.appName.ifBlank { appResolver.resolveAppName(pkg) }
                AppIconBox(
                    packageName = pkg,
                    appName = displayName,
                    appResolver = appResolver,
                    size = 32.dp
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = displayName,
                            color = colors.inkPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        RuleBadge(
                            label = if (isLocal) "本地" else "外部导入",
                            background = if (isLocal) colors.cobaltSoft else colors.pendingBg,
                            foreground = if (isLocal) colors.cobalt else colors.pendingText
                        )
                    }
                    Text(
                        text = pkg,
                        color = colors.inkTertiary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (isLocal) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "删除",
                    color = colors.danger,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onRequestDeleteRule()
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                )
            }
        }

        if (rule.skipKeywords.isNotEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                RuleBadge(
                    label = "区域：${rule.regionHint.displayLabel}",
                    background = colors.subtleBlock,
                    foreground = colors.inkSecondary
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = "跳过词",
                    color = colors.inkSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    rule.skipKeywords.forEach { word ->
                        WordChip(
                            word = word,
                            removable = isLocal,
                            background = colors.cobaltSoft,
                            borderColor = colors.cobalt.copy(alpha = 0.30f),
                            foreground = colors.cobalt,
                            onRemove = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onRemoveWord(word, true)
                            }
                        )
                    }
                }
            }
        }

        if (rule.adEvidenceKeywords.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = "广告证据词",
                    color = colors.inkSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    rule.adEvidenceKeywords.forEach { word ->
                        WordChip(
                            word = word,
                            removable = isLocal,
                            background = colors.pendingBg,
                            borderColor = colors.pendingText.copy(alpha = 0.30f),
                            foreground = colors.pendingText,
                            onRemove = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onRemoveWord(word, false)
                            }
                        )
                    }
                }
            }
        }

        if (isLocal) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(colors.surface)
                        .border(1.dp, colors.hairline, RoundedCornerShape(7.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onQuickAddWord()
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = "+ 添加词",
                        color = colors.cobalt,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun WordChip(
    word: String,
    removable: Boolean,
    background: Color,
    borderColor: Color,
    foreground: Color,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(background)
            .border(1.dp, borderColor, RoundedCornerShape(7.dp))
            .then(if (removable) Modifier.clickable(onClick = onRemove) else Modifier)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = word,
            color = foreground,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
        if (removable) {
            Text(
                text = "×",
                color = foreground,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddCustomOcrWordDialog(
    installedApps: List<InstalledAppInfo>,
    installedAppsLoaded: Boolean,
    appResolver: InstalledAppResolver,
    excludedSkipPhrases: Collection<String>,
    prefilledScope: PrefilledWordScope?,
    onLoadInstalledApps: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (
        packageName: String?,
        appName: String,
        word: String,
        isSkipWord: Boolean,
        regionHint: OcrRegionHint
    ) -> String?
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current

    LaunchedEffect(Unit) {
        onLoadInstalledApps()
    }

    var scopeMode by remember(prefilledScope) {
        mutableStateOf(
            if (prefilledScope != null && !prefilledScope.packageName.isNullOrBlank()) {
                OcrScopeMode.SPECIFIC_APP
            } else {
                OcrScopeMode.GLOBAL
            }
        )
    }
    var selectedPkg by remember(prefilledScope) { mutableStateOf(prefilledScope?.packageName) }
    var selectedAppName by remember(prefilledScope) { mutableStateOf(prefilledScope?.appName.orEmpty()) }
    var showAppPicker by remember { mutableStateOf(false) }
    var appError by remember { mutableStateOf<String?>(null) }

    var wordKind by remember { mutableStateOf(OcrWordKind.SKIP) }
    var wordInput by remember { mutableStateOf("") }
    var regionHint by remember { mutableStateOf(OcrRegionHint.ANY_TOP) }
    var submitError by remember { mutableStateOf<String?>(null) }

    val wordValidation = remember(wordInput, wordKind, excludedSkipPhrases) {
        if (wordInput.isBlank()) {
            null
        } else if (wordKind == OcrWordKind.SKIP) {
            OcrCustomRuleValidator.validateSkipKeyword(wordInput, excludedSkipPhrases)
        } else {
            OcrCustomRuleValidator.validateAdEvidenceKeyword(wordInput)
        }
    }

    val scopeValid = scopeMode == OcrScopeMode.GLOBAL ||
        (!selectedPkg.isNullOrBlank() && OcrCustomRuleValidator.validatePackageName(selectedPkg).valid)
    val canSubmit = scopeValid && wordValidation?.valid == true

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        titleContentColor = colors.inkPrimary,
        textContentColor = colors.inkSecondary,
        title = {
            Text(
                text = "新增 OCR 自定义词",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Scope selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "生效范围",
                        color = colors.inkSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    SegmentedSelector(
                        items = OcrScopeMode.entries,
                        selected = scopeMode,
                        labelOf = { it.label },
                        onSelect = { next ->
                            scopeMode = next
                            appError = null
                            submitError = null
                            if (next == OcrScopeMode.GLOBAL) {
                                showAppPicker = false
                            }
                        }
                    )
                    if (scopeMode == OcrScopeMode.SPECIFIC_APP) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(colors.canvas)
                                .border(1.dp, colors.hairline, RoundedCornerShape(9.dp))
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showAppPicker = !showAppPicker
                                }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val pkg = selectedPkg
                            if (!pkg.isNullOrBlank()) {
                                val label = selectedAppName.ifBlank { appResolver.resolveAppName(pkg) }
                                AppIconBox(
                                    packageName = pkg,
                                    appName = label,
                                    appResolver = appResolver,
                                    size = 28.dp
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = label,
                                        color = colors.inkPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = pkg,
                                        color = colors.inkTertiary,
                                        fontSize = 10.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    text = if (showAppPicker) "收起" else "更换",
                                    color = colors.cobalt,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            } else {
                                Text(
                                    text = "选择目标应用",
                                    color = colors.inkPrimary,
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = if (showAppPicker) "收起" else "选择 ›",
                                    color = colors.cobalt,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }

                        if (appError != null) {
                            InlineDangerBanner(message = appError!!)
                        }

                        if (showAppPicker) {
                            InlineSearchableAppPicker(
                                installedApps = installedApps,
                                installedAppsLoaded = installedAppsLoaded,
                                appResolver = appResolver,
                                selectedPackageName = selectedPkg,
                                onSelectApp = { app ->
                                    val check = OcrCustomRuleValidator.validatePackageName(app.packageName)
                                    if (!check.valid) {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        appError = check.errorReason
                                            ?: "受保护的应用禁止配置自定义规则"
                                    } else {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        appError = null
                                        selectedPkg = app.packageName
                                        selectedAppName = app.appName
                                        showAppPicker = false
                                    }
                                }
                            )
                        }
                    }
                }

                // Word type selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "词条类型",
                        color = colors.inkSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    SegmentedSelector(
                        items = OcrWordKind.entries,
                        selected = wordKind,
                        labelOf = { it.label },
                        onSelect = {
                            wordKind = it
                            submitError = null
                        }
                    )
                }

                // Word input with live guardrail feedback
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = wordInput,
                        onValueChange = {
                            wordInput = it
                            submitError = null
                        },
                        placeholder = {
                            Text(
                                text = if (wordKind == OcrWordKind.SKIP) {
                                    "如：直接进入、跳过开屏（2-12字）"
                                } else {
                                    "如：品牌推荐、特惠专享（2-16字）"
                                },
                                color = colors.inkTertiary,
                                fontSize = 13.sp
                            )
                        },
                        singleLine = true,
                        isError = wordValidation != null && !wordValidation.valid,
                        shape = RoundedCornerShape(9.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.cobalt,
                            unfocusedBorderColor = colors.hairline,
                            errorBorderColor = colors.danger,
                            focusedContainerColor = colors.canvas,
                            unfocusedContainerColor = colors.canvas
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    val liveError = wordValidation?.takeIf { !it.valid }?.errorReason ?: submitError
                    if (liveError != null) {
                        InlineDangerBanner(message = liveError)
                    }
                }

                // Optional region chip when skip word
                if (wordKind == OcrWordKind.SKIP) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "出现区域（限制命中位置，防止误点正文）",
                            color = colors.inkSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OcrRegionHint.entries.forEach { hint ->
                                val selected = hint == regionHint
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(if (selected) colors.cobaltSoft else colors.subtleBlock)
                                        .border(
                                            1.dp,
                                            if (selected) colors.cobalt else colors.hairline,
                                            RoundedCornerShape(7.dp)
                                        )
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            regionHint = hint
                                        }
                                        .padding(horizontal = 9.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        text = hint.displayLabel,
                                        color = if (selected) colors.cobalt else colors.inkSecondary,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSubmit,
                onClick = {
                    val normalized = wordValidation?.normalized ?: return@TextButton
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val targetPkg = if (scopeMode == OcrScopeMode.GLOBAL) null else selectedPkg
                    val targetAppName = if (scopeMode == OcrScopeMode.GLOBAL) "" else selectedAppName
                    val err = onSave(
                        targetPkg,
                        targetAppName,
                        normalized,
                        wordKind == OcrWordKind.SKIP,
                        regionHint
                    )
                    if (err != null) {
                        submitError = err
                    }
                }
            ) {
                Text(
                    text = "保存",
                    color = if (canSubmit) colors.cobalt else colors.inkTertiary,
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = colors.inkSecondary)
            }
        }
    )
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
    background: Color,
    foreground: Color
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

    val canConfirm = preview.candidateBundle != null && preview.totalAcceptedCount > 0
    val acceptedSummary = when {
        preview.acceptedCount > 0 && preview.acceptedOcrCount > 0 ->
            "通过 ${preview.acceptedCount} 条页面规则、${preview.acceptedOcrCount} 条 OCR 规则"
        preview.acceptedOcrCount > 0 ->
            "通过 ${preview.acceptedOcrCount} 条 OCR 规则"
        preview.acceptedCount > 0 ->
            "通过 ${preview.acceptedCount} 条页面规则"
        else ->
            "可导入 0 条规则"
    }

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
                        text = acceptedSummary,
                        color = if (preview.totalAcceptedCount > 0) colors.cobalt else colors.inkSecondary,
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
