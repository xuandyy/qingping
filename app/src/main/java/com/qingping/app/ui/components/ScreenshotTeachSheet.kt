package com.qingping.app.ui.components

import android.content.ActivityNotFoundException
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.engine.ocr.OcrDiagnosis
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import com.qingping.app.engine.rules.CustomOcrRule
import com.qingping.app.engine.rules.CustomOcrRuleOrigin
import com.qingping.app.engine.rules.OcrCustomRuleValidator
import com.qingping.app.engine.rules.OcrRegionHint
import com.qingping.app.model.InstalledAppInfo
import com.qingping.app.ocr.ScreenshotTeachAnalysis
import com.qingping.app.ocr.ScreenshotTeachAnalyzer
import com.qingping.app.ui.theme.LocalQingPingColors
import com.qingping.app.engine.rules.mergeOcrRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

private enum class TeachTapMode(val label: String) {
    SKIP("1. 点选跳过按钮"),
    AD_EVIDENCE("2. 点选广告词（可选）")
}

private val SkipAccentColor = Color(0xFF2563EB)
private val EvidenceAccentColor = Color(0xFFD97706)
private val NormalBlockBorderColor = Color(0xFF94A3B8)
private val CrosshairAccentColor = Color(0xFF10B981)
private val SuccessBgLight = Color(0xFFECFDF5)
private val SuccessTextLight = Color(0xFF047857)
private val SuccessBgDark = Color(0xFF052E16)
private val SuccessTextDark = Color(0xFF4ADE80)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ScreenshotTeachSheet(
    installedApps: List<InstalledAppInfo>,
    installedAppsLoaded: Boolean,
    appResolver: InstalledAppResolver,
    existingCustomOcrRules: List<CustomOcrRule>,
    localRules: List<CustomOcrRule>,
    excludedSkipPhrases: Collection<String>,
    initialPackageName: String? = null,
    onLoadInstalledApps: () -> Unit,
    onDismiss: () -> Unit,
    onSaveRule: (
        packageName: String,
        appName: String,
        skipKeywords: List<String>,
        adEvidenceKeywords: List<String>,
        regionHint: OcrRegionHint
    ) -> String?
) {
    val colors = LocalQingPingColors.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    LaunchedEffect(Unit) {
        onLoadInstalledApps()
    }

    var dryRunJob by remember { mutableStateOf<Job?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    var selectedApp by remember { mutableStateOf<InstalledAppInfo?>(null) }
    var showAppPicker by remember { mutableStateOf(false) }
    var appValidationError by remember { mutableStateOf<String?>(null) }

    var screenshotBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val imageBitmap = remember(screenshotBitmap) { screenshotBitmap?.asImageBitmap() }
    var isAnalyzing by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }

    var analysis by remember { mutableStateOf<ScreenshotTeachAnalysis?>(null) }
    var tapMode by remember { mutableStateOf(TeachTapMode.SKIP) }

    var selectedSkipBlockId by remember { mutableStateOf<Int?>(null) }
    var selectedSkipKeyword by remember { mutableStateOf<String?>(null) }
    var inferredRegionHint by remember { mutableStateOf(OcrRegionHint.ANY_TOP) }
    val selectedEvidenceByBlockId = remember { mutableStateMapOf<Int, String>() }

    var pendingEvidence by remember(screenshotBitmap, selectedApp?.packageName) {
        mutableStateOf<OcrTextBlock?>(null)
    }
    val decisionEngine = remember { OcrSkipDecisionEngine() }

    var wordGuardrailError by remember { mutableStateOf<String?>(null) }
    var dryRunDiagnosis by remember { mutableStateOf<OcrDiagnosis?>(null) }
    var isDryRunning by remember { mutableStateOf(false) }

    LaunchedEffect(installedApps, initialPackageName) {
        if (selectedApp == null && !initialPackageName.isNullOrBlank()) {
            val found = installedApps.firstOrNull { it.packageName == initialPackageName }
            if (found != null && OcrCustomRuleValidator.validatePackageName(found.packageName).valid) {
                selectedApp = found
            }
        }
    }

    fun invalidateTrial() {
        dryRunJob?.cancel()
        dryRunJob = null
        isDryRunning = false
        dryRunDiagnosis = null
    }

    fun closeSheet() {
        activeJob?.cancel()
        invalidateTrial()
        // The renderer and the recognizer can still own the bitmap after the sheet is removed.
        screenshotBitmap = null
        onDismiss()
    }

    fun clearSelectionsAndDryRun() {
        selectedSkipBlockId = null
        selectedSkipKeyword = null
        inferredRegionHint = OcrRegionHint.ANY_TOP
        selectedEvidenceByBlockId.clear()
        wordGuardrailError = null
        invalidateTrial()
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        activeJob?.cancel()
        loadError = null
        wordGuardrailError = null
        isAnalyzing = true
        screenshotBitmap = null
        clearSelectionsAndDryRun()
        analysis = null

        activeJob = scope.launch {
            val decoded = ScreenshotTeachAnalyzer.decodeScreenshotInMemory(context, uri)
            ensureActive()
            if (decoded == null) {
                isAnalyzing = false
                loadError = "无法读取所选截图，请重新选择一张清晰的全屏截图"
            } else {
                screenshotBitmap = decoded
            }
        }
    }

    // One owner for recognition/diagnosis. Changing image, app or rules cancels the old result.
    LaunchedEffect(screenshotBitmap, selectedApp?.packageName, existingCustomOcrRules) {
        invalidateTrial()
        val bmp = screenshotBitmap ?: return@LaunchedEffect
        val pkg = selectedApp?.packageName.orEmpty()
        val previous = analysis
        isAnalyzing = true
        analysis = null
        try {
            val next = if (previous == null) {
                ScreenshotTeachAnalyzer.recognizeAndDiagnose(bmp, pkg, existingCustomOcrRules)
            } else {
                previous.copy(initialDiagnosis = ScreenshotTeachAnalyzer.dryRunWithCandidateRule(
                    bmp, previous.textBlocks, pkg, existingCustomOcrRules, null
                ))
            }
            ensureActive()
            if (screenshotBitmap === bmp && selectedApp?.packageName.orEmpty() == pkg) analysis = next
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadError = "本地文字识别未完成，请换一张截图重试"
        }
        if (screenshotBitmap === bmp && selectedApp?.packageName.orEmpty() == pkg) isAnalyzing = false
    }

    fun launchScreenshotPicker() {
        try {
            imagePickerLauncher.launch("image/*")
        } catch (_: ActivityNotFoundException) {
            loadError = "当前系统未找到可用的相册或图片选择器"
        }
    }

    fun selectEvidence(block: OcrTextBlock, phrase: String) {
        invalidateTrial()
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        selectedEvidenceByBlockId[block.id] = phrase
        pendingEvidence = null
    }

    fun handleSelectBlock(block: OcrTextBlock, pickPhrase: Boolean) {
        val currentAnalysis = analysis ?: return
        wordGuardrailError = null
        when (tapMode) {
            TeachTapMode.SKIP -> {
                if (decisionEngine.hasUnseparatedSkip(block)) {
                    wordGuardrailError = "没能单独识别跳过按钮，无法确定点击位置。请点选独立的按钮文字或换张截图。"
                    return
                }
                if (block.id in currentAnalysis.initialDiagnosis.matchedAdEvidenceBlockIds &&
                    block.id !in currentAnalysis.initialDiagnosis.candidateBlockIds
                ) {
                    wordGuardrailError = "这是广告文案。请点选独立的跳过按钮，或切换到「点选广告词」。"
                    return
                }
                if (selectedSkipBlockId == block.id) {
                    invalidateTrial()
                    selectedSkipBlockId = null
                    selectedSkipKeyword = null
                    inferredRegionHint = OcrRegionHint.ANY_TOP
                    return
                }
                val cleaned = ScreenshotTeachAnalyzer.extractCleanSkipKeyword(block.text)
                val cleanedResult = OcrCustomRuleValidator.validateSkipKeyword(cleaned, excludedSkipPhrases)
                val finalResult = if (cleanedResult.valid) {
                    cleanedResult
                } else {
                    val rawResult = OcrCustomRuleValidator.validateSkipKeyword(block.text, excludedSkipPhrases)
                    if (rawResult.valid) rawResult else cleanedResult
                }

                if (!finalResult.valid) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    wordGuardrailError = finalResult.errorReason ?: "该词条属于受限词，不可作为跳过词"
                    return
                }
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                invalidateTrial()
                selectedEvidenceByBlockId.remove(block.id)
                selectedSkipBlockId = block.id
                selectedSkipKeyword = finalResult.normalized
                inferredRegionHint = OcrRegionHint.inferFromBounds(
                    bounds = block.bounds,
                    screenWidth = currentAnalysis.imageWidth,
                    screenHeight = currentAnalysis.imageHeight
                )
            }

            TeachTapMode.AD_EVIDENCE -> {
                if (block.id == selectedSkipBlockId || block.id in currentAnalysis.initialDiagnosis.candidateBlockIds) {
                    wordGuardrailError = "按钮不能为自己提供广告证据，请点选其他文案。"
                    return
                }
                if (pickPhrase || block.text.length > OcrCustomRuleValidator.MAX_EVIDENCE_KEYWORD_LENGTH) {
                    pendingEvidence = block
                    return
                }
                if (selectedEvidenceByBlockId.remove(block.id) != null) {
                    invalidateTrial()
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    return
                }
                val validation = OcrCustomRuleValidator.validateAdEvidenceKeyword(block.text)
                if (validation.valid) selectEvidence(block, validation.normalized)
                else wordGuardrailError = validation.errorReason
            }
        }
    }

    pendingEvidence?.let { block ->
        EvidencePhraseDialog(
            text = block.text,
            onDismiss = { pendingEvidence = null },
            onConfirm = { selectEvidence(block, it) }
        )
    }

    fun triggerDryRun() {
        val bmp = screenshotBitmap ?: return
        val currentAnalysis = analysis ?: return
        val app = selectedApp ?: return
        val skips = listOfNotNull(selectedSkipKeyword)
        val evidences = selectedEvidenceByBlockId.values.distinct()
        if (skips.isEmpty() && evidences.isEmpty()) return

        wordGuardrailError = null
        val incoming = CustomOcrRule(
            packageName = app.packageName,
            appName = app.appName,
            skipKeywords = skips,
            adEvidenceKeywords = evidences,
            regionHint = inferredRegionHint,
            enabled = true,
            origin = CustomOcrRuleOrigin.LOCAL
        )
        val candidateRule = try {
            mergeOcrRule(localRules.firstOrNull { it.scopeKey == incoming.scopeKey }, incoming)
        } catch (e: IllegalArgumentException) {
            wordGuardrailError = e.message
            return
        }
        isDryRunning = true
        dryRunJob = scope.launch {
            val result = try {
                ScreenshotTeachAnalyzer.dryRunWithCandidateRule(
                    bitmap = bmp,
                    textBlocks = currentAnalysis.textBlocks,
                    packageName = app.packageName,
                    existingRules = existingCustomOcrRules.filterNot {
                        it.scopeKey == incoming.scopeKey && it.origin == CustomOcrRuleOrigin.LOCAL
                    },
                    candidateRule = candidateRule
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                wordGuardrailError = "试跑未完成，请重试"
                null
            }
            ensureActive()
            if (analysis !== currentAnalysis || screenshotBitmap !== bmp || selectedApp != app) return@launch
            isDryRunning = false
            dryRunDiagnosis = result
            if (result?.decision is OcrMatchDecision.TapTarget) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }

    val evidenceList = selectedEvidenceByBlockId.entries.toList()
    val hasAnySelectedWord = selectedSkipKeyword != null || evidenceList.isNotEmpty()
    val canDryRun = screenshotBitmap != null &&
        analysis != null &&
        selectedApp != null &&
        hasAnySelectedWord &&
        !isAnalyzing &&
        !isDryRunning
    val canSave = selectedApp != null && hasAnySelectedWord && !isAnalyzing

    ModalBottomSheet(
        onDismissRequest = ::closeSheet,
        sheetState = sheetState,
        containerColor = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "选一张截图，教清屏认一次",
                    color = colors.inkPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.cobaltSoft)
                        .border(1.dp, colors.cobalt.copy(alpha = 0.22f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = "截图仅在本地内存中识别，不保存、不上传，导出规则也不含图片",
                        color = colors.cobalt,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Step 1a: Target App Picker
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "第一步：选择漏拦应用与截图",
                    color = colors.inkSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.canvas)
                        .border(1.dp, colors.hairline, RoundedCornerShape(10.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showAppPicker = !showAppPicker
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val app = selectedApp
                    if (app != null) {
                        AppIconBox(
                            packageName = app.packageName,
                            appName = app.appName,
                            appResolver = appResolver,
                            size = 32.dp
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = app.appName,
                                color = colors.inkPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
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
                        Text(
                            text = if (showAppPicker) "收起" else "更换",
                            color = colors.cobalt,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    } else {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "选择漏拦的应用",
                                color = colors.inkPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "规则仅对该应用生效，不影响其他软件",
                                color = colors.inkSecondary,
                                fontSize = 11.5.sp
                            )
                        }
                        Text(
                            text = if (showAppPicker) "收起" else "选择 ›",
                            color = colors.cobalt,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (appValidationError != null) {
                    InlineDangerBanner(message = appValidationError!!)
                }

                if (showAppPicker) {
                    InlineSearchableAppPicker(
                        installedApps = installedApps,
                        installedAppsLoaded = installedAppsLoaded,
                        appResolver = appResolver,
                        selectedPackageName = selectedApp?.packageName,
                        onSelectApp = { app ->
                            val check = OcrCustomRuleValidator.validatePackageName(app.packageName)
                            if (!check.valid) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                appValidationError = check.errorReason
                                    ?: "受保护的应用禁止配置自定义规则"
                            } else {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                appValidationError = null
                                if (selectedApp != null && selectedApp?.packageName != app.packageName) {
                                    clearSelectionsAndDryRun()
                                }
                                selectedApp = app
                                showAppPicker = false
                            }
                        }
                    )
                }

                // Step 1b: Screenshot Picker Button
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (screenshotBitmap == null) colors.cobalt else colors.cobaltSoft)
                        .border(
                            1.dp,
                            if (screenshotBitmap == null) colors.cobalt else colors.cobalt.copy(alpha = 0.28f),
                            RoundedCornerShape(9.dp)
                        )
                        .clickable(enabled = !isAnalyzing) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            launchScreenshotPicker()
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when {
                            isAnalyzing -> "正在本地内存中识别文字…"
                            screenshotBitmap == null -> "选择截图"
                            else -> "换一张截图"
                        },
                        color = if (screenshotBitmap == null) colors.cobaltOnAccent else colors.cobalt,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (loadError != null) {
                    InlineDangerBanner(message = loadError!!)
                }
            }

            // Step 2: Diagnosis + Mode Switch + Interactive Canvas
            val currentImgBitmap = imageBitmap
            val currentAnalysis = analysis
            if (currentImgBitmap != null && currentAnalysis != null) {
                val activeDiagnosis = dryRunDiagnosis ?: currentAnalysis.initialDiagnosis
                val isDryRunHit = dryRunDiagnosis?.decision is OcrMatchDecision.TapTarget
                val isInitialHit = dryRunDiagnosis == null && currentAnalysis.initialDiagnosis.decision is OcrMatchDecision.TapTarget

                DiagnosisSummaryBanner(
                    diagnosis = activeDiagnosis,
                    isDryRun = dryRunDiagnosis != null,
                    isDryRunHit = isDryRunHit,
                    isInitialHit = isInitialHit
                )

                SegmentedSelector(
                    items = TeachTapMode.entries,
                    selected = tapMode,
                    labelOf = { it.label },
                    onSelect = {
                        tapMode = it
                        wordGuardrailError = null
                    }
                )

                if (wordGuardrailError != null) {
                    InlineDangerBanner(message = wordGuardrailError!!)
                }

                // Interactive screenshot canvas with pixel-accurate coordinate mapping
                InteractiveScreenshotCanvas(
                    imageBitmap = currentImgBitmap,
                    imageWidth = currentAnalysis.imageWidth,
                    imageHeight = currentAnalysis.imageHeight,
                    textBlocks = currentAnalysis.selectableBlocks,
                    selectedSkipBlockId = selectedSkipBlockId,
                    selectedEvidenceBlockIds = selectedEvidenceByBlockId.keys,
                    dryRunTapTarget = dryRunDiagnosis?.decision as? OcrMatchDecision.TapTarget,
                    allowPhraseSelection = tapMode == TeachTapMode.AD_EVIDENCE,
                    onBlockTapped = ::handleSelectBlock
                )

                // Quick recognized text chips so tiny top-right corner buttons are effortless to tap
                if (currentAnalysis.selectableBlocks.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = if (tapMode == TeachTapMode.AD_EVIDENCE) {
                                "点图或标签选广告词。长句可截选，短句长按截选。"
                            } else "已识别到 ${currentAnalysis.selectableBlocks.size} 处文字，可点图或标签选中",
                            color = colors.inkSecondary,
                            fontSize = 11.5.sp
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            currentAnalysis.selectableBlocks.forEach { block ->
                                val isSkip = block.id == selectedSkipBlockId
                                val isEvidence = selectedEvidenceByBlockId.containsKey(block.id)
                                val chipBg = when {
                                    isSkip -> SkipAccentColor.copy(alpha = 0.14f)
                                    isEvidence -> EvidenceAccentColor.copy(alpha = 0.16f)
                                    else -> colors.subtleBlock
                                }
                                val chipBorder = when {
                                    isSkip -> SkipAccentColor
                                    isEvidence -> EvidenceAccentColor
                                    else -> colors.hairline
                                }
                                val chipFg = when {
                                    isSkip -> SkipAccentColor
                                    isEvidence -> EvidenceAccentColor
                                    else -> colors.inkPrimary
                                }
                                val displayLabel = block.text.trim().let {
                                    if (it.length > 14) it.take(14) + "…" else it
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(chipBg)
                                        .border(1.dp, chipBorder, RoundedCornerShape(7.dp))
                                        .combinedClickable(
                                            onLongClick = if (tapMode == TeachTapMode.AD_EVIDENCE) {
                                                { handleSelectBlock(block, true) }
                                            } else null,
                                            onClick = { handleSelectBlock(block, false) }
                                        )
                                        .padding(horizontal = 9.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        text = displayLabel,
                                        color = chipFg,
                                        fontSize = 12.sp,
                                        fontWeight = if (isSkip || isEvidence) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        text = "未从该截图中识别到文字，请确认图片清晰且包含可见的跳过文字。",
                        color = colors.inkSecondary,
                        fontSize = 12.sp
                    )
                }

                // Step 3: Selected words summary + Dry run & Save buttons
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.canvas)
                        .border(1.dp, colors.hairline, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "已选词条",
                        color = colors.inkPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (!hasAnySelectedWord) {
                        Text(
                            text = "尚未选择词条。请先点选图中「跳过」按钮文字；如果提示缺少广告证据，可切到第 2 步再点选广告标识词。",
                            color = colors.inkSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            selectedSkipKeyword?.let { skipWord ->
                                RemovableSelectionChip(
                                    label = "跳过：$skipWord · ${inferredRegionHint.displayLabel}",
                                    background = SkipAccentColor.copy(alpha = 0.14f),
                                    borderColor = SkipAccentColor,
                                    foreground = SkipAccentColor,
                                    onRemove = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        selectedSkipBlockId = null
                                        selectedSkipKeyword = null
                                        inferredRegionHint = OcrRegionHint.ANY_TOP
                                        invalidateTrial()
                                    }
                                )
                            }
                            evidenceList.forEach { (blockId, word) ->
                                RemovableSelectionChip(
                                    label = "广告词：$word",
                                    background = EvidenceAccentColor.copy(alpha = 0.16f),
                                    borderColor = EvidenceAccentColor,
                                    foreground = EvidenceAccentColor,
                                    onRemove = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        selectedEvidenceByBlockId.remove(blockId)
                                        invalidateTrial()
                                    }
                                )
                            }
                        }
                    }
                }

                if (selectedApp == null && hasAnySelectedWord) {
                    Text(
                        text = "请先在上方选择漏拦的应用，即可试跑并保存规则。",
                        color = colors.pendingText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 42.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (canDryRun) colors.cobaltSoft else colors.subtleBlock.copy(alpha = 0.6f))
                            .border(
                                1.dp,
                                if (canDryRun) colors.cobalt.copy(alpha = 0.35f) else colors.hairline,
                                RoundedCornerShape(9.dp)
                            )
                            .clickable(enabled = canDryRun) { triggerDryRun() }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isDryRunning) "试跑中…" else "试跑一下",
                            color = if (canDryRun) colors.cobalt else colors.inkTertiary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 42.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (canSave) colors.cobalt else colors.subtleBlock)
                            .clickable(enabled = canSave) {
                                val app = selectedApp ?: return@clickable
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val err = onSaveRule(
                                    app.packageName,
                                    app.appName,
                                    listOfNotNull(selectedSkipKeyword),
                                    selectedEvidenceByBlockId.values.distinct(),
                                    inferredRegionHint
                                )
                                if (err != null) {
                                    wordGuardrailError = err
                                } else {
                                    closeSheet()
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "保存规则",
                            color = if (canSave) colors.cobaltOnAccent else colors.inkTertiary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EvidencePhraseDialog(text: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val colors = LocalQingPingColors.current
    // Both endpoints index the original line. A third tap begins a fresh selection.
    val offsets = remember(text) { text.indices.filterNot { text[it].isLowSurrogate() } + text.length }
    var start by remember(text) { mutableStateOf<Int?>(null) }
    var end by remember(text) { mutableStateOf<Int?>(null) }
    val first = start ?: -1
    val last = end ?: first
    val range = minOf(first, last)..maxOf(first, last)
    val phrase = if (first < 0) "" else text.substring(offsets[range.first], offsets[range.last + 1])
    val checked = OcrCustomRuleValidator.validateAdEvidenceKeyword(phrase)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        title = { Text("截取广告词", color = colors.inkPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("依次点首字和尾字，选取 2–16 个字符。再点可重选。", color = colors.inkSecondary)
                FlowRow(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for (i in 0 until offsets.lastIndex) {
                        Box(
                            modifier = Modifier.size(36.dp).clip(RoundedCornerShape(6.dp))
                                .background(if (i in range) colors.cobalt else colors.subtleBlock)
                                .clickable {
                                    if (start == null || end != null) {
                                        start = i
                                        end = null
                                    } else end = i
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            val char = text.substring(offsets[i], offsets[i + 1])
                            Text(char.ifBlank { "␣" }, color = if (i in range) colors.cobaltOnAccent else colors.inkPrimary)
                        }
                    }
                }
                Text(
                    when {
                        start == null -> "仅作为广告证据，不会点击这段文字。"
                        end == null -> "已选「$phrase」，请点尾字"
                        checked.valid -> "广告词「${checked.normalized}」"
                        else -> checked.errorReason.orEmpty()
                    },
                    color = colors.inkPrimary
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(enabled = end != null && checked.valid, onClick = { onConfirm(checked.normalized) }) {
                Text("选用")
            }
        }
    )
}

@Composable
private fun DiagnosisSummaryBanner(
    diagnosis: OcrDiagnosis,
    isDryRun: Boolean,
    isDryRunHit: Boolean,
    isInitialHit: Boolean
) {
    val colors = LocalQingPingColors.current
    val darkTheme = isSystemInDarkTheme()
    val successBg = if (darkTheme) SuccessBgDark else SuccessBgLight
    val successText = if (darkTheme) SuccessTextDark else SuccessTextLight
    val bgColor = when {
        isDryRunHit -> successBg
        isInitialHit -> colors.cobaltSoft
        isDryRun -> colors.pendingBg
        else -> colors.subtleBlock
    }
    val borderColor = when {
        isDryRunHit -> CrosshairAccentColor.copy(alpha = 0.45f)
        isInitialHit -> colors.cobalt.copy(alpha = 0.30f)
        isDryRun -> colors.pendingText.copy(alpha = 0.35f)
        else -> colors.hairline
    }
    val titleColor = when {
        isDryRunHit -> successText
        isInitialHit -> colors.cobalt
        isDryRun -> colors.pendingText
        else -> colors.inkPrimary
    }
    val titleText = when {
        isDryRunHit -> "试跑命中！准星已标出点击位置，确认无误后保存"
        else -> diagnosis.plainReason
    }
    val subtitleText = when {
        isDryRunHit -> {
            val tap = diagnosis.decision as OcrMatchDecision.TapTarget
            "命中规则：${tap.ruleLabel} · 点击位置 (${tap.tapX}, ${tap.tapY})"
        }
        else -> diagnosis.suggestion
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = titleText,
            color = titleColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 18.sp
        )
        if (subtitleText.isNotBlank()) {
            Text(
                text = subtitleText,
                color = if (isDryRunHit) successText.copy(alpha = 0.88f) else colors.inkSecondary,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        }
    }
}

@Composable
private fun InteractiveScreenshotCanvas(
    imageBitmap: ImageBitmap,
    imageWidth: Int,
    imageHeight: Int,
    textBlocks: List<OcrTextBlock>,
    selectedSkipBlockId: Int?,
    selectedEvidenceBlockIds: Set<Int>,
    dryRunTapTarget: OcrMatchDecision.TapTarget?,
    allowPhraseSelection: Boolean,
    onBlockTapped: (OcrTextBlock, Boolean) -> Unit
) {
    val colors = LocalQingPingColors.current
    val density = LocalDensity.current
    val safeW = imageWidth.coerceAtLeast(1)
    val safeH = imageHeight.coerceAtLeast(1)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 200.dp, max = 380.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0F172A))
            .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
            .padding(6.dp),
        contentAlignment = Alignment.Center
    ) {
        val maxBoxW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val maxBoxH = with(density) { 368.dp.toPx() }.coerceAtLeast(1f)
        val scale = min(maxBoxW / safeW.toFloat(), maxBoxH / safeH.toFloat())
        val drawW = (safeW * scale).coerceAtLeast(1f)
        val drawH = (safeH * scale).coerceAtLeast(1f)
        val drawWDp = with(density) { drawW.toDp() }
        val drawHDp = with(density) { drawH.toDp() }

        Box(
            modifier = Modifier
                .width(drawWDp)
                .height(drawHDp)
                .pointerInput(textBlocks, safeW, safeH, drawW, drawH, allowPhraseSelection, onBlockTapped) {
                    fun select(tapOffset: Offset, pickPhrase: Boolean) {
                        val bmpX = (tapOffset.x / drawW) * safeW
                        val bmpY = (tapOffset.y / drawH) * safeH
                        val hit = findTappedBlock(
                            textBlocks = textBlocks,
                            bmpX = bmpX,
                            bmpY = bmpY,
                            imageWidth = safeW
                        )
                        if (hit != null) {
                            onBlockTapped(hit, pickPhrase)
                        }
                    }
                    detectTapGestures(
                        onLongPress = if (allowPhraseSelection) { offset -> select(offset, true) } else null,
                        onTap = { select(it, false) }
                    )
                }
        ) {
            Image(
                bitmap = imageBitmap,
                contentDescription = "待识别开屏截图",
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize()
            )

            Canvas(modifier = Modifier.fillMaxSize()) {
                val sx = size.width / safeW.toFloat()
                val sy = size.height / safeH.toFloat()

                for (block in textBlocks) {
                    val rect = block.bounds
                    if (!rect.isValid) continue
                    val left = rect.left * sx
                    val top = rect.top * sy
                    val rectW = (rect.width * sx).coerceAtLeast(4f)
                    val rectH = (rect.height * sy).coerceAtLeast(4f)

                    val isSkip = block.id == selectedSkipBlockId
                    val isEvidence = block.id in selectedEvidenceBlockIds

                    val strokeColor = when {
                        isSkip -> SkipAccentColor
                        isEvidence -> EvidenceAccentColor
                        else -> NormalBlockBorderColor.copy(alpha = 0.72f)
                    }
                    val fillColor = when {
                        isSkip -> SkipAccentColor.copy(alpha = 0.24f)
                        isEvidence -> EvidenceAccentColor.copy(alpha = 0.22f)
                        else -> NormalBlockBorderColor.copy(alpha = 0.08f)
                    }
                    val strokeWidthPx = when {
                        isSkip -> 2.4.dp.toPx()
                        isEvidence -> 2.0.dp.toPx()
                        else -> 1.1.dp.toPx()
                    }

                    drawRoundRect(
                        color = fillColor,
                        topLeft = Offset(left, top),
                        size = Size(rectW, rectH),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                    )
                    drawRoundRect(
                        color = strokeColor,
                        topLeft = Offset(left, top),
                        size = Size(rectW, rectH),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                        style = Stroke(width = strokeWidthPx)
                    )
                }

                // Draw crosshair (准星) for dry-run TapTarget
                if (dryRunTapTarget != null) {
                    val cx = (dryRunTapTarget.tapX * sx).coerceIn(0f, size.width)
                    val cy = (dryRunTapTarget.tapY * sy).coerceIn(0f, size.height)
                    val outerRadius = 15.dp.toPx()
                    val armLen = 22.dp.toPx()
                    val innerGap = 5.dp.toPx()

                    // Outer white halo for contrast over dark or bright ads
                    drawCircle(
                        color = Color.White,
                        radius = outerRadius,
                        center = Offset(cx, cy),
                        style = Stroke(width = 4.2.dp.toPx())
                    )
                    drawCircle(
                        color = CrosshairAccentColor,
                        radius = outerRadius,
                        center = Offset(cx, cy),
                        style = Stroke(width = 2.4.dp.toPx())
                    )

                    // Crosshair lines (white outline + vivid green core)
                    val segments = listOf(
                        Offset(cx - armLen, cy) to Offset(cx - innerGap, cy),
                        Offset(cx + innerGap, cy) to Offset(cx + armLen, cy),
                        Offset(cx, cy - armLen) to Offset(cx, cy - innerGap),
                        Offset(cx, cy + innerGap) to Offset(cx, cy + armLen)
                    )
                    for ((start, end) in segments) {
                        drawLine(
                            color = Color.White,
                            start = start,
                            end = end,
                            strokeWidth = 3.8.dp.toPx()
                        )
                        drawLine(
                            color = CrosshairAccentColor,
                            start = start,
                            end = end,
                            strokeWidth = 2.0.dp.toPx()
                        )
                    }

                    // Center dot
                    drawCircle(
                        color = Color.White,
                        radius = 4.2.dp.toPx(),
                        center = Offset(cx, cy)
                    )
                    drawCircle(
                        color = CrosshairAccentColor,
                        radius = 2.8.dp.toPx(),
                        center = Offset(cx, cy)
                    )
                }
            }

            // Compact overlay tag badges for selected skip & evidence blocks
            val tagHeightPx = with(density) { 18.dp.toPx() }
            textBlocks.forEach { block ->
                val isSkip = block.id == selectedSkipBlockId
                val isEvidence = block.id in selectedEvidenceBlockIds
                if (isSkip || isEvidence) {
                    val leftPx = (block.bounds.left.toFloat() / safeW * drawW)
                        .roundToInt()
                        .coerceIn(0, (drawW - with(density) { 46.dp.toPx() }).roundToInt().coerceAtLeast(0))
                    val rawTopPx = (block.bounds.top.toFloat() / safeH * drawH) - tagHeightPx - 2f
                    val topPx = if (rawTopPx >= 0f) {
                        rawTopPx.roundToInt()
                    } else {
                        ((block.bounds.bottom.toFloat() / safeH * drawH) + 2f)
                            .roundToInt()
                            .coerceIn(0, (drawH - tagHeightPx).roundToInt().coerceAtLeast(0))
                    }
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(leftPx, topPx) }
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (isSkip) SkipAccentColor else EvidenceAccentColor)
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = if (isSkip) "跳过" else "广告词",
                            color = Color.White,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

private fun findTappedBlock(
    textBlocks: List<OcrTextBlock>,
    bmpX: Float,
    bmpY: Float,
    imageWidth: Int
): OcrTextBlock? {
    if (textBlocks.isEmpty()) return null
    val xi = bmpX.roundToInt()
    val yi = bmpY.roundToInt()

    // 1. Direct containment: prefer smallest area block if boxes overlap
    val containing = textBlocks.filter { it.bounds.isValid && it.bounds.containsPoint(xi, yi) }
    if (containing.isNotEmpty()) {
        return containing.minByOrNull { it.bounds.width.toLong() * it.bounds.height.toLong() }
    }

    // 2. Hit-slop tolerance (~3% of bitmap width, clamped 22..42px) for tiny corner buttons
    val slop = (imageWidth * 0.032f).roundToInt().coerceIn(22, 42)
    var bestBlock: OcrTextBlock? = null
    var bestDistance = Float.MAX_VALUE
    for (block in textBlocks) {
        val r = block.bounds
        if (!r.isValid) continue
        if (xi in (r.left - slop)..(r.right + slop) && yi in (r.top - slop)..(r.bottom + slop)) {
            val dx = when {
                bmpX < r.left -> r.left - bmpX
                bmpX > r.right -> bmpX - r.right
                else -> 0f
            }
            val dy = when {
                bmpY < r.top -> r.top - bmpY
                bmpY > r.bottom -> bmpY - r.bottom
                else -> 0f
            }
            val dist = hypot(dx, dy)
            if (dist < bestDistance) {
                bestDistance = dist
                bestBlock = block
            }
        }
    }
    return bestBlock
}

@Composable
internal fun InlineSearchableAppPicker(
    installedApps: List<InstalledAppInfo>,
    installedAppsLoaded: Boolean,
    appResolver: InstalledAppResolver,
    selectedPackageName: String?,
    onSelectApp: (InstalledAppInfo) -> Unit
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    var query by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(false) }

    val filteredApps = remember(installedApps, query, showSystemApps) {
        val q = query.trim()
        installedApps
            .filter { app ->
                val visibleByType = showSystemApps || !app.isSystemApp
                val matchesQuery = q.isEmpty() ||
                    app.appName.contains(q, ignoreCase = true) ||
                    app.packageName.contains(q, ignoreCase = true)
                visibleByType && matchesQuery
            }
            .sortedWith(
                compareBy<InstalledAppInfo> { it.isSystemApp }
                    .thenBy { it.appName.lowercase() }
            )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.canvas)
            .border(1.dp, colors.hairline, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索应用名称或包名", color = colors.inkTertiary, fontSize = 13.sp) },
                singleLine = true,
                shape = RoundedCornerShape(8.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.cobalt,
                    unfocusedBorderColor = colors.hairline,
                    focusedContainerColor = colors.surface,
                    unfocusedContainerColor = colors.surface
                ),
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (showSystemApps) colors.cobaltSoft else colors.subtleBlock)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        showSystemApps = !showSystemApps
                    }
                    .padding(horizontal = 9.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (showSystemApps) "隐藏系统" else "显示系统应用",
                    color = if (showSystemApps) colors.cobalt else colors.inkSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        if (!installedAppsLoaded) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(100.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("正在读取已安装应用…", color = colors.inkSecondary, fontSize = 12.5.sp)
            }
        } else if (filteredApps.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(84.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("未找到匹配的应用", color = colors.inkSecondary, fontSize = 12.5.sp)
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 100.dp, max = 210.dp)
            ) {
                itemsIndexed(filteredApps, key = { _, app -> app.packageName }) { idx, app ->
                    val isSelected = app.packageName == selectedPackageName
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (isSelected) colors.cobaltSoft else Color.Transparent)
                            .clickable { onSelectApp(app) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppIconBox(
                            packageName = app.packageName,
                            appName = app.appName,
                            appResolver = appResolver,
                            size = 30.dp
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = app.appName,
                                color = if (isSelected) colors.cobalt else colors.inkPrimary,
                                fontSize = 13.5.sp,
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
                        if (isSelected) {
                            Text(
                                text = "✓",
                                color = colors.cobalt,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    if (idx < filteredApps.lastIndex) {
                        HairlineDivider(startIndent = 46.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun RemovableSelectionChip(
    label: String,
    background: Color,
    borderColor: Color,
    foreground: Color,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(background)
            .border(1.dp, borderColor.copy(alpha = 0.55f), RoundedCornerShape(7.dp))
            .clickable(onClick = onRemove)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = label,
            color = foreground,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = "×",
            color = foreground,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
internal fun InlineDangerBanner(message: String) {
    val colors = LocalQingPingColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .background(colors.danger.copy(alpha = 0.10f))
            .border(1.dp, colors.danger.copy(alpha = 0.28f), RoundedCornerShape(9.dp))
            .padding(horizontal = 11.dp, vertical = 8.dp)
    ) {
        Text(
            text = message,
            color = colors.danger,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
