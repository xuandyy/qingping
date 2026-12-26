package com.qingping.app.engine.ocr

import com.qingping.app.engine.rules.CustomOcrRule
import com.qingping.app.engine.rules.CustomOcrRuleOrigin
import com.qingping.app.model.RuleSource
import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.OcrCustomRuleValidator
import com.qingping.app.engine.rules.OcrRegionHint
import java.util.Locale
import kotlin.math.abs

enum class CandidateKind {
    EXPLICIT_AD_SKIP,
    SKIP_WITH_COUNTDOWN,
    PLAIN_SKIP,
    BARE_COUNTDOWN,
    CUSTOM_SKIP
}

data class SkipCandidate(
    val id: Int,
    val normalizedText: String,
    val bounds: OcrRect,
    val kind: CandidateKind,
    val hasCountdown: Boolean
)

class OcrSkipDecisionEngine {

    private data class NormalizedBlock(
        val block: OcrTextBlock,
        val normalized: String,
        val compact: String
    )

    private data class ResolvedCandidate(
        val candidate: SkipCandidate,
        val constituentBlockIds: Set<Int>,
        val safetyBounds: OcrRect = candidate.bounds,
        val matchedRegionHint: OcrRegionHint? = null,
        val source: RuleSource = RuleSource.BUILTIN
    )

    private data class Classification(
        val kind: CandidateKind,
        val hasCountdown: Boolean
    )

    private data class OcrAdDisclosureSignals(
        val hasExplicitBadgeOrHeader: Boolean,
        val hasMotionAdPrompt: Boolean,
        val hasJumpDestinationDisclosure: Boolean = false,
        val hasAttributedAdNetworkOrBrandBadge: Boolean = false
    ) {
        val hasAnyDisclosure: Boolean
            get() = hasExplicitBadgeOrHeader || hasMotionAdPrompt || hasJumpDestinationDisclosure
    }

    internal fun mayContainSkip(text: String): Boolean =
        hasExplicitSkipWord(normalizeText(text).replace(" ", ""))

    internal fun hasUnseparatedSkip(block: OcrTextBlock): Boolean {
        val normalized = normalizeText(block.text)
        val compact = normalized.replace(" ", "")
        return hasExplicitSkipWord(compact) && classifyCandidate(normalized, compact) == null &&
            (hasStrongAdDisclosure(listOf(block)) || containsExcludedPhrase(compact) ||
                normalized.endsWith(" 跳过") || normalized.startsWith("跳过 "))
    }

    /** Keep the full line for safety checks. Emit either that line or two disjoint controls. */
    internal fun groupSplashLine(line: OcrTextBlock, elements: List<OcrTextBlock>): List<OcrTextBlock> {
        val original = listOf(line)
        if (elements.size < 2 || elements.any {
                !it.bounds.isValid || it.text.isBlank() ||
                    !line.bounds.containsPoint(it.bounds.centerX, it.bounds.centerY)
            }) return original
        val normalized = normalizeText(line.text)
        val compact = normalized.replace(" ", "")
        if (!hasExplicitSkipWord(compact) || classifyCandidate(normalized, compact) != null ||
            containsExcludedPhrase(normalized) || containsExcludedPhrase(compact) ||
            containsCommercialDangerPhrase(compact, normalized) || isAntiAdPhrase(compact)
        ) return original
        val context = listOf(NormalizedBlock(line, normalized, compact))
        if (hasProtectedUiText(context) || hasOnboardingOrConsentUi(context)) return original

        // Reject partial OCR data, reordered elements and ambiguous multi-column layouts.
        if (normalizeText(elements.joinToString("") { it.text }).replace(" ", "") != compact) return original
        var split = -1
        for (i in 1 until elements.size) {
            val a = elements[i - 1].bounds
            val b = elements[i].bounds
            val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            val height = maxOf(a.height, b.height)
            if (b.left < a.left || overlap * 2 < height) return original
            if (b.left - a.right >= height) {
                if (split != -1) return original
                split = i
            }
        }
        if (split == -1) return original

        fun group(parts: List<OcrTextBlock>, id: Int) = OcrTextBlock(
            id, parts.joinToString(" ") { it.text }, parts.map { it.bounds }.reduce(OcrRect::union)
        )
        val left = group(elements.take(split), line.id)
        val right = group(elements.drop(split), line.id + 1)
        if (left.bounds.intersects(right.bounds)) return original
        fun isButton(block: OcrTextBlock): Boolean {
            val text = normalizeText(block.text).replace(" ", "")
            return hasExplicitSkipWord(text) && classifyCandidate(text, text) != null
        }
        return if (isButton(right) && hasStrongAdDisclosure(listOf(left)) ||
            isButton(left) && hasStrongAdDisclosure(listOf(right))
        ) listOf(left, right) else original
    }

    fun findSkipCandidates(
        textBlocks: List<OcrTextBlock>,
        screenWidth: Int,
        screenHeight: Int
    ): List<SkipCandidate> {
        return resolveCandidates(textBlocks, screenWidth, screenHeight).map { it.candidate }
    }

    fun findSkipCandidates(
        textBlocks: List<OcrTextBlock>,
        screenWidth: Int,
        screenHeight: Int,
        customOcrRules: List<CustomOcrRule>,
        packageName: String
    ): List<SkipCandidate> {
        val builtin = resolveCandidates(textBlocks, screenWidth, screenHeight).map { it.candidate }
        val applicable = applicableCustomRules(customOcrRules, packageName)
        if (applicable.isEmpty()) return builtin

        val normalizedBlocks = toNormalizedBlocks(textBlocks)
        if (normalizedBlocks.isEmpty()) return builtin

        val custom = resolveCustomCandidates(
            normalizedBlocks = normalizedBlocks,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            customRules = applicable
        ).map { it.candidate }
        if (custom.isEmpty()) return builtin

        val seenIds = builtin.mapTo(HashSet()) { it.id }
        val merged = ArrayList<SkipCandidate>(builtin.size + custom.size)
        merged.addAll(builtin)
        for (c in custom) {
            if (seenIds.add(c.id)) {
                merged.add(c)
            }
        }
        return merged
    }

    fun findAllSkipCandidateIds(context: OcrScreenContext): Set<Int> {
        if (context.screenWidth < MIN_SCREEN_WIDTH ||
            context.screenHeight < MIN_SCREEN_HEIGHT ||
            context.textBlocks.isEmpty()
        ) {
            return emptySet()
        }
        val normalizedBlocks = toNormalizedBlocks(context.textBlocks)
        if (normalizedBlocks.isEmpty()) return emptySet()

        if (context.isMiniProgramHost) {
            val eligible = normalizedBlocks.filter { item ->
                item.block.bounds.isValid &&
                    !isInMiniProgramCapsuleZone(item.block.bounds, context.screenWidth, context.screenHeight) &&
                    !containsMiniProgramCapsuleWord(item.compact, item.normalized)
            }
            return resolveMiniProgramCandidates(
                eligibleBlocks = eligible,
                allNormalizedBlocks = normalizedBlocks,
                screenWidth = context.screenWidth,
                screenHeight = context.screenHeight
            ).flatMapTo(LinkedHashSet()) { it.constituentBlockIds }
        }

        val ids = LinkedHashSet<Int>()
        for (resolved in resolveCandidates(context.textBlocks, context.screenWidth, context.screenHeight)) {
            ids.addAll(resolved.constituentBlockIds)
        }
        val applicable = applicableCustomRules(context.customOcrRules, context.packageName)
        if (applicable.isNotEmpty()) {
            for (resolved in resolveCustomCandidates(
                normalizedBlocks = normalizedBlocks,
                screenWidth = context.screenWidth,
                screenHeight = context.screenHeight,
                customRules = applicable
            )) {
                ids.addAll(resolved.constituentBlockIds)
            }
        }
        return ids
    }

    fun diagnose(context: OcrScreenContext): OcrDiagnosis {
        val decision = evaluate(context)
        val candidateBlockIds = findAllSkipCandidateIds(context)
        val normalizedBlocks = toNormalizedBlocks(context.textBlocks)
        val applicableRules = if (context.isMiniProgramHost) {
            emptyList()
        } else {
            applicableCustomRules(context.customOcrRules, context.packageName)
        }
        val customEvidenceLower = collectCustomAdEvidenceKeywords(applicableRules)
        val matchedAdEvidenceIds = if (normalizedBlocks.isEmpty() ||
            context.screenWidth < MIN_SCREEN_WIDTH ||
            context.screenHeight < MIN_SCREEN_HEIGHT
        ) {
            emptySet()
        } else {
            collectMatchedAdEvidenceBlockIds(
                normalizedBlocks = normalizedBlocks,
                excludedBlockIds = candidateBlockIds,
                screenWidth = context.screenWidth,
                screenHeight = context.screenHeight,
                customEvidenceKeywordsLower = customEvidenceLower
            )
        }
        val hasAdEvidence = matchedAdEvidenceIds.isNotEmpty() ||
            context.hasAccessibilityAdEvidence ||
            context.isAdActivity ||
            isDedicatedSplashActivity(context.activityName)

        val (plainReason, suggestion) = mapDiagnosisMessages(decision)
        return OcrDiagnosis(
            decision = decision,
            plainReason = plainReason,
            suggestion = suggestion,
            hasAdEvidence = hasAdEvidence,
            candidateBlockIds = candidateBlockIds,
            matchedAdEvidenceBlockIds = matchedAdEvidenceIds
        )
    }

    /**
     * Returns true when [textBlocks] contain strong, explicit on-screen ad disclosure
     * (explicit ad header/badge, Wi-Fi preload marker, or motion + jump disclosure),
     * excluding anti-ad settings/VIP phrases.
     */
    fun hasStrongAdDisclosure(textBlocks: List<OcrTextBlock>): Boolean {
        if (textBlocks.isEmpty()) return false
        val normalizedBlocks = textBlocks.mapNotNull { block ->
            val normalized = normalizeText(block.text)
            if (normalized.isEmpty() || !block.bounds.isValid) {
                null
            } else {
                NormalizedBlock(
                    block = block,
                    normalized = normalized,
                    compact = normalized.replace(" ", "")
                )
            }
        }
        if (normalizedBlocks.isEmpty()) return false
        val inferredW = (normalizedBlocks.maxOfOrNull { it.block.bounds.right } ?: 1080).coerceAtLeast(1080)
        val inferredH = (normalizedBlocks.maxOfOrNull { it.block.bounds.bottom } ?: 2400).coerceAtLeast(2400)
        return hasOcrAdDisclosure(
            normalizedBlocks = normalizedBlocks,
            excludedBlockIds = emptySet(),
            screenWidth = inferredW,
            screenHeight = inferredH
        )
    }

    /**
     * Read-only gate for deciding whether a 2x upscaled top-right corner OCR retry is justified
     * after full-frame OCR finds no skip candidates.
     *
     * Never retries on protected/sensitive UI, normal app navigation screens, or onboarding/consent
     * pages. Retries when full-frame OCR shows ad disclosure, bottom splash promo CTA, or a concise
     * splash-like text count (1..28 blocks) where small/low-contrast top-right skip text may be missed.
     */
    fun shouldRetryTopRightCornerCrop(
        textBlocks: List<OcrTextBlock>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (screenWidth < MIN_SCREEN_WIDTH || screenHeight < MIN_SCREEN_HEIGHT || textBlocks.isEmpty()) {
            return false
        }
        val normalizedBlocks = textBlocks.mapNotNull { block ->
            val normalized = normalizeText(block.text)
            if (normalized.isEmpty() || !block.bounds.isValid) {
                null
            } else {
                NormalizedBlock(
                    block = block,
                    normalized = normalized,
                    compact = normalized.replace(" ", "")
                )
            }
        }
        if (normalizedBlocks.isEmpty()) return false
        if (hasProtectedUiText(normalizedBlocks)) return false
        if (hasNormalAppNavigationUi(normalizedBlocks, screenWidth, screenHeight)) return false
        if (hasOnboardingOrConsentUi(normalizedBlocks)) return false

        if (hasOcrAdDisclosure(
                normalizedBlocks = normalizedBlocks,
                excludedBlockIds = emptySet(),
                screenWidth = screenWidth,
                screenHeight = screenHeight
            )
        ) {
            return true
        }

        if (hasBottomSplashPromoCta(
                normalizedBlocks = normalizedBlocks,
                excludedBlockIds = emptySet(),
                screenHeight = screenHeight
            )
        ) {
            return true
        }

        return normalizedBlocks.size in 1..MAX_CORNER_RETRY_TEXT_BLOCKS
    }

    fun evaluate(context: OcrScreenContext): OcrMatchDecision {
        // 1. Validate screen dimensions and OCR input
        if (context.screenWidth < MIN_SCREEN_WIDTH || context.screenHeight < MIN_SCREEN_HEIGHT) {
            return OcrMatchDecision.NoAction("invalid_screen_size")
        }
        if (context.textBlocks.isEmpty()) {
            return OcrMatchDecision.NoAction("empty_ocr_blocks")
        }

        val normalizedBlocks = context.textBlocks.mapNotNull { block ->
            val normalized = normalizeText(block.text)
            if (normalized.isEmpty()) {
                null
            } else {
                NormalizedBlock(
                    block = block,
                    normalized = normalized,
                    compact = normalized.replace(" ", "")
                )
            }
        }
        if (normalizedBlocks.isEmpty()) {
            return OcrMatchDecision.NoAction("empty_ocr_text")
        }

        // 2. Hard veto on protected / sensitive UI (accessibility, package, or OCR)
        if (context.hasProtectedAccessibilityNode) {
            return OcrMatchDecision.NoAction("protected_accessibility_node")
        }
        if (!context.isMiniProgramHost && ExternalRuleParserAndValidator.isProtectedPackage(context.packageName)) {
            return OcrMatchDecision.NoAction("protected_package")
        }
        if (hasProtectedUiText(normalizedBlocks)) {
            return OcrMatchDecision.NoAction("protected_ui_detected")
        }

        // 2b. Dedicated strict top-left ad-exit evaluation for WeChat / Alipay mini-program hosts
        if (context.isMiniProgramHost) {
            return evaluateMiniProgram(context, normalizedBlocks)
        }

        val applicableCustomRules = applicableCustomRules(context.customOcrRules, context.packageName)
        val customEvidenceKeywordsLower = collectCustomAdEvidenceKeywords(applicableCustomRules)
        val hasCustomSkipRules = applicableCustomRules.any { it.skipKeywords.isNotEmpty() }

        // 3. Extract built-in candidates and hard-veto ambiguous multi-candidate screens
        val resolvedCandidates = resolveCandidates(
            textBlocks = context.textBlocks,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight
        )
        if (resolvedCandidates.isEmpty()) {
            if (hasCustomSkipRules) {
                val customDecision = evaluateCustomSkip(
                    context = context,
                    normalizedBlocks = normalizedBlocks,
                    applicableCustomRules = applicableCustomRules,
                    customEvidenceKeywordsLower = customEvidenceKeywordsLower
                )
                if (customDecision != null) {
                    return customDecision
                }
            }
            return if (hasNormalAppNavigationUi(normalizedBlocks, context.screenWidth, context.screenHeight)) {
                OcrMatchDecision.NoAction("normal_app_ui_detected")
            } else {
                OcrMatchDecision.NoAction("no_skip_candidate")
            }
        }
        if (hasAmbiguousMultipleCandidates(resolvedCandidates)) {
            return OcrMatchDecision.NoAction("ambiguous_multiple_candidates")
        }

        val builtinDecision = evaluateBuiltinCandidate(
            context = context,
            normalizedBlocks = normalizedBlocks,
            resolved = resolvedCandidates.first(),
            applicableCustomRules = applicableCustomRules,
            customEvidenceKeywordsLower = customEvidenceKeywordsLower
        )
        if (builtinDecision is OcrMatchDecision.TapTarget) {
            return builtinDecision
        }
        val builtinReason = (builtinDecision as OcrMatchDecision.NoAction).reason
        val isHardSafetyVeto = builtinReason == "dangerous_adjacent_commercial_text" ||
            builtinReason == "top_center_normal_app_ui_detected" ||
            builtinReason == "bare_digit_normal_app_ui_detected" ||
            builtinReason == "normal_app_ui_detected" ||
            builtinReason == "onboarding_or_consent_ui_detected"
        if (!isHardSafetyVeto && hasCustomSkipRules) {
            val customDecision = evaluateCustomSkip(
                context = context,
                normalizedBlocks = normalizedBlocks,
                applicableCustomRules = applicableCustomRules,
                customEvidenceKeywordsLower = customEvidenceKeywordsLower
            )
            if (customDecision is OcrMatchDecision.TapTarget) {
                return customDecision
            }
        }
        return builtinDecision
    }

    private fun evaluateBuiltinCandidate(
        context: OcrScreenContext,
        normalizedBlocks: List<NormalizedBlock>,
        resolved: ResolvedCandidate,
        applicableCustomRules: List<CustomOcrRule>,
        customEvidenceKeywordsLower: Set<String>
    ): OcrMatchDecision {
        val candidate = resolved.candidate
        val shape = resolveShape(context, resolved)

        // 4. Hard veto if candidate or its container is dangerously close to VIP/pay/purchase/download text
        if (isDangerouslyCloseToCommercialText(
                resolved = resolved,
                shape = shape,
                normalizedBlocks = normalizedBlocks,
                screenWidth = context.screenWidth,
                screenHeight = context.screenHeight
            )
        ) {
            return OcrMatchDecision.NoAction("dangerous_adjacent_commercial_text")
        }

        // 5. Compute ad evidence (excluding the candidate's own constituent blocks)
        val hasNormalAppNav = hasNormalAppNavigationUi(normalizedBlocks, context.screenWidth, context.screenHeight)
        if (hasOnboardingOrConsentUi(normalizedBlocks)) {
            return OcrMatchDecision.NoAction("onboarding_or_consent_ui_detected")
        }
        val isTopCenterOnly = !isInTopLeftOrRightZone(candidate.bounds, context.screenWidth, context.screenHeight) &&
            !isInBottomRightZone(candidate.bounds, context.screenWidth, context.screenHeight) &&
            isInTopCenterSplashZone(candidate.bounds, context.screenWidth, context.screenHeight)
        if (isTopCenterOnly && hasNormalAppNav) {
            return OcrMatchDecision.NoAction("top_center_normal_app_ui_detected")
        }

        val rawOcrDisclosureSignals = inspectOcrAdDisclosure(
            normalizedBlocks = normalizedBlocks,
            excludedBlockIds = resolved.constituentBlockIds,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight
        )
        val customEvidenceIds = findCustomAdEvidenceBlockIds(
            normalizedBlocks = normalizedBlocks,
            excludedBlockIds = resolved.constituentBlockIds,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight,
            customEvidenceKeywordsLower = customEvidenceKeywordsLower
        )
        val hasCustomAdEvidence = customEvidenceIds.isNotEmpty()
        val ocrDisclosureSignals = if (hasCustomAdEvidence) {
            rawOcrDisclosureSignals.copy(hasExplicitBadgeOrHeader = true)
        } else {
            rawOcrDisclosureSignals
        }
        val ocrAdDisclosure = ocrDisclosureSignals.hasAnyDisclosure
        val hasAdEvidence = ocrAdDisclosure ||
            context.hasAccessibilityAdEvidence ||
            context.isAdActivity ||
            candidate.kind == CandidateKind.EXPLICIT_AD_SKIP

        val isBareSingleDigit = candidate.kind == CandidateKind.BARE_COUNTDOWN &&
            BARE_SINGLE_DIGIT_REGEX.matches(candidate.normalizedText.replace(" ", ""))

        val hasStrongShape = shape?.isStrongButtonShape == true
        val hasBottomPromoCta = hasBottomSplashPromoCta(
            normalizedBlocks = normalizedBlocks,
            excludedBlockIds = resolved.constituentBlockIds,
            screenHeight = context.screenHeight
        )
        val isDedicatedSplash = isDedicatedSplashActivity(context.activityName)
        val hasSelfPromoCountdownCta = candidate.kind == CandidateKind.SKIP_WITH_COUNTDOWN &&
            hasStrongShape &&
            hasExplicitSkipWord(candidate.normalizedText) &&
            COUNTDOWN_VALID_SECONDS_REGEX.containsMatchIn(candidate.normalizedText) &&
            isInSelfPromoCountdownCorner(candidate.bounds, context.screenWidth, context.screenHeight) &&
            !hasNormalAppNav &&
            hasBottomPromoCta
        val hasDedicatedSplashCountdown = candidate.kind == CandidateKind.SKIP_WITH_COUNTDOWN &&
            hasStrongShape &&
            hasExplicitSkipWord(candidate.normalizedText) &&
            COUNTDOWN_VALID_SECONDS_REGEX.containsMatchIn(candidate.normalizedText) &&
            isInSelfPromoCountdownCorner(candidate.bounds, context.screenWidth, context.screenHeight) &&
            !hasNormalAppNav &&
            isDedicatedSplash
        val hasDedicatedSplashPlainPromoCta = candidate.kind == CandidateKind.PLAIN_SKIP &&
            hasStrongShape &&
            hasExplicitSkipWord(candidate.normalizedText) &&
            isInStrictBlendedTopCorner(candidate.bounds, context.screenWidth, context.screenHeight) &&
            !hasNormalAppNav &&
            isDedicatedSplash &&
            hasBottomPromoCta

        val inStrictTopCornerCountdownZone = isInStrictTopCornerCountdownZone(
            bounds = candidate.bounds,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight
        )
        val inStrictTopRightCountdownZone =
            candidate.bounds.top >= context.screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
                candidate.bounds.bottom <= context.screenHeight * STRICT_TOP_RIGHT_COUNTDOWN_MAX_BOTTOM_RATIO &&
                candidate.bounds.left >= context.screenWidth * STRICT_TOP_RIGHT_COUNTDOWN_MIN_LEFT_RATIO
        val hasStrictTopCornerCountdown = candidate.kind == CandidateKind.SKIP_WITH_COUNTDOWN &&
            hasExplicitSkipWord(candidate.normalizedText) &&
            COUNTDOWN_VALID_SECONDS_REGEX.containsMatchIn(candidate.normalizedText) &&
            inStrictTopCornerCountdownZone &&
            !hasNormalAppNav &&
            (hasStrongShape ||
                hasAdEvidence ||
                hasBottomPromoCta ||
                isDedicatedSplash ||
                (inStrictTopRightCountdownZone &&
                    (shape == null ||
                        shape.contrastRatio >= MIN_TRANSLUCENT_PILL_CONTRAST_RATIO ||
                        isIsolatedTopRightCorner(
                            resolved = resolved,
                            normalizedBlocks = normalizedBlocks,
                            screenWidth = context.screenWidth,
                            screenHeight = context.screenHeight
                        ))))

        if (!hasAdEvidence &&
            !isBareSingleDigit &&
            !hasSelfPromoCountdownCta &&
            !hasDedicatedSplashCountdown &&
            !hasDedicatedSplashPlainPromoCta &&
            !hasStrictTopCornerCountdown
        ) {
            return OcrMatchDecision.NoAction("missing_ad_evidence")
        }

        // 6. Apply strict multi-evidence decision matrix
        var usedDarkOrBlendedSkipFallback = false
        var usedBlendedPlainSkipFallback = false
        var usedProgressRingPromoCta = false
        var usedSelfPromoCountdownCta = false
        var usedDedicatedSplashCountdown = false
        var usedStrictTopCornerCountdown = false

        when (candidate.kind) {
            CandidateKind.EXPLICIT_AD_SKIP -> {
                val allowed = hasStrongShape ||
                    candidate.hasCountdown ||
                    ocrAdDisclosure ||
                    context.isAdActivity
                if (!allowed) {
                    return OcrMatchDecision.NoAction("insufficient_evidence_explicit_ad_skip")
                }
            }

            CandidateKind.SKIP_WITH_COUNTDOWN -> {
                if (hasStrongShape) {
                    if (hasSelfPromoCountdownCta) {
                        usedSelfPromoCountdownCta = true
                    } else if (hasDedicatedSplashCountdown) {
                        usedDedicatedSplashCountdown = true
                    } else if (hasStrictTopCornerCountdown && !hasAdEvidence) {
                        usedStrictTopCornerCountdown = true
                    }
                } else {
                    val inStrictTopCorner = inStrictTopCornerCountdownZone
                    val inStrictBottomRightCorner =
                        candidate.bounds.top >= context.screenHeight * DARK_PILL_BOTTOM_RIGHT_MIN_TOP_RATIO &&
                            candidate.bounds.bottom <= context.screenHeight * DARK_PILL_BOTTOM_RIGHT_MAX_BOTTOM_RATIO &&
                            candidate.bounds.left >= context.screenWidth * DARK_PILL_BOTTOM_RIGHT_MIN_LEFT_RATIO
                    val hasRelaxedDarkPillEvidence =
                        hasAdEvidence || hasBottomPromoCta || isDedicatedSplash || hasStrictTopCornerCountdown
                    val allowedDarkPill = (inStrictTopCorner || inStrictBottomRightCorner || isTopCenterOnly) &&
                        hasRelaxedDarkPillEvidence &&
                        !hasNormalAppNav &&
                        hasExplicitSkipWord(candidate.normalizedText)
                    if (!allowedDarkPill) {
                        return OcrMatchDecision.NoAction("missing_button_shape")
                    }
                    usedDarkOrBlendedSkipFallback = true
                    if (hasStrictTopCornerCountdown) {
                        usedStrictTopCornerCountdown = true
                    }
                }
            }

            CandidateKind.PLAIN_SKIP -> {
                if (candidate.bounds.bottom > context.screenHeight * TOP_ZONE_MAX_BOTTOM_RATIO) {
                    return OcrMatchDecision.NoAction("plain_skip_not_in_top_corner")
                }
                val hasExplicitContextEvidence = ocrAdDisclosure ||
                    context.hasAccessibilityAdEvidence ||
                    context.isAdActivity ||
                    hasDedicatedSplashPlainPromoCta
                if (!hasExplicitContextEvidence) {
                    return OcrMatchDecision.NoAction("missing_ad_evidence")
                }
                if (hasDedicatedSplashPlainPromoCta && !ocrAdDisclosure && !context.hasAccessibilityAdEvidence && !context.isAdActivity) {
                    usedSelfPromoCountdownCta = true
                }
                if (!hasStrongShape) {
                    val inStrictTopCorner = isInStrictBlendedTopCorner(
                        bounds = candidate.bounds,
                        screenWidth = context.screenWidth,
                        screenHeight = context.screenHeight
                    )
                    val disclosureFamilyCount =
                        (if (ocrDisclosureSignals.hasExplicitBadgeOrHeader) 1 else 0) +
                            (if (ocrDisclosureSignals.hasMotionAdPrompt) 1 else 0) +
                            (if (ocrDisclosureSignals.hasJumpDestinationDisclosure) 1 else 0)
                    val hasMultiSignalSplashContext =
                        (context.isAdActivity && (ocrAdDisclosure || context.hasAccessibilityAdEvidence)) ||
                            disclosureFamilyCount >= 2
                    val hasExplicitBadgeWithVisualOrSecondaryEvidence =
                        ocrDisclosureSignals.hasExplicitBadgeOrHeader &&
                            ((shape != null && shape.contrastRatio >= MIN_PLAIN_SKIP_VISUAL_CONTRAST_RATIO) ||
                                context.hasAccessibilityAdEvidence ||
                                hasBottomPromoCta)
                    val isIsolatedCorner = isIsolatedTopRightCorner(
                        resolved = resolved,
                        normalizedBlocks = normalizedBlocks,
                        screenWidth = context.screenWidth,
                        screenHeight = context.screenHeight
                    )
                    val hasAttributedAdBadgeInIsolatedTopCorner =
                        inStrictTopCorner &&
                            isIsolatedCorner &&
                            (ocrDisclosureSignals.hasAttributedAdNetworkOrBrandBadge ||
                                (ocrDisclosureSignals.hasExplicitBadgeOrHeader && isDedicatedSplash))
                    val hasJumpDisclosurePlainSkipEvidence =
                        ocrDisclosureSignals.hasJumpDestinationDisclosure &&
                            ((shape != null && shape.contrastRatio >= MIN_JUMP_DISCLOSURE_PLAIN_SKIP_CONTRAST_RATIO) ||
                                isDedicatedSplash ||
                                hasBottomPromoCta ||
                                isTopCenterOnly ||
                                isIsolatedCorner)
                    val allowedBlendedPlainSkip = (inStrictTopCorner || isTopCenterOnly) &&
                        !hasNormalAppNav &&
                        hasExplicitSkipWord(candidate.normalizedText) &&
                        (hasMultiSignalSplashContext ||
                            hasExplicitBadgeWithVisualOrSecondaryEvidence ||
                            hasAttributedAdBadgeInIsolatedTopCorner ||
                            hasJumpDisclosurePlainSkipEvidence)
                    if (!allowedBlendedPlainSkip) {
                        return OcrMatchDecision.NoAction("missing_button_shape")
                    }
                    usedBlendedPlainSkipFallback = true
                }
            }

            CandidateKind.BARE_COUNTDOWN -> {
                if (isBareSingleDigit) {
                    if (!isInStrictBareDigitZone(candidate.bounds, context.screenWidth, context.screenHeight)) {
                        return OcrMatchDecision.NoAction("bare_digit_not_in_strict_top_right")
                    }
                    if (shape == null || !shape.isStrongButtonShape || shape.shapeKind != ButtonShapeKind.CIRCLE) {
                        return OcrMatchDecision.NoAction("bare_digit_requires_strong_circle")
                    }
                    val circleBounds = shape.containerBounds
                    val isSplashCircleSize = circleBounds != null &&
                        circleBounds.isValid &&
                        circleBounds.width >= context.screenWidth * BARE_DIGIT_MIN_CONTAINER_WIDTH_RATIO &&
                        circleBounds.width <= context.screenWidth * BARE_DIGIT_MAX_CONTAINER_WIDTH_RATIO
                    if (!isSplashCircleSize) {
                        return OcrMatchDecision.NoAction("bare_digit_circle_size_invalid")
                    }
                    if (hasNormalAppNav) {
                        return OcrMatchDecision.NoAction("bare_digit_normal_app_ui_detected")
                    }
                    val hasProgressRingWithPromoCta = shape.hasProgressRing &&
                        hasBottomSplashPromoCta(
                            normalizedBlocks = normalizedBlocks,
                            excludedBlockIds = resolved.constituentBlockIds,
                            screenHeight = context.screenHeight
                        )
                    if (!hasAdEvidence && !hasProgressRingWithPromoCta) {
                        return OcrMatchDecision.NoAction("bare_digit_missing_ad_or_progress_ring_cta")
                    }
                    usedProgressRingPromoCta = hasProgressRingWithPromoCta
                } else {
                    if (!hasStrongShape) {
                        return OcrMatchDecision.NoAction("missing_button_shape")
                    }
                    val inTopRight = candidate.bounds.left >= context.screenWidth * BARE_COUNTDOWN_MIN_LEFT_RATIO &&
                        candidate.bounds.bottom <= context.screenHeight * BARE_COUNTDOWN_MAX_BOTTOM_RATIO
                    if (!inTopRight) {
                        return OcrMatchDecision.NoAction("bare_countdown_not_in_top_right")
                    }
                    if (!ocrAdDisclosure) {
                        return OcrMatchDecision.NoAction("bare_countdown_missing_ocr_ad_disclosure")
                    }
                }
            }

            CandidateKind.CUSTOM_SKIP -> {
                return OcrMatchDecision.NoAction("no_skip_candidate")
            }
        }

        // 7. Compute safe tap point (prefer validated button container center)
        val validatedContainer = shape?.containerBounds?.takeIf { container ->
            container.isValid &&
                isInsideScreen(container, context.screenWidth, context.screenHeight) &&
                container.width <= context.screenWidth * MAX_BUTTON_WIDTH_RATIO &&
                container.height <= context.screenHeight * MAX_BUTTON_HEIGHT_RATIO &&
                container.containsPoint(candidate.bounds.centerX, candidate.bounds.centerY)
        }

        val tapX = validatedContainer?.centerX ?: candidate.bounds.centerX
        val tapY = validatedContainer?.centerY ?: candidate.bounds.centerY

        // 8. Build privacy-safe rule label & evidence tags (never include raw OCR text)
        val ruleLabel = when (candidate.kind) {
            CandidateKind.EXPLICIT_AD_SKIP -> "OCR:跳过广告"
            CandidateKind.SKIP_WITH_COUNTDOWN -> "OCR:倒计时跳过"
            CandidateKind.PLAIN_SKIP -> "OCR:跳过"
            CandidateKind.BARE_COUNTDOWN -> "OCR:倒计时"
            CandidateKind.CUSTOM_SKIP -> "OCR:自定义跳过"
        }

        val evidenceTags = buildSet {
            add("kind:${candidate.kind.name.lowercase()}")
            if (candidate.hasCountdown) add("countdown")
            if (shape != null && shape.isStrongButtonShape) add("shape:${shape.shapeKind.name.lowercase()}")
            if (shape?.hasProgressRing == true) add("progress_ring")
            if (usedProgressRingPromoCta || usedSelfPromoCountdownCta) add("splash_promo_cta")
            if (usedDedicatedSplashCountdown) add("dedicated_splash_countdown")
            if (usedStrictTopCornerCountdown || hasStrictTopCornerCountdown) add("splash_corner_countdown")
            if (isTopCenterOnly) add("top_center_splash_skip")
            if (usedDarkOrBlendedSkipFallback) add("dark_or_blended_skip_countdown")
            if (usedBlendedPlainSkipFallback) add("blended_plain_skip")
            if (ocrAdDisclosure) add("ocr_ad_disclosure")
            if (hasCustomAdEvidence) add("custom_ad_evidence")
            if (context.hasAccessibilityAdEvidence) add("a11y_ad_evidence")
            if (context.isAdActivity) add("ad_activity")
            add(if (validatedContainer != null) "tap_container_center" else "tap_text_center")
        }

        return OcrMatchDecision.TapTarget(
            tapX = tapX,
            tapY = tapY,
            matchedBlockId = candidate.id,
            ruleLabel = ruleLabel,
            evidenceTags = evidenceTags,
            ruleSource = matchedSource(resolved.source, applicableCustomRules, normalizedBlocks, customEvidenceIds)
        )
    }

    private fun evaluateCustomSkip(
        context: OcrScreenContext,
        normalizedBlocks: List<NormalizedBlock>,
        applicableCustomRules: List<CustomOcrRule>,
        customEvidenceKeywordsLower: Set<String>
    ): OcrMatchDecision? {
        val customResolved = resolveCustomCandidates(
            normalizedBlocks = normalizedBlocks,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight,
            customRules = applicableCustomRules
        )
        if (customResolved.isEmpty()) return null

        if (hasOnboardingOrConsentUi(normalizedBlocks)) {
            return OcrMatchDecision.NoAction("onboarding_or_consent_ui_detected")
        }
        if (hasNormalAppNavigationUi(normalizedBlocks, context.screenWidth, context.screenHeight)) {
            return OcrMatchDecision.NoAction("normal_app_ui_detected")
        }
        if (hasAmbiguousMultipleCandidates(customResolved)) {
            return OcrMatchDecision.NoAction("ambiguous_multiple_candidates")
        }

        val resolved = customResolved.first()
        val candidate = resolved.candidate
        val shape = resolveShape(context, resolved)

        if (isDangerouslyCloseToCommercialText(
                resolved = resolved,
                shape = shape,
                normalizedBlocks = normalizedBlocks,
                screenWidth = context.screenWidth,
                screenHeight = context.screenHeight
            )
        ) {
            return OcrMatchDecision.NoAction("dangerous_adjacent_commercial_text")
        }

        val ocrDisclosureSignals = inspectOcrAdDisclosure(
            normalizedBlocks = normalizedBlocks,
            excludedBlockIds = resolved.constituentBlockIds,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight
        )
        val customEvidenceIds = findCustomAdEvidenceBlockIds(
            normalizedBlocks = normalizedBlocks,
            excludedBlockIds = resolved.constituentBlockIds,
            screenWidth = context.screenWidth,
            screenHeight = context.screenHeight,
            customEvidenceKeywordsLower = customEvidenceKeywordsLower
        )
        val hasCustomAdEvidence = customEvidenceIds.isNotEmpty()
        val hasBottomPromoCta = hasBottomSplashPromoCta(
            normalizedBlocks = normalizedBlocks,
            excludedBlockIds = resolved.constituentBlockIds,
            screenHeight = context.screenHeight
        )
        val isDedicatedSplash = isDedicatedSplashActivity(context.activityName)
        val hasAnyAdEvidence = ocrDisclosureSignals.hasAnyDisclosure ||
            hasCustomAdEvidence ||
            context.hasAccessibilityAdEvidence ||
            context.isAdActivity ||
            isDedicatedSplash ||
            hasBottomPromoCta

        if (!hasAnyAdEvidence) {
            return OcrMatchDecision.NoAction("missing_ad_evidence")
        }

        val validatedContainer = shape?.takeIf { it.isStrongButtonShape }?.containerBounds?.takeIf { container ->
            container.isValid &&
                isInsideScreen(container, context.screenWidth, context.screenHeight) &&
                container.width <= context.screenWidth * CUSTOM_MAX_BUTTON_WIDTH_RATIO &&
                container.height <= context.screenHeight * CUSTOM_MAX_BUTTON_HEIGHT_RATIO &&
                container.containsPoint(candidate.bounds.centerX, candidate.bounds.centerY)
        }
        val tapX = validatedContainer?.centerX ?: candidate.bounds.centerX
        val tapY = validatedContainer?.centerY ?: candidate.bounds.centerY

        val evidenceTags = buildSet {
            add("kind:custom_skip")
            add("custom_skip_rule")
            resolved.matchedRegionHint?.let { add("region:${it.wireValue}") }
            if (candidate.hasCountdown) add("countdown")
            if (shape != null && shape.isStrongButtonShape) add("shape:${shape.shapeKind.name.lowercase()}")
            if (ocrDisclosureSignals.hasAnyDisclosure) add("ocr_ad_disclosure")
            if (hasCustomAdEvidence) add("custom_ad_evidence")
            if (context.hasAccessibilityAdEvidence) add("a11y_ad_evidence")
            if (context.isAdActivity) add("ad_activity")
            if (isDedicatedSplash) add("dedicated_splash")
            if (hasBottomPromoCta) add("splash_promo_cta")
            add(if (validatedContainer != null) "tap_container_center" else "tap_text_center")
        }

        return OcrMatchDecision.TapTarget(
            tapX = tapX,
            tapY = tapY,
            matchedBlockId = candidate.id,
            ruleLabel = "OCR:自定义跳过",
            evidenceTags = evidenceTags,
            ruleSource = matchedSource(
                if (ocrDisclosureSignals.hasAnyDisclosure || context.hasAccessibilityAdEvidence ||
                    context.isAdActivity || isDedicatedSplash || hasBottomPromoCta) resolved.source.with(RuleSource.BUILTIN)
                else resolved.source,
                applicableCustomRules, normalizedBlocks, customEvidenceIds
            )
        )
    }

    private fun CustomOcrRule.source() =
        if (origin == CustomOcrRuleOrigin.EXTERNAL) RuleSource.EXTERNAL else RuleSource.LOCAL

    private fun matchedSource(
        primary: RuleSource, rules: List<CustomOcrRule>, blocks: List<NormalizedBlock>, evidenceIds: Set<Int>
    ): RuleSource {
        if (evidenceIds.isEmpty()) return primary
        val words = blocks.filter { it.block.id in evidenceIds }.map { it.compact.lowercase(Locale.ROOT) }
        return rules.fold(primary) { source, rule ->
            if (rule.adEvidenceKeywords.any { kw -> words.any { kw.replace(" ", "").lowercase(Locale.ROOT) in it } })
                source.with(rule.source()) else source
        }
    }

    private fun applicableCustomRules(
        customOcrRules: List<CustomOcrRule>,
        packageName: String
    ): List<CustomOcrRule> {
        if (customOcrRules.isEmpty()) return emptyList()
        val normalizedPkg = packageName.trim()
        if (normalizedPkg.isNotEmpty() && ExternalRuleParserAndValidator.isProtectedPackage(normalizedPkg)) {
            return emptyList()
        }
        return customOcrRules.mapNotNull { rule ->
            if (!rule.enabled) return@mapNotNull null
            val scopeMatches = rule.isGlobal || rule.packageName?.trim() == normalizedPkg
            if (!scopeMatches) return@mapNotNull null
            OcrCustomRuleValidator.sanitizeRule(rule, EXCLUDED_PHRASES)
        }
    }

    private fun collectCustomAdEvidenceKeywords(rules: List<CustomOcrRule>): Set<String> {
        if (rules.isEmpty()) return emptySet()
        val result = LinkedHashSet<String>()
        for (rule in rules) {
            for (kw in rule.adEvidenceKeywords) {
                val compactLower = kw.replace(" ", "").lowercase(Locale.ROOT)
                if (compactLower.isNotEmpty()) {
                    result.add(compactLower)
                }
            }
        }
        return result
    }

    private fun resolveCustomCandidates(
        normalizedBlocks: List<NormalizedBlock>,
        screenWidth: Int,
        screenHeight: Int,
        customRules: List<CustomOcrRule>
    ): List<ResolvedCandidate> {
        if (screenWidth < MIN_SCREEN_WIDTH || screenHeight < MIN_SCREEN_HEIGHT || normalizedBlocks.isEmpty()) {
            return emptyList()
        }
        val skipEntries = ArrayList<Triple<String, OcrRegionHint, RuleSource>>()
        for (rule in customRules) {
            for (kw in rule.skipKeywords) {
                val compactLower = kw.replace(" ", "").lowercase(Locale.ROOT)
                if (compactLower.isNotEmpty()) {
                    skipEntries.add(Triple(compactLower, rule.regionHint, rule.source()))
                }
            }
        }
        if (skipEntries.isEmpty()) return emptyList()

        val sorted = normalizedBlocks.sortedWith(
            compareBy<NormalizedBlock> { it.block.bounds.top }
                .thenBy { it.block.bounds.left }
                .thenBy { it.block.id }
        )

        val results = ArrayList<ResolvedCandidate>()
        val seenPrimaryIds = HashSet<Int>()

        for (item in sorted) {
            if (item.block.id in seenPrimaryIds) continue
            val bounds = item.block.bounds
            if (!isValidCustomCandidateBounds(bounds, screenWidth, screenHeight)) continue
            if (containsExcludedPhrase(item.normalized) || containsExcludedPhrase(item.compact)) continue
            if (containsCommercialDangerPhrase(item.compact, item.normalized)) continue

            val stripped = stripCustomSkipDecorations(item.normalized)
            val coreLower = stripped.coreCompactLower
            if (coreLower.isEmpty()) continue

            val matched = skipEntries.firstOrNull { (kwLower, hint) ->
                kwLower == coreLower && isInCustomRegion(bounds, screenWidth, screenHeight, hint)
            } ?: continue
            if (hasUnseparatedSkip(item.block)) continue
            val matchedRegion = matched.second

            var finalBounds = bounds
            var hasCountdown = stripped.hadCountdown
            val constituentIds = LinkedHashSet<Int>().apply { add(item.block.id) }

            // Optional adjacent same-row countdown token (e.g. "直接进入" + "3s" or "3s" + "直接进入")
            if (!hasCountdown) {
                var bestCountdown: NormalizedBlock? = null
                var bestGap = Int.MAX_VALUE
                for (other in sorted) {
                    if (other.block.id == item.block.id) continue
                    if (!isMergeableCountdownToken(other.compact)) continue
                    if (!isCompactTokenBounds(other.block.bounds, screenWidth, screenHeight)) continue
                    val leftRect: OcrRect
                    val rightRect: OcrRect
                    if (other.block.bounds.left >= bounds.left) {
                        leftRect = bounds
                        rightRect = other.block.bounds
                    } else {
                        leftRect = other.block.bounds
                        rightRect = bounds
                    }
                    if (!isAdjacentSameRow(leftRect, rightRect, screenWidth, screenHeight)) continue
                    val gap = rightRect.left - leftRect.right
                    val union = bounds.union(other.block.bounds)
                    if (gap < bestGap &&
                        isValidCustomCandidateBounds(union, screenWidth, screenHeight) &&
                        isInCustomRegion(union, screenWidth, screenHeight, matchedRegion)
                    ) {
                        bestGap = gap
                        bestCountdown = other
                    }
                }
                if (bestCountdown != null) {
                    finalBounds = bounds.union(bestCountdown.block.bounds)
                    constituentIds.add(bestCountdown.block.id)
                    hasCountdown = true
                }
            }

            if (formsExcludedPhraseWithNeighbor(finalBounds, item.compact, sorted, constituentIds, screenWidth)) {
                continue
            }

            seenPrimaryIds.add(item.block.id)
            results.add(
                ResolvedCandidate(
                    candidate = SkipCandidate(
                        id = item.block.id,
                        normalizedText = item.normalized,
                        bounds = finalBounds,
                        kind = CandidateKind.CUSTOM_SKIP,
                        hasCountdown = hasCountdown
                    ),
                    constituentBlockIds = constituentIds,
                    matchedRegionHint = matchedRegion,
                    source = matched.third
                )
            )
        }

        return if (results.size > 1) {
            subsumeOverlappingCandidates(results, screenWidth, screenHeight)
        } else {
            results
        }
    }

    private data class StrippedCustomCore(
        val coreCompactLower: String,
        val hadCountdown: Boolean
    )

    private fun stripCustomSkipDecorations(normalized: String): StrippedCustomCore {
        var text = stripOutlineArcPunctuation(normalized)
        var hadCountdown = false

        val leadMatch = CUSTOM_LEADING_COUNTDOWN_REGEX.find(text)
        if (leadMatch != null && leadMatch.value.length < text.length) {
            text = text.substring(leadMatch.value.length)
            hadCountdown = true
        }
        val trailMatch = CUSTOM_TRAILING_COUNTDOWN_REGEX.find(text)
        if (trailMatch != null && trailMatch.value.length < text.length) {
            text = text.substring(0, text.length - trailMatch.value.length)
            hadCountdown = true
        }

        text = stripOutlineArcPunctuation(text)
        val compactLower = text.replace(" ", "").lowercase(Locale.ROOT)
        return StrippedCustomCore(compactLower, hadCountdown)
    }

    private fun isValidCustomCandidateBounds(bounds: OcrRect, screenWidth: Int, screenHeight: Int): Boolean {
        return bounds.isValid &&
            isInsideScreen(bounds, screenWidth, screenHeight) &&
            bounds.width >= MIN_CANDIDATE_WIDTH &&
            bounds.height >= MIN_TOKEN_HEIGHT &&
            bounds.width <= screenWidth * CUSTOM_MAX_BUTTON_WIDTH_RATIO &&
            bounds.height <= screenHeight * CUSTOM_MAX_BUTTON_HEIGHT_RATIO
    }

    private fun isInCustomRegion(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int,
        regionHint: OcrRegionHint
    ): Boolean {
        if (!bounds.isValid || !isInsideScreen(bounds, screenWidth, screenHeight)) return false
        return when (regionHint) {
            OcrRegionHint.ANY_TOP ->
                bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
                    bounds.bottom <= screenHeight * CUSTOM_TOP_ZONE_MAX_BOTTOM_RATIO

            OcrRegionHint.TOP_RIGHT ->
                bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
                    bounds.bottom <= screenHeight * CUSTOM_TOP_ZONE_MAX_BOTTOM_RATIO &&
                    bounds.left >= screenWidth * TOP_RIGHT_MIN_LEFT_RATIO

            OcrRegionHint.TOP_CENTER ->
                bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
                    bounds.bottom <= screenHeight * CUSTOM_TOP_CENTER_MAX_BOTTOM_RATIO &&
                    bounds.left >= screenWidth * CUSTOM_TOP_CENTER_MIN_LEFT_RATIO &&
                    bounds.right <= screenWidth * CUSTOM_TOP_CENTER_MAX_RIGHT_RATIO

            OcrRegionHint.TOP_LEFT ->
                bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
                    bounds.bottom <= screenHeight * CUSTOM_TOP_ZONE_MAX_BOTTOM_RATIO &&
                    bounds.right <= screenWidth * CUSTOM_TOP_LEFT_MAX_RIGHT_RATIO

            OcrRegionHint.BOTTOM_RIGHT ->
                bounds.top >= screenHeight * CUSTOM_BOTTOM_RIGHT_MIN_TOP_RATIO &&
                    bounds.bottom <= screenHeight * BOTTOM_RIGHT_MAX_BOTTOM_RATIO &&
                    bounds.left >= screenWidth * CUSTOM_BOTTOM_RIGHT_MIN_LEFT_RATIO
        }
    }

    private fun findCustomAdEvidenceBlockIds(
        normalizedBlocks: List<NormalizedBlock>,
        excludedBlockIds: Set<Int>,
        screenWidth: Int,
        screenHeight: Int,
        customEvidenceKeywordsLower: Set<String>
    ): Set<Int> {
        if (customEvidenceKeywordsLower.isEmpty()) return emptySet()
        // A crop may recognize only part of the same button under another ID.
        val targets = normalizedBlocks.filter { it.block.id in excludedBlockIds }
        val matched = LinkedHashSet<Int>()
        for (item in normalizedBlocks) {
            if (item.block.id in excludedBlockIds) continue
            if (!item.block.bounds.isValid || !isInsideScreen(item.block.bounds, screenWidth, screenHeight)) continue
            if (isAntiAdPhrase(item.compact)) continue
            val compactLower = item.compact.lowercase(Locale.ROOT)
            if (customEvidenceKeywordsLower.any { compactLower.contains(it) } &&
                targets.none { it.block.bounds.intersects(item.block.bounds) }
            ) {
                matched.add(item.block.id)
            }
        }
        return matched
    }

    private fun collectMatchedAdEvidenceBlockIds(
        normalizedBlocks: List<NormalizedBlock>,
        excludedBlockIds: Set<Int>,
        screenWidth: Int,
        screenHeight: Int,
        customEvidenceKeywordsLower: Set<String>
    ): Set<Int> {
        val matched = LinkedHashSet<Int>()
        matched.addAll(
            findCustomAdEvidenceBlockIds(
                normalizedBlocks = normalizedBlocks,
                excludedBlockIds = excludedBlockIds,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                customEvidenceKeywordsLower = customEvidenceKeywordsLower
            )
        )
        val minPromoTop = screenHeight * SPLASH_PROMO_CTA_MIN_TOP_RATIO
        for (item in normalizedBlocks) {
            if (item.block.id in excludedBlockIds) continue
            if (!item.block.bounds.isValid || !isInsideScreen(item.block.bounds, screenWidth, screenHeight)) continue
            if (isAntiAdPhrase(item.compact)) continue

            val isJumpDest = JUMP_DESTINATION_DISCLOSURE_MARKERS.any { marker ->
                item.compact.contains(marker, ignoreCase = true) ||
                    item.normalized.contains(marker, ignoreCase = true)
            } ||
                (item.compact.contains("官方旗舰店") &&
                    (item.compact.contains("跳转") ||
                        item.compact.contains("前往") ||
                        item.compact.contains("点击"))) ||
                (item.compact.contains("跳转至") &&
                    (item.compact.contains("旗舰店") ||
                        item.compact.contains("专营店") ||
                        item.compact.contains("店铺")))
            val isExplicitEnglishAdBadge =
                item.compact in EXPLICIT_ENGLISH_AD_BADGE_CASE_SENSITIVE ||
                    item.normalized in EXPLICIT_ENGLISH_AD_BADGE_CASE_SENSITIVE ||
                    item.compact.equals("sponsored", ignoreCase = true) ||
                    item.compact.equals("advertisement", ignoreCase = true)
            val isCompoundAdBadge = item.compact.length <= COMPOUND_AD_BADGE_MAX_LEN &&
                (item.compact.startsWith("广告") || item.compact.endsWith("广告"))
            val isExplicitBadge = EXPLICIT_AD_BADGE_OR_HEADER_MARKERS.any { marker ->
                item.compact.contains(marker, ignoreCase = true) ||
                    item.normalized.contains(marker, ignoreCase = true)
            } ||
                WIFI_PRELOAD_REGEX.containsMatchIn(item.compact) ||
                SHORT_AD_BADGE_REGEX.matches(item.compact) ||
                isCompoundAdBadge ||
                isExplicitEnglishAdBadge ||
                (item.compact.length <= 8 && item.compact.contains("广告"))
            val isMotionCue = MOTION_AD_CUES.any { item.compact.contains(it) } ||
                SWIPE_UP_OCR_REGEX.containsMatchIn(item.compact)
            val isPromoCta = item.block.bounds.top >= minPromoTop &&
                SPLASH_PROMO_CTA_MARKERS.any { item.compact.contains(it) }

            if (isJumpDest || isExplicitBadge || isMotionCue || isPromoCta) {
                matched.add(item.block.id)
            }
        }
        return matched
    }

    private fun toNormalizedBlocks(textBlocks: List<OcrTextBlock>): List<NormalizedBlock> {
        return textBlocks.mapNotNull { block ->
            val normalized = normalizeText(block.text)
            if (normalized.isEmpty() || !block.bounds.isValid) {
                null
            } else {
                NormalizedBlock(
                    block = block,
                    normalized = normalized,
                    compact = normalized.replace(" ", "")
                )
            }
        }
    }

    private fun mapDiagnosisMessages(decision: OcrMatchDecision): Pair<String, String> {
        return when (decision) {
            is OcrMatchDecision.TapTarget ->
                "已识别到可安全跳过的开屏按钮（${decision.ruleLabel}）" to
                    "当前规则已可命中该画面，无需额外添加。"

            is OcrMatchDecision.NoAction -> when (decision.reason) {
                "invalid_screen_size" ->
                    "图片尺寸过小，无法完成开屏识别" to
                        "请使用完整的手机全屏开屏截图重试。"

                "empty_ocr_blocks", "empty_ocr_text" ->
                    "画面中未识别到有效文字" to
                        "该开屏可能是纯图形按钮或图片较模糊，建议截取清晰的全屏开屏画面重试。"

                "protected_accessibility_node", "protected_ui_detected" ->
                    "检测到支付、登录、权限或敏感确认界面，已触发安全拦截" to
                        "为防止误点风险，此类受保护界面始终禁止自动跳过。"

                "protected_package" ->
                    "该应用属于系统、支付、银行或核心通讯等受保护应用，禁止自动跳过" to
                        "受保护应用不允许配置自定义 OCR 规则，以保障账号与资金安全。"

                "normal_app_ui_detected",
                "top_center_normal_app_ui_detected",
                "bare_digit_normal_app_ui_detected" ->
                    "检测到常规应用导航栏或搜索栏，判定为正常页面而非开屏广告" to
                        "请确认截图为真正的全屏开屏广告，而非应用首页或内容页。"

                "onboarding_or_consent_ui_detected" ->
                    "检测到欢迎引导或隐私协议页面，已触发安全拦截" to
                        "新手引导与用户协议页面禁止自动点击，避免误同意条款。"

                "no_skip_candidate" ->
                    "未识别到内置的“跳过”类按钮文字" to
                        "可点选图中角落里的跳过按钮文字，将其添加为“自定义跳过词”。"

                "ambiguous_multiple_candidates" ->
                    "画面中同时出现多个疑似跳过候选，为防误点已放弃操作" to
                        "建议在自定义规则中指定更精确的跳过词和位置区域，避免多处同时命中。"

                "dangerous_adjacent_commercial_text" ->
                    "跳过按钮紧邻开通会员、下载或购买等商业诱导文字，已触发防误点拦截" to
                        "该区域存在误触付费或下载风险，系统已自动阻止点击。"

                "missing_ad_evidence",
                "bare_countdown_missing_ocr_ad_disclosure",
                "bare_digit_missing_ad_or_progress_ring_cta",
                "insufficient_evidence_explicit_ad_skip" ->
                    "已找到跳过按钮，但画面缺少明确的广告特征证据，为防误点未执行跳过" to
                        "可点选图中的广告标识或推广提示文字，将其添加为“广告特征词”。"

                "missing_button_shape",
                "bare_digit_requires_strong_circle",
                "bare_digit_circle_size_invalid" ->
                    "已找到跳过文字，但按钮轮廓对比度较弱且缺少足够辅助证据" to
                        "可将该按钮文字添加为自定义跳过词，或补充图中的广告特征词提高识别率。"

                "plain_skip_not_in_top_corner",
                "bare_countdown_not_in_top_right",
                "bare_digit_not_in_strict_top_right" ->
                    "跳过按钮不在默认顶部角落区域，内置规则未放行" to
                        "可点选该按钮文字添加自定义跳过词，并选择对应的位置区域（如右下角）。"

                "miniprogram_no_eligible_blocks",
                "miniprogram_no_skip_candidate",
                "miniprogram_ambiguous_multiple_candidates",
                "miniprogram_missing_ad_badge",
                "miniprogram_missing_countdown",
                "miniprogram_countdown_too_short",
                "miniprogram_countdown_out_of_range",
                "miniprogram_tap_out_of_top_left_zone" ->
                    "小程序开屏需同时满足左上角跳过按钮、独立“广告”标识及 2 秒以上倒计时" to
                        "当前画面未同时满足上述安全条件，暂不执行跳过。"

                else ->
                    "未满足安全跳过条件（${decision.reason}）" to
                        "可尝试点选图中的跳过按钮或广告标识文字补充自定义规则。"
            }
        }
    }

    private fun evaluateMiniProgram(
        context: OcrScreenContext,
        normalizedBlocks: List<NormalizedBlock>
    ): OcrMatchDecision {
        val screenWidth = context.screenWidth
        val screenHeight = context.screenHeight

        // Hard-exclude any block inside the top-right mini-program exit capsule zone or matching
        // host capsule words so they can never be selected as candidates or evidence.
        val eligibleBlocks = normalizedBlocks.filter { item ->
            item.block.bounds.isValid &&
                !isInMiniProgramCapsuleZone(item.block.bounds, screenWidth, screenHeight) &&
                !containsMiniProgramCapsuleWord(item.compact, item.normalized)
        }
        if (eligibleBlocks.isEmpty()) {
            return OcrMatchDecision.NoAction("miniprogram_no_eligible_blocks")
        }

        val resolvedCandidates = resolveMiniProgramCandidates(
            eligibleBlocks = eligibleBlocks,
            allNormalizedBlocks = normalizedBlocks,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        )
        if (resolvedCandidates.isEmpty()) {
            return OcrMatchDecision.NoAction("miniprogram_no_skip_candidate")
        }
        if (hasAmbiguousMultipleCandidates(resolvedCandidates)) {
            return OcrMatchDecision.NoAction("miniprogram_ambiguous_multiple_candidates")
        }

        val resolved = resolvedCandidates.first()
        val candidate = resolved.candidate
        val shape = resolveShape(context, resolved)

        if (isDangerouslyCloseToCommercialText(
                resolved = resolved,
                shape = shape,
                normalizedBlocks = normalizedBlocks,
                screenWidth = screenWidth,
                screenHeight = screenHeight
            )
        ) {
            return OcrMatchDecision.NoAction("dangerous_adjacent_commercial_text")
        }

        // Evidence 2: require an explicit independent "广告" badge in the same top-left header cluster.
        val independentAdBadge = eligibleBlocks.firstOrNull { item ->
            item.block.id !in resolved.constituentBlockIds &&
                isInMiniProgramTopLeftZone(item.block.bounds, screenWidth, screenHeight) &&
                isInSameMiniProgramHeaderCluster(candidate.bounds, item.block.bounds, screenWidth, screenHeight) &&
                isMiniProgramIndependentAdBadge(item.compact, item.normalized)
        } ?: return OcrMatchDecision.NoAction("miniprogram_missing_ad_badge")

        // Evidence 3: require a valid adjacent short countdown with remaining seconds >= 2 (2..9s).
        val candidateCountdownNumbers = extractCountdownNumbers(candidate.normalizedText)
        val hasValidCountdown = if (candidateCountdownNumbers.isNotEmpty()) {
            when {
                candidateCountdownNumbers.any { it < MINI_PROGRAM_MIN_COUNTDOWN_SECONDS } -> {
                    return OcrMatchDecision.NoAction("miniprogram_countdown_too_short")
                }

                candidateCountdownNumbers.any { it in MINI_PROGRAM_MIN_COUNTDOWN_SECONDS..MINI_PROGRAM_MAX_COUNTDOWN_SECONDS } -> {
                    true
                }

                else -> {
                    return OcrMatchDecision.NoAction("miniprogram_countdown_out_of_range")
                }
            }
        } else {
            val adjacentNumbers = eligibleBlocks
                .asSequence()
                .filter { item ->
                    item.block.id !in resolved.constituentBlockIds &&
                        isInMiniProgramTopLeftZone(item.block.bounds, screenWidth, screenHeight) &&
                        isInSameMiniProgramHeaderCluster(candidate.bounds, item.block.bounds, screenWidth, screenHeight) &&
                        isMiniProgramCountdownCarrier(item.compact, item.normalized)
                }
                .flatMap { item -> extractCountdownNumbers(item.normalized).asSequence() }
                .toList()

            when {
                adjacentNumbers.isEmpty() -> {
                    return OcrMatchDecision.NoAction("miniprogram_missing_countdown")
                }

                adjacentNumbers.any { it in MINI_PROGRAM_MIN_COUNTDOWN_SECONDS..MINI_PROGRAM_MAX_COUNTDOWN_SECONDS } -> {
                    true
                }

                adjacentNumbers.any { it < MINI_PROGRAM_MIN_COUNTDOWN_SECONDS } -> {
                    return OcrMatchDecision.NoAction("miniprogram_countdown_too_short")
                }

                else -> {
                    return OcrMatchDecision.NoAction("miniprogram_countdown_out_of_range")
                }
            }
        }

        if (!hasValidCountdown) {
            return OcrMatchDecision.NoAction("miniprogram_missing_countdown")
        }

        // Compute safe tap point strictly inside top-left ad exit zone without overlapping the ad badge.
        val validatedContainer = shape?.containerBounds?.takeIf { container ->
            container.isValid &&
                isInMiniProgramTopLeftZone(container, screenWidth, screenHeight) &&
                !isInMiniProgramCapsuleZone(container, screenWidth, screenHeight) &&
                container.width <= screenWidth * MAX_BUTTON_WIDTH_RATIO &&
                container.height <= screenHeight * MAX_BUTTON_HEIGHT_RATIO &&
                container.containsPoint(candidate.bounds.centerX, candidate.bounds.centerY) &&
                !container.intersects(independentAdBadge.block.bounds)
        }

        val tapX = validatedContainer?.centerX ?: candidate.bounds.centerX
        val tapY = validatedContainer?.centerY ?: candidate.bounds.centerY

        if (tapX > (screenWidth * MINI_PROGRAM_TOP_LEFT_MAX_RIGHT_RATIO).toInt() ||
            (tapX >= (screenWidth * MINI_PROGRAM_CAPSULE_MIN_LEFT_RATIO).toInt() &&
                tapY <= (screenHeight * MINI_PROGRAM_CAPSULE_MAX_TOP_RATIO).toInt())
        ) {
            return OcrMatchDecision.NoAction("miniprogram_tap_out_of_top_left_zone")
        }

        val evidenceTags = buildSet {
            add("miniprogram_host")
            add("top_left_ad_exit")
            add("independent_ad_badge")
            add("countdown_ge_2s")
            add("kind:${candidate.kind.name.lowercase()}")
            if (shape != null && shape.isStrongButtonShape) add("shape:${shape.shapeKind.name.lowercase()}")
            add(if (validatedContainer != null) "tap_container_center" else "tap_text_center")
        }

        return OcrMatchDecision.TapTarget(
            tapX = tapX,
            tapY = tapY,
            matchedBlockId = candidate.id,
            ruleLabel = "OCR:小程序广告跳过",
            evidenceTags = evidenceTags
        )
    }

    private fun resolveMiniProgramCandidates(
        eligibleBlocks: List<NormalizedBlock>,
        allNormalizedBlocks: List<NormalizedBlock>,
        screenWidth: Int,
        screenHeight: Int
    ): List<ResolvedCandidate> {
        val topLeftSorted = eligibleBlocks
            .filter { isInMiniProgramTopLeftZone(it.block.bounds, screenWidth, screenHeight) }
            .sortedWith(
                compareBy<NormalizedBlock> { it.block.bounds.top }
                    .thenBy { it.block.bounds.left }
                    .thenBy { it.block.id }
            )
        if (topLeftSorted.isEmpty()) return emptyList()

        val consumedIds = HashSet<Int>()
        val results = ArrayList<ResolvedCandidate>()

        // Pass 1: merge closely adjacent same-row skip/close + countdown tokens in top-left zone.
        for (i in topLeftSorted.indices) {
            val left = topLeftSorted[i]
            if (left.block.id in consumedIds) continue
            if (!isCompactTokenBounds(left.block.bounds, screenWidth, screenHeight)) continue

            val leftIsSkipWord = isMergeableSkipWord(left.compact)
            val leftIsCountdown = isMiniProgramMergeableCountdownToken(left.compact)
            if (!leftIsSkipWord && !leftIsCountdown) continue

            var bestPartner: NormalizedBlock? = null
            var bestSeparator: NormalizedBlock? = null
            var bestGap = Int.MAX_VALUE

            for (j in topLeftSorted.indices) {
                if (i == j) continue
                val right = topLeftSorted[j]
                if (right.block.id in consumedIds) continue
                if (!isCompactTokenBounds(right.block.bounds, screenWidth, screenHeight)) continue
                if (right.block.bounds.left < left.block.bounds.left) continue

                val compatiblePair = (leftIsSkipWord && isMiniProgramMergeableCountdownToken(right.compact)) ||
                    (leftIsCountdown && isMergeableSkipWord(right.compact))
                if (!compatiblePair) continue

                val gap = right.block.bounds.left - left.block.bounds.right
                if (!isAdjacentSameRow(left.block.bounds, right.block.bounds, screenWidth, screenHeight)) {
                    continue
                }

                val between = topLeftSorted.filter { mid ->
                    mid.block.id != left.block.id &&
                        mid.block.id != right.block.id &&
                        mid.block.bounds.left >= left.block.bounds.right - 6 &&
                        mid.block.bounds.right <= right.block.bounds.left + 6 &&
                        isSameHorizontalBand(left.block.bounds, mid.block.bounds)
                }
                if (between.any { !isSeparatorToken(it.compact) }) continue

                if (gap < bestGap) {
                    bestGap = gap
                    bestPartner = right
                    bestSeparator = between.firstOrNull()
                }
            }

            if (bestPartner != null) {
                val leftClean = left.normalized.trim('|', '·', '/', ':', '-', '—', ' ')
                val rightClean = bestPartner.normalized.trim('|', '·', '/', ':', '-', '—', ' ')
                val combinedNormalized = normalizeText("$leftClean $rightClean")
                val combinedCompact = combinedNormalized.replace(" ", "")
                val classification = classifyMiniProgramCandidate(combinedNormalized, combinedCompact)
                val unionBounds = left.block.bounds.union(bestPartner.block.bounds)
                val pairIds = setOf(left.block.id, bestPartner.block.id)
                if (classification != null &&
                    isValidCandidateBounds(unionBounds, screenWidth, screenHeight) &&
                    isInMiniProgramTopLeftZone(unionBounds, screenWidth, screenHeight) &&
                    !formsMiniProgramExcludedPhraseWithNeighbor(
                        bounds = unionBounds,
                        compact = combinedCompact,
                        allBlocks = allNormalizedBlocks,
                        selfIds = pairIds,
                        screenWidth = screenWidth
                    )
                ) {
                    val primary = if (isMergeableSkipWord(left.compact)) left else bestPartner
                    val ids = buildSet {
                        add(left.block.id)
                        add(bestPartner.block.id)
                        if (bestSeparator != null) add(bestSeparator.block.id)
                    }
                    consumedIds.addAll(ids)
                    results.add(
                        ResolvedCandidate(
                            candidate = SkipCandidate(
                                id = primary.block.id,
                                normalizedText = combinedNormalized,
                                bounds = unionBounds,
                                kind = classification.kind,
                                hasCountdown = classification.hasCountdown
                            ),
                            constituentBlockIds = ids
                        )
                    )
                }
            }
        }

        // Pass 2: evaluate remaining single blocks in top-left zone.
        for (item in topLeftSorted) {
            if (item.block.id in consumedIds) continue
            val bounds = item.block.bounds
            if (!isValidCandidateBounds(bounds, screenWidth, screenHeight)) continue
            if (!isInMiniProgramTopLeftZone(bounds, screenWidth, screenHeight)) continue

            val classification = classifyMiniProgramCandidate(item.normalized, item.compact) ?: continue
            if (formsMiniProgramExcludedPhraseWithNeighbor(
                    bounds = bounds,
                    compact = item.compact,
                    allBlocks = allNormalizedBlocks,
                    selfIds = setOf(item.block.id),
                    screenWidth = screenWidth
                )
            ) {
                continue
            }

            results.add(
                ResolvedCandidate(
                    candidate = SkipCandidate(
                        id = item.block.id,
                        normalizedText = item.normalized,
                        bounds = bounds,
                        kind = classification.kind,
                        hasCountdown = classification.hasCountdown
                    ),
                    constituentBlockIds = setOf(item.block.id)
                )
            )
        }

        return results
    }

    private fun classifyMiniProgramCandidate(
        normalized: String,
        compact: String
    ): Classification? {
        if (normalized.isEmpty() || normalized.length > MAX_CANDIDATE_TEXT_LEN) return null
        if (containsExcludedPhrase(normalized) || containsExcludedPhrase(compact)) return null
        if (containsMiniProgramCapsuleWord(compact, normalized)) return null

        val cleanNormalized = stripOutlineArcPunctuation(normalized)
        val cleanCompact = cleanNormalized.replace(" ", "")
        if (cleanNormalized.isEmpty()) return null

        if (MINI_PROGRAM_EXPLICIT_AD_SKIP_REGEX.matches(cleanNormalized) ||
            MINI_PROGRAM_EXPLICIT_AD_SKIP_REGEX.matches(cleanCompact)
        ) {
            return Classification(CandidateKind.EXPLICIT_AD_SKIP, DIGIT_REGEX.containsMatchIn(cleanCompact))
        }

        if (MINI_PROGRAM_SKIP_WITH_COUNTDOWN_REGEX.matches(cleanNormalized) ||
            MINI_PROGRAM_SKIP_WITH_COUNTDOWN_REGEX.matches(cleanCompact)
        ) {
            return Classification(CandidateKind.SKIP_WITH_COUNTDOWN, hasCountdown = true)
        }

        if (MINI_PROGRAM_PLAIN_SKIP_OR_CLOSE_REGEX.matches(cleanNormalized)) {
            return Classification(CandidateKind.PLAIN_SKIP, hasCountdown = false)
        }

        return null
    }

    private fun isInMiniProgramCapsuleZone(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return bounds.left >= screenWidth * MINI_PROGRAM_CAPSULE_MIN_LEFT_RATIO &&
            bounds.top <= screenHeight * MINI_PROGRAM_CAPSULE_MAX_TOP_RATIO
    }

    private fun isInMiniProgramTopLeftZone(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return bounds.isValid &&
            isInsideScreen(bounds, screenWidth, screenHeight) &&
            bounds.right <= screenWidth * MINI_PROGRAM_TOP_LEFT_MAX_RIGHT_RATIO &&
            bounds.top >= screenHeight * MINI_PROGRAM_TOP_LEFT_MIN_TOP_RATIO &&
            bounds.bottom <= screenHeight * MINI_PROGRAM_TOP_LEFT_MAX_BOTTOM_RATIO
    }

    private fun isInSameMiniProgramHeaderCluster(
        candidateBounds: OcrRect,
        otherBounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val verticalDelta = abs(candidateBounds.centerY - otherBounds.centerY)
        if (verticalDelta > screenHeight * MINI_PROGRAM_CLUSTER_MAX_DY_RATIO) {
            return false
        }
        val horizontalGap = maxOf(
            0,
            maxOf(otherBounds.left - candidateBounds.right, candidateBounds.left - otherBounds.right)
        )
        return horizontalGap <= screenWidth * MINI_PROGRAM_CLUSTER_MAX_DX_RATIO
    }

    private fun isMiniProgramIndependentAdBadge(compact: String, normalized: String): Boolean {
        if (compact.isEmpty() || compact.length > MINI_PROGRAM_AD_BADGE_MAX_LEN) return false
        if (!compact.contains("广告")) return false
        if (isAntiAdPhrase(compact)) return false
        if (containsExcludedPhrase(compact) || containsExcludedPhrase(normalized)) return false
        if (containsMiniProgramCapsuleWord(compact, normalized)) return false
        if (compact.contains("跳过") || compact.contains("关闭") || compact.contains("skip", ignoreCase = true)) {
            return false
        }
        return true
    }

    private fun isMiniProgramCountdownCarrier(compact: String, normalized: String): Boolean {
        if (MINI_PROGRAM_COUNTDOWN_TOKEN_REGEX.matches(compact)) return true
        return isMiniProgramIndependentAdBadge(compact, normalized) && DIGIT_REGEX.containsMatchIn(compact)
    }

    private fun isMiniProgramMergeableCountdownToken(compact: String): Boolean {
        return MINI_PROGRAM_COUNTDOWN_TOKEN_REGEX.matches(compact)
    }

    private fun extractCountdownNumbers(text: String): List<Int> {
        return FULL_NUMBER_REGEX.findAll(text)
            .mapNotNull { match -> match.value.toIntOrNull() }
            .toList()
    }

    private fun containsMiniProgramCapsuleWord(compact: String, normalized: String): Boolean {
        return MINI_PROGRAM_CAPSULE_WORDS.any { word ->
            compact.contains(word, ignoreCase = true) ||
                normalized.contains(word, ignoreCase = true)
        }
    }

    private fun formsMiniProgramExcludedPhraseWithNeighbor(
        bounds: OcrRect,
        compact: String,
        allBlocks: List<NormalizedBlock>,
        selfIds: Set<Int>,
        screenWidth: Int
    ): Boolean {
        if (formsExcludedPhraseWithNeighbor(bounds, compact, allBlocks, selfIds, screenWidth)) {
            return true
        }
        val maxGap = (screenWidth * 0.045f).toInt().coerceAtLeast(24)
        for (other in allBlocks) {
            if (other.block.id in selfIds) continue
            if (!isSameHorizontalBand(bounds, other.block.bounds)) continue
            val rightGap = other.block.bounds.left - bounds.right
            if (rightGap in -12..maxGap) {
                val joined = compact + other.compact
                if (containsMiniProgramCapsuleWord(joined, joined)) return true
            }
            val leftGap = bounds.left - other.block.bounds.right
            if (leftGap in -12..maxGap) {
                val joined = other.compact + compact
                if (containsMiniProgramCapsuleWord(joined, joined)) return true
            }
        }
        return false
    }

    private fun resolveCandidates(
        textBlocks: List<OcrTextBlock>,
        screenWidth: Int,
        screenHeight: Int
    ): List<ResolvedCandidate> {
        if (screenWidth < MIN_SCREEN_WIDTH || screenHeight < MIN_SCREEN_HEIGHT || textBlocks.isEmpty()) {
            return emptyList()
        }

        val normalizedBlocks = textBlocks.mapNotNull { block ->
            val normalized = normalizeText(block.text)
            if (normalized.isEmpty() || !block.bounds.isValid) {
                null
            } else {
                NormalizedBlock(
                    block = block,
                    normalized = normalized,
                    compact = normalized.replace(" ", "")
                )
            }
        }
        if (normalizedBlocks.isEmpty()) return emptyList()

        val sorted = normalizedBlocks.sortedWith(
            compareBy<NormalizedBlock> { it.block.bounds.top }
                .thenBy { it.block.bounds.left }
                .thenBy { it.block.id }
        )

        val consumedIds = HashSet<Int>()
        val results = ArrayList<ResolvedCandidate>()

        // Pass 1: merge closely adjacent same-row short blocks (e.g. "跳过" + "3s", "3s" + "跳过", "关闭" + "3")
        for (i in sorted.indices) {
            val left = sorted[i]
            if (left.block.id in consumedIds) continue
            if (!isCompactTokenBounds(left.block.bounds, screenWidth, screenHeight)) continue

            val leftIsSkipWord = isMergeableSkipWord(left.compact)
            val leftIsCountdown = isMergeableCountdownToken(left.compact)
            if (!leftIsSkipWord && !leftIsCountdown) continue

            var bestPartner: NormalizedBlock? = null
            var bestSeparator: NormalizedBlock? = null
            var bestGap = Int.MAX_VALUE

            for (j in sorted.indices) {
                if (i == j) continue
                val right = sorted[j]
                if (right.block.id in consumedIds) continue
                if (!isCompactTokenBounds(right.block.bounds, screenWidth, screenHeight)) continue
                if (right.block.bounds.left < left.block.bounds.left) continue

                val compatiblePair = (leftIsSkipWord && isMergeableCountdownToken(right.compact)) ||
                    (leftIsCountdown && isMergeableSkipWord(right.compact))
                if (!compatiblePair) continue

                val gap = right.block.bounds.left - left.block.bounds.right
                if (!isAdjacentSameRow(left.block.bounds, right.block.bounds, screenWidth, screenHeight)) {
                    continue
                }

                // Check for any intervening non-separator block between left and right
                val between = sorted.filter { mid ->
                    mid.block.id != left.block.id &&
                        mid.block.id != right.block.id &&
                        mid.block.bounds.left >= left.block.bounds.right - 6 &&
                        mid.block.bounds.right <= right.block.bounds.left + 6 &&
                        isSameHorizontalBand(left.block.bounds, mid.block.bounds)
                }
                if (between.any { !isSeparatorToken(it.compact) }) continue

                if (gap < bestGap) {
                    bestGap = gap
                    bestPartner = right
                    bestSeparator = between.firstOrNull()
                }
            }

            if (bestPartner != null) {
                val leftClean = left.normalized.trim('|', '·', '/', ':', '-', '—', ' ')
                val rightClean = bestPartner.normalized.trim('|', '·', '/', ':', '-', '—', ' ')
                val combinedNormalized = normalizeText("$leftClean $rightClean")
                val combinedCompact = combinedNormalized.replace(" ", "")
                val classification = classifyCandidate(combinedNormalized, combinedCompact)
                val unionBounds = left.block.bounds.union(bestPartner.block.bounds)
                if (classification != null &&
                    isValidCandidateBounds(unionBounds, screenWidth, screenHeight) &&
                    isInSplashSkipZone(unionBounds, classification.kind, screenWidth, screenHeight) &&
                    !formsExcludedPhraseWithNeighbor(unionBounds, combinedCompact, sorted, setOf(left.block.id, bestPartner.block.id), screenWidth)
                ) {
                    val primary = if (isMergeableSkipWord(left.compact)) left else bestPartner
                    val ids = buildSet {
                        add(left.block.id)
                        add(bestPartner.block.id)
                        if (bestSeparator != null) add(bestSeparator.block.id)
                    }
                    consumedIds.addAll(ids)
                    results.add(
                        ResolvedCandidate(
                            candidate = SkipCandidate(
                                id = primary.block.id,
                                normalizedText = combinedNormalized,
                                bounds = unionBounds,
                                kind = classification.kind,
                                hasCountdown = classification.hasCountdown
                            ),
                            constituentBlockIds = ids
                        )
                    )
                }
            }
        }

        // Pass 2: evaluate remaining single blocks
        for (item in sorted) {
            if (item.block.id in consumedIds) continue
            val bounds = item.block.bounds
            if (!isValidCandidateBounds(bounds, screenWidth, screenHeight)) continue

            val classification = classifyCandidate(
                normalized = item.normalized,
                compact = item.compact,
                bounds = bounds,
                screenWidth = screenWidth,
                screenHeight = screenHeight
            ) ?: continue
            if (!isInSplashSkipZone(bounds, classification.kind, screenWidth, screenHeight)) continue
            if (formsExcludedPhraseWithNeighbor(bounds, item.compact, sorted, setOf(item.block.id), screenWidth)) {
                continue
            }

            results.add(
                ResolvedCandidate(
                    candidate = SkipCandidate(
                        id = item.block.id,
                        normalizedText = item.normalized,
                        bounds = bounds,
                        kind = classification.kind,
                        hasCountdown = classification.hasCountdown
                    ),
                    constituentBlockIds = setOf(item.block.id)
                )
            )
        }

        return if (results.size > 1) {
            subsumeOverlappingCandidates(results, screenWidth, screenHeight)
        } else {
            results
        }
    }

    private fun subsumeOverlappingCandidates(
        candidates: List<ResolvedCandidate>,
        screenWidth: Int,
        screenHeight: Int
    ): List<ResolvedCandidate> {
        val ranked = candidates.sortedWith(
            compareByDescending<ResolvedCandidate> { candidateStrength(it.candidate.kind) }
                .thenByDescending { it.candidate.hasCountdown }
                .thenByDescending {
                    it.candidate.normalizedText == stripOutlineArcPunctuation(it.candidate.normalizedText)
                }
                .thenBy { it.candidate.bounds.width * it.candidate.bounds.height }
                .thenBy { it.candidate.id }
        )

        val kept = ArrayList<ResolvedCandidate>(ranked.size)
        for (current in ranked) {
            val currentStrength = candidateStrength(current.candidate.kind)
            val currentCleanText = stripOutlineArcPunctuation(current.candidate.normalizedText).replace(" ", "")
            val currentCustomCore = if (current.candidate.kind == CandidateKind.CUSTOM_SKIP) {
                stripCustomSkipDecorations(current.candidate.normalizedText).coreCompactLower
            } else {
                ""
            }

            val subsumingIndex = kept.indexOfFirst { stronger ->
                val strongerStrength = candidateStrength(stronger.candidate.kind)
                if (strongerStrength > currentStrength) {
                    boundsOverlapOrTouch(
                        a = stronger.candidate.bounds,
                        b = current.candidate.bounds,
                        tolerancePx = SUBSUME_OVERLAP_TOLERANCE_PX,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight
                    )
                } else if (strongerStrength == currentStrength) {
                    if (stronger.candidate.kind == CandidateKind.CUSTOM_SKIP &&
                        current.candidate.kind == CandidateKind.CUSTOM_SKIP
                    ) {
                        val strongerCore = stripCustomSkipDecorations(stronger.candidate.normalizedText).coreCompactLower
                        strongerCore == currentCustomCore &&
                            boundsOverlapOrTouch(
                                a = stronger.candidate.bounds,
                                b = current.candidate.bounds,
                                tolerancePx = SUBSUME_OVERLAP_TOLERANCE_PX,
                                screenWidth = screenWidth,
                                screenHeight = screenHeight
                            )
                    } else {
                        stronger.candidate.bounds.intersects(current.candidate.bounds) &&
                            stripOutlineArcPunctuation(stronger.candidate.normalizedText).replace(" ", "")
                                .equals(currentCleanText, ignoreCase = true)
                    }
                } else {
                    false
                }
            }

            if (subsumingIndex >= 0) {
                val winner = kept[subsumingIndex]
                kept[subsumingIndex] = winner.copy(
                    constituentBlockIds = winner.constituentBlockIds + current.constituentBlockIds,
                    safetyBounds = winner.safetyBounds.union(current.safetyBounds)
                )
            } else {
                kept.add(current)
            }
        }
        return kept
    }

    private fun candidateStrength(kind: CandidateKind): Int = when (kind) {
        CandidateKind.EXPLICIT_AD_SKIP -> 4
        CandidateKind.SKIP_WITH_COUNTDOWN -> 3
        CandidateKind.PLAIN_SKIP -> 2
        CandidateKind.CUSTOM_SKIP -> 2
        CandidateKind.BARE_COUNTDOWN -> 1
    }

    private fun boundsOverlapOrTouch(
        a: OcrRect,
        b: OcrRect,
        tolerancePx: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (!a.isValid || !b.isValid) return false
        if (a.intersects(b)) return true
        return a.expanded(
            padX = tolerancePx,
            padY = tolerancePx,
            maxW = screenWidth,
            maxH = screenHeight
        ).intersects(b)
    }

    private fun classifyCandidate(
        normalized: String,
        compact: String,
        bounds: OcrRect? = null,
        screenWidth: Int = 0,
        screenHeight: Int = 0
    ): Classification? {
        if (normalized.isEmpty() || normalized.length > MAX_CANDIDATE_TEXT_LEN) return null
        if (containsExcludedPhrase(normalized) || containsExcludedPhrase(compact)) return null

        // Circular or thin-outlined skip buttons frequently cause OCR to attach a leading/trailing
        // arc artifact such as "(跳过" or "跳过)". Only strip outer arc wrappers for explicit skip/close
        // text forms, never for bare digits like "(2)" which can be unread counters or item indices.
        val cleanNormalized = stripOutlineArcPunctuation(normalized)
        val cleanCompact = cleanNormalized.replace(" ", "")

        if (cleanNormalized.isNotEmpty()) {
            if (EXPLICIT_AD_SKIP_REGEX.matches(cleanNormalized) || EXPLICIT_AD_SKIP_REGEX.matches(cleanCompact)) {
                val hasCountdown = DIGIT_REGEX.containsMatchIn(cleanCompact)
                return Classification(CandidateKind.EXPLICIT_AD_SKIP, hasCountdown)
            }

            if (SKIP_WITH_COUNTDOWN_REGEX.matches(cleanNormalized) || SKIP_WITH_COUNTDOWN_REGEX.matches(cleanCompact)) {
                return Classification(CandidateKind.SKIP_WITH_COUNTDOWN, hasCountdown = true)
            }

            if (PLAIN_SKIP_REGEX.matches(cleanCompact)) {
                return Classification(CandidateKind.PLAIN_SKIP, hasCountdown = false)
            }
        }

        if (BARE_COUNTDOWN_REGEX.matches(normalized) || BARE_COUNTDOWN_REGEX.matches(compact)) {
            return Classification(CandidateKind.BARE_COUNTDOWN, hasCountdown = true)
        }

        if (BARE_SINGLE_DIGIT_REGEX.matches(compact) &&
            bounds != null &&
            screenWidth > 0 &&
            screenHeight > 0 &&
            isInStrictBareDigitZone(bounds, screenWidth, screenHeight)
        ) {
            return Classification(CandidateKind.BARE_COUNTDOWN, hasCountdown = true)
        }

        return null
    }

    private fun formsExcludedPhraseWithNeighbor(
        bounds: OcrRect,
        compact: String,
        allBlocks: List<NormalizedBlock>,
        selfIds: Set<Int>,
        screenWidth: Int
    ): Boolean {
        val maxGap = (screenWidth * 0.045f).toInt().coerceAtLeast(24)
        for (other in allBlocks) {
            if (other.block.id in selfIds) continue
            // If the neighbor itself already contains an excluded commercial/VIP phrase (e.g. a
            // separate "一键免广告" pill to the left of "跳过3s"), do not drop the candidate here;
            // actual overlap with commercial controls is checked strictly in evaluate().
            if (containsExcludedPhrase(other.compact)) continue
            if (!isSameHorizontalBand(bounds, other.block.bounds)) continue
            val rightGap = other.block.bounds.left - bounds.right
            if (rightGap in -12..maxGap) {
                val joined = compact + other.compact
                if (containsExcludedPhrase(joined)) return true
            }
            val leftGap = bounds.left - other.block.bounds.right
            if (leftGap in -12..maxGap) {
                val joined = other.compact + compact
                if (containsExcludedPhrase(joined)) return true
            }
        }
        return false
    }

    private fun hasProtectedUiText(blocks: List<NormalizedBlock>): Boolean {
        for (item in blocks) {
            if (item.compact in PROTECTED_EXACT_LABELS || item.normalized in PROTECTED_EXACT_LABELS) {
                return true
            }
            if (PROTECTED_SUBSTRING_PHRASES.any { phrase ->
                    item.compact.contains(phrase, ignoreCase = true) ||
                        item.normalized.contains(phrase, ignoreCase = true)
                }
            ) {
                return true
            }
        }
        return false
    }

    private fun hasAmbiguousMultipleCandidates(candidates: List<ResolvedCandidate>): Boolean {
        if (candidates.size <= 1) return false
        for (i in candidates.indices) {
            for (j in i + 1 until candidates.size) {
                val a = candidates[i].candidate.bounds
                val b = candidates[j].candidate.bounds
                if (!a.intersects(b)) {
                    return true
                }
                val dx = abs(a.centerX - b.centerX)
                val dy = abs(a.centerY - b.centerY)
                if (dx > maxOf(a.width, b.width) * 0.5f || dy > maxOf(a.height, b.height) * 0.5f) {
                    return true
                }
            }
        }
        return false
    }

    private fun isDangerouslyCloseToCommercialText(
        resolved: ResolvedCandidate,
        shape: ButtonShapeEvidence?,
        normalizedBlocks: List<NormalizedBlock>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val overlapTolerance = (screenWidth * COMMERCIAL_OVERLAP_TOLERANCE_RATIO).toInt().coerceIn(2, 8)

        val textDangerZone = resolved.safetyBounds.expanded(
            padX = overlapTolerance,
            padY = overlapTolerance,
            maxW = screenWidth,
            maxH = screenHeight
        )
        val containerDangerZone = shape?.containerBounds
            ?.takeIf { it.isValid }
            ?.expanded(
                padX = overlapTolerance,
                padY = overlapTolerance,
                maxW = screenWidth,
                maxH = screenHeight
            )

        for (item in normalizedBlocks) {
            if (item.block.id in resolved.constituentBlockIds) continue
            if (!item.block.bounds.isValid) continue
            if (!containsCommercialDangerPhrase(item.compact, item.normalized)) continue

            val overlapsText = textDangerZone.intersects(item.block.bounds)
            val overlapsContainer = containerDangerZone?.intersects(item.block.bounds) == true
            if (overlapsText || overlapsContainer) {
                return true
            }
        }
        return false
    }

    private fun hasOcrAdDisclosure(
        normalizedBlocks: List<NormalizedBlock>,
        excludedBlockIds: Set<Int>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return inspectOcrAdDisclosure(
            normalizedBlocks = normalizedBlocks,
            excludedBlockIds = excludedBlockIds,
            screenWidth = screenWidth,
            screenHeight = screenHeight
        ).hasAnyDisclosure
    }

    private fun inspectOcrAdDisclosure(
        normalizedBlocks: List<NormalizedBlock>,
        excludedBlockIds: Set<Int>,
        screenWidth: Int,
        screenHeight: Int
    ): OcrAdDisclosureSignals {
        val otherBlocks = normalizedBlocks.filter {
            it.block.id !in excludedBlockIds &&
                it.block.bounds.isValid &&
                isInsideScreen(it.block.bounds, screenWidth, screenHeight)
        }
        if (otherBlocks.isEmpty()) {
            return OcrAdDisclosureSignals(
                hasExplicitBadgeOrHeader = false,
                hasMotionAdPrompt = false
            )
        }

        val nonAntiAdBlocks = otherBlocks.filterNot { isAntiAdPhrase(it.compact) }

        // 1. Explicit disclosure markers (badge/header/Wi-Fi preload vs explicit jump-destination text)
        var hasExplicitBadgeOrHeader = false
        var hasJumpDestinationDisclosure = false
        var hasAttributedAdNetworkOrBrandBadge = false
        var hasPreloadToken = false
        var hasAdOrInteractiveWord = false
        for (item in nonAntiAdBlocks) {
            val isJumpDest = JUMP_DESTINATION_DISCLOSURE_MARKERS.any { marker ->
                item.compact.contains(marker, ignoreCase = true) ||
                    item.normalized.contains(marker, ignoreCase = true)
            } ||
                (item.compact.contains("官方旗舰店") &&
                    (item.compact.contains("跳转") ||
                        item.compact.contains("前往") ||
                        item.compact.contains("点击"))) ||
                (item.compact.contains("跳转至") &&
                    (item.compact.contains("旗舰店") ||
                        item.compact.contains("专营店") ||
                        item.compact.contains("店铺")))
            if (isJumpDest) {
                hasJumpDestinationDisclosure = true
            }
            val isExplicitEnglishAdBadge =
                item.compact in EXPLICIT_ENGLISH_AD_BADGE_CASE_SENSITIVE ||
                    item.normalized in EXPLICIT_ENGLISH_AD_BADGE_CASE_SENSITIVE ||
                    item.compact.equals("sponsored", ignoreCase = true) ||
                    item.compact.equals("advertisement", ignoreCase = true)
            val isCompoundAdBadge = item.compact.length <= COMPOUND_AD_BADGE_MAX_LEN &&
                (item.compact.startsWith("广告") || item.compact.endsWith("广告"))
            val isAttributedVendorBadge =
                AD_NETWORK_OR_VENDOR_MARKERS.any { marker ->
                    item.compact.contains(marker, ignoreCase = true) ||
                        item.normalized.contains(marker, ignoreCase = true)
                } ||
                    (item.compact.length in 3..COMPOUND_AD_BADGE_MAX_LEN &&
                        item.compact.startsWith("广告") &&
                        item.compact != "广告主") ||
                    (item.compact.length in 3..COMPOUND_AD_BADGE_MAX_LEN &&
                        item.compact.endsWith("广告") &&
                        item.compact.removeSuffix("广告").trim('|', '·', '/', ':', '-', '—')
                            .let { prefix -> prefix.isNotEmpty() && prefix !in GENERIC_AD_BADGE_PREFIXES })
            if (isAttributedVendorBadge) {
                hasAttributedAdNetworkOrBrandBadge = true
            }
            if (EXPLICIT_AD_BADGE_OR_HEADER_MARKERS.any { marker ->
                    item.compact.contains(marker, ignoreCase = true) ||
                        item.normalized.contains(marker, ignoreCase = true)
                } ||
                WIFI_PRELOAD_REGEX.containsMatchIn(item.compact) ||
                SHORT_AD_BADGE_REGEX.matches(item.compact) ||
                isCompoundAdBadge ||
                isExplicitEnglishAdBadge ||
                (item.compact.length <= 8 && item.compact.contains("广告"))
            ) {
                hasExplicitBadgeOrHeader = true
            }
            if (item.compact.contains("预加载")) {
                hasPreloadToken = true
            }
            if (item.compact.contains("广告") || item.compact.contains("互动")) {
                hasAdOrInteractiveWord = true
            }
        }
        if (!hasExplicitBadgeOrHeader && hasPreloadToken && hasAdOrInteractiveWord) {
            hasExplicitBadgeOrHeader = true
        }
        if (!hasAttributedAdNetworkOrBrandBadge) {
            val bareAdBadges = nonAntiAdBlocks.filter { it.compact == "广告" }
            if (bareAdBadges.isNotEmpty()) {
                val maxPairGap = (screenWidth * 0.08f).toInt().coerceAtLeast(32)
                hasAttributedAdNetworkOrBrandBadge = bareAdBadges.any { badge ->
                    nonAntiAdBlocks.any { other ->
                        other.block.id != badge.block.id &&
                            AD_NETWORK_ADJACENT_VENDOR_TOKENS.any { token ->
                                other.compact.equals(token, ignoreCase = true)
                            } &&
                            isSameHorizontalBand(badge.block.bounds, other.block.bounds) &&
                            maxOf(
                                0,
                                maxOf(
                                    other.block.bounds.left - badge.block.bounds.right,
                                    badge.block.bounds.left - other.block.bounds.right
                                )
                            ) <= maxPairGap
                    }
                }
            }
        }

        // 2. Motion ad prompt ("摇一摇" / "摇动手机" / "转动手机" / "翻转手机" / "扭动手机" / "扭一扭" / "向上滑动" / "滑动屏幕") paired with jump/detail/open cue
        var hasMotionAdPrompt = false
        val motionBlocks = nonAntiAdBlocks.filter { item ->
            MOTION_AD_CUES.any { cue -> item.compact.contains(cue) } ||
                SWIPE_UP_OCR_REGEX.containsMatchIn(item.compact)
        }
        if (motionBlocks.isNotEmpty()) {
            for (motion in motionBlocks) {
                if (MOTION_DESTINATION_CUES.any { dest -> motion.compact.contains(dest) }) {
                    hasMotionAdPrompt = true
                    break
                }
                val pairedNearby = nonAntiAdBlocks.any { other ->
                    other.block.id != motion.block.id &&
                        MOTION_DESTINATION_CUES.any { dest -> other.compact.contains(dest) } &&
                        abs(motion.block.bounds.centerY - other.block.bounds.centerY) <= screenHeight * 0.14f &&
                        abs(motion.block.bounds.centerX - other.block.bounds.centerX) <= screenWidth * 0.45f
                }
                if (pairedNearby) {
                    hasMotionAdPrompt = true
                    break
                }
            }

            // An exact flip prompt may appear above the fold. Keep other standalone gestures in the lower half.
            if (!hasMotionAdPrompt) {
                val hasStandaloneMotion = motionBlocks.any { item ->
                    if (item.compact == "翻转手机") return@any true
                    (SWIPE_UP_OCR_REGEX.containsMatchIn(item.compact) ||
                        LOWER_HALF_STANDALONE_MOTION_CUES.any { cue -> item.compact.contains(cue) }) &&
                        item.compact.length <= 16 &&
                        !item.compact.contains("关闭") &&
                        !item.compact.contains("设置") &&
                        item.block.bounds.top >= screenHeight * SWIPE_UP_DISCLOSURE_MIN_TOP_RATIO
                }
                if (hasStandaloneMotion &&
                    !hasNormalAppNavigationUi(normalizedBlocks, screenWidth, screenHeight) &&
                    !hasOnboardingOrConsentUi(normalizedBlocks)
                ) {
                    hasMotionAdPrompt = true
                }
            }
        }

        return OcrAdDisclosureSignals(
            hasExplicitBadgeOrHeader = hasExplicitBadgeOrHeader,
            hasMotionAdPrompt = hasMotionAdPrompt,
            hasJumpDestinationDisclosure = hasJumpDestinationDisclosure,
            hasAttributedAdNetworkOrBrandBadge = hasAttributedAdNetworkOrBrandBadge
        )
    }

    private fun isInStrictBlendedTopCorner(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
            bounds.bottom <= screenHeight * DARK_PILL_MAX_BOTTOM_RATIO &&
            (bounds.left >= screenWidth * DARK_PILL_TOP_RIGHT_MIN_LEFT_RATIO ||
                bounds.right <= screenWidth * DARK_PILL_TOP_LEFT_MAX_RIGHT_RATIO)
    }

    private fun isInStrictTopCornerCountdownZone(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return isInStrictBlendedTopCorner(bounds, screenWidth, screenHeight) ||
            (bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
                bounds.bottom <= screenHeight * DARK_PILL_MAX_BOTTOM_RATIO &&
                (bounds.left >= screenWidth * STRICT_TOP_CORNER_RIGHT_MIN_LEFT_RATIO ||
                    bounds.right <= screenWidth * STRICT_TOP_CORNER_LEFT_MAX_RIGHT_RATIO))
    }

    private fun isIsolatedTopRightCorner(
        resolved: ResolvedCandidate,
        normalizedBlocks: List<NormalizedBlock>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val padX = (screenWidth * 0.08f).toInt().coerceAtLeast(24)
        val padY = (screenHeight * 0.03f).toInt().coerceAtLeast(16)
        val vicinity = resolved.candidate.bounds.expanded(
            padX = padX,
            padY = padY,
            maxW = screenWidth,
            maxH = screenHeight
        )
        return normalizedBlocks.none { item ->
            item.block.id !in resolved.constituentBlockIds &&
                item.block.bounds.isValid &&
                vicinity.intersects(item.block.bounds)
        }
    }

    private fun hasOnboardingOrConsentUi(normalizedBlocks: List<NormalizedBlock>): Boolean {
        return normalizedBlocks.any { item ->
            ONBOARDING_OR_CONSENT_PHRASES.any { phrase ->
                item.compact.contains(phrase, ignoreCase = true) ||
                    item.normalized.contains(phrase, ignoreCase = true)
            }
        }
    }

    private fun isInSelfPromoCountdownCorner(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val inTopRight = bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
            bounds.bottom <= screenHeight * SELF_PROMO_TOP_MAX_BOTTOM_RATIO &&
            bounds.left >= screenWidth * SELF_PROMO_MIN_LEFT_RATIO
        val inBottomRight = bounds.top >= screenHeight * SELF_PROMO_BOTTOM_MIN_TOP_RATIO &&
            bounds.bottom <= screenHeight * SELF_PROMO_BOTTOM_MAX_BOTTOM_RATIO &&
            bounds.left >= screenWidth * SELF_PROMO_MIN_LEFT_RATIO
        return inTopRight || inBottomRight
    }

    private fun hasExplicitSkipWord(normalizedText: String): Boolean {
        return normalizedText.contains("跳过") || normalizedText.contains("skip", ignoreCase = true)
    }

    private fun isInStrictBareDigitZone(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return bounds.left >= screenWidth * BARE_DIGIT_MIN_LEFT_RATIO &&
            bounds.top >= screenHeight * BARE_DIGIT_MIN_TOP_RATIO &&
            bounds.bottom <= screenHeight * BARE_DIGIT_MAX_BOTTOM_RATIO
    }

    private fun hasBottomSplashPromoCta(
        normalizedBlocks: List<NormalizedBlock>,
        excludedBlockIds: Set<Int>,
        screenHeight: Int
    ): Boolean {
        val minTop = screenHeight * SPLASH_PROMO_CTA_MIN_TOP_RATIO
        return normalizedBlocks.any { item ->
            item.block.id !in excludedBlockIds &&
                item.block.bounds.isValid &&
                item.block.bounds.top >= minTop &&
                SPLASH_PROMO_CTA_MARKERS.any { cta -> item.compact.contains(cta) }
        }
    }

    private fun hasNormalAppNavigationUi(
        normalizedBlocks: List<NormalizedBlock>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val bottomBarMinTop = screenHeight * 0.88f
        val topBarMaxBottom = screenHeight * 0.16f
        val searchMaxBottom = screenHeight * 0.40f

        var bottomTabMatches = 0
        var anyTabMatches = 0
        var topNavMatches = 0

        for (item in normalizedBlocks) {
            val bounds = item.block.bounds
            if (!bounds.isValid) continue

            if (bounds.bottom <= searchMaxBottom &&
                SEARCH_BAR_CUES.any { cue -> item.compact.contains(cue, ignoreCase = true) }
            ) {
                return true
            }

            if (item.compact in NORMAL_APP_TAB_LABELS) {
                anyTabMatches++
                if (bounds.top >= bottomBarMinTop) {
                    bottomTabMatches++
                }
            }

            if (bounds.bottom <= topBarMaxBottom &&
                bounds.right <= screenWidth * 0.72f &&
                item.compact in TOP_NAV_ACTION_LABELS
            ) {
                topNavMatches++
            }
        }

        return bottomTabMatches >= 2 || anyTabMatches >= 3 || topNavMatches >= 1
    }

    private fun resolveShape(
        context: OcrScreenContext,
        resolved: ResolvedCandidate
    ): ButtonShapeEvidence? {
        context.shapeByBlockId[resolved.candidate.id]?.let { return it }
        for (id in resolved.constituentBlockIds) {
            context.shapeByBlockId[id]?.let { return it }
        }
        return null
    }

    private fun isCompactTokenBounds(bounds: OcrRect, screenWidth: Int, screenHeight: Int): Boolean {
        return bounds.isValid &&
            isInsideScreen(bounds, screenWidth, screenHeight) &&
            bounds.width <= screenWidth * 0.30f &&
            bounds.height <= screenHeight * MAX_BUTTON_HEIGHT_RATIO &&
            bounds.height >= MIN_TOKEN_HEIGHT
    }

    private fun isValidCandidateBounds(bounds: OcrRect, screenWidth: Int, screenHeight: Int): Boolean {
        return bounds.isValid &&
            isInsideScreen(bounds, screenWidth, screenHeight) &&
            bounds.width >= MIN_CANDIDATE_WIDTH &&
            bounds.height >= MIN_TOKEN_HEIGHT &&
            bounds.width <= screenWidth * MAX_BUTTON_WIDTH_RATIO &&
            bounds.height <= screenHeight * MAX_BUTTON_HEIGHT_RATIO
    }

    private fun isInsideScreen(bounds: OcrRect, screenWidth: Int, screenHeight: Int): Boolean {
        return bounds.left >= -SCREEN_BLEED_TOLERANCE_PX &&
            bounds.top >= -SCREEN_BLEED_TOLERANCE_PX &&
            bounds.right <= screenWidth + SCREEN_BLEED_TOLERANCE_PX &&
            bounds.bottom <= screenHeight + SCREEN_BLEED_TOLERANCE_PX
    }

    private fun isInTopLeftOrRightZone(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return bounds.bottom <= screenHeight * TOP_ZONE_MAX_BOTTOM_RATIO &&
            bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
            (bounds.left >= screenWidth * TOP_RIGHT_MIN_LEFT_RATIO ||
                bounds.right <= screenWidth * TOP_LEFT_MAX_RIGHT_RATIO)
    }

    private fun isInTopCenterSplashZone(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return bounds.top >= screenHeight * TOP_ZONE_MIN_TOP_RATIO &&
            bounds.bottom <= screenHeight * TOP_CENTER_MAX_BOTTOM_RATIO &&
            bounds.left >= screenWidth * TOP_CENTER_MIN_LEFT_RATIO &&
            bounds.right <= screenWidth * TOP_CENTER_MAX_RIGHT_RATIO
    }

    private fun isInBottomRightZone(
        bounds: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        return bounds.top >= screenHeight * BOTTOM_RIGHT_MIN_TOP_RATIO &&
            bounds.bottom <= screenHeight * BOTTOM_RIGHT_MAX_BOTTOM_RATIO &&
            bounds.left >= screenWidth * BOTTOM_RIGHT_MIN_LEFT_RATIO
    }

    private fun isInSplashSkipZone(
        bounds: OcrRect,
        kind: CandidateKind,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (isInTopLeftOrRightZone(bounds, screenWidth, screenHeight)) return true

        if (kind == CandidateKind.BARE_COUNTDOWN) {
            return false
        }

        if (isInTopCenterSplashZone(bounds, screenWidth, screenHeight)) return true

        return isInBottomRightZone(bounds, screenWidth, screenHeight)
    }

    private fun isAdjacentSameRow(
        left: OcrRect,
        right: OcrRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (!isSameHorizontalBand(left, right)) return false
        val maxHeight = maxOf(left.height, right.height)
        val minHeight = minOf(left.height, right.height).coerceAtLeast(1)
        if (maxHeight > minHeight * 2.2f) return false

        val gap = right.left - left.right
        val minOverlap = -(minOf(left.width, right.width) * 0.25f).toInt()
        val maxGap = maxOf(
            (screenWidth * MERGE_MAX_GAP_RATIO).toInt(),
            (maxHeight * 0.9f).toInt()
        ).coerceAtMost((screenWidth * 0.06f).toInt())

        val unionWidth = maxOf(left.right, right.right) - minOf(left.left, right.left)
        val unionHeight = maxOf(left.bottom, right.bottom) - minOf(left.top, right.top)

        return gap in minOverlap..maxGap &&
            unionWidth <= screenWidth * MAX_BUTTON_WIDTH_RATIO &&
            unionHeight <= screenHeight * MAX_BUTTON_HEIGHT_RATIO
    }

    private fun isSameHorizontalBand(a: OcrRect, b: OcrRect): Boolean {
        val maxHeight = maxOf(a.height, b.height).coerceAtLeast(1)
        val verticalCenterDelta = abs(a.centerY - b.centerY)
        val verticalOverlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        return verticalCenterDelta <= maxHeight * 0.6f && verticalOverlap > 0
    }

    private fun isMergeableSkipWord(compact: String): Boolean {
        val cleaned = stripOutlineArcPunctuation(compact)
        return cleaned.isNotEmpty() && MERGEABLE_SKIP_WORD_REGEX.matches(cleaned)
    }

    private fun stripOutlineArcPunctuation(text: String): String {
        return text.trim { ch ->
            ch == ' ' ||
                ch == '(' || ch == ')' ||
                ch == '[' || ch == ']' ||
                ch == '{' || ch == '}' ||
                ch == '<' || ch == '>' ||
                ch == '「' || ch == '」' ||
                ch == '『' || ch == '』' ||
                ch == '【' || ch == '】' ||
                ch == '|' || ch == '·'
        }
    }

    private fun isMergeableCountdownToken(compact: String): Boolean {
        return MERGEABLE_COUNTDOWN_TOKEN_REGEX.matches(compact)
    }

    private fun isSeparatorToken(compact: String): Boolean {
        return compact == "|" ||
            compact == "·" ||
            compact == "/" ||
            compact == "-" ||
            compact == ":" ||
            compact == "—"
    }

    private fun containsExcludedPhrase(text: String): Boolean {
        if (text.isEmpty()) return false
        return EXCLUDED_PHRASES.any { phrase -> text.contains(phrase, ignoreCase = true) }
    }

    private fun containsCommercialDangerPhrase(compact: String, normalized: String): Boolean {
        return COMMERCIAL_DANGER_PHRASES.any { phrase ->
            compact.contains(phrase, ignoreCase = true) ||
                normalized.contains(phrase, ignoreCase = true)
        }
    }

    private fun isAntiAdPhrase(compact: String): Boolean {
        return ANTI_AD_PHRASES.any { phrase -> compact.contains(phrase, ignoreCase = true) }
    }

    private fun normalizeText(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var prevWasSpace = false
        for (ch in raw) {
            if (ch == '\u200B' || ch == '\u200C' || ch == '\u200D' || ch == '\uFEFF') {
                continue
            }
            val mapped = when {
                ch == '\u3000' || ch.isWhitespace() -> ' '
                ch == '｜' || ch == '│' || ch == '丨' -> '|'
                ch == '•' || ch == '・' -> '·'
                ch == '：' -> ':'
                ch == '—' || ch == '–' || ch == '―' || ch == '−' || ch == '‐' || ch == '‑' -> '-'
                ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
                else -> ch
            }
            if (mapped == ' ') {
                if (sb.isNotEmpty() && !prevWasSpace) {
                    sb.append(' ')
                    prevWasSpace = true
                }
            } else {
                sb.append(mapped)
                prevWasSpace = false
            }
        }
        val collapsed = sb.toString().trim()
        return CJK_INTER_CHAR_SPACE_REGEX.replace(collapsed, "")
    }

    companion object {
        private const val MIN_SCREEN_WIDTH = 320
        private const val MIN_SCREEN_HEIGHT = 480
        private const val MAX_CANDIDATE_TEXT_LEN = 16
        private const val MIN_CANDIDATE_WIDTH = 12
        private const val MIN_TOKEN_HEIGHT = 10
        private const val SCREEN_BLEED_TOLERANCE_PX = 4
        private const val COMPOUND_AD_BADGE_MAX_LEN = 10
        private const val MAX_CORNER_RETRY_TEXT_BLOCKS = 28

        private const val MAX_BUTTON_WIDTH_RATIO = 0.38f
        private const val MAX_BUTTON_HEIGHT_RATIO = 0.10f
        private const val CUSTOM_MAX_BUTTON_WIDTH_RATIO = 0.42f
        private const val CUSTOM_MAX_BUTTON_HEIGHT_RATIO = 0.11f
        private const val CUSTOM_TOP_ZONE_MAX_BOTTOM_RATIO = 0.28f
        private const val CUSTOM_TOP_LEFT_MAX_RIGHT_RATIO = 0.50f
        private const val CUSTOM_TOP_CENTER_MAX_BOTTOM_RATIO = 0.25f
        private const val CUSTOM_TOP_CENTER_MIN_LEFT_RATIO = 0.25f
        private const val CUSTOM_TOP_CENTER_MAX_RIGHT_RATIO = 0.75f
        private const val CUSTOM_BOTTOM_RIGHT_MIN_TOP_RATIO = 0.70f
        private const val CUSTOM_BOTTOM_RIGHT_MIN_LEFT_RATIO = 0.50f
        private const val TOP_ZONE_MIN_TOP_RATIO = 0.012f
        private const val TOP_ZONE_MAX_BOTTOM_RATIO = 0.25f
        private const val TOP_RIGHT_MIN_LEFT_RATIO = 0.50f
        private const val TOP_LEFT_MAX_RIGHT_RATIO = 0.45f
        private const val TOP_CENTER_MAX_BOTTOM_RATIO = 0.22f
        private const val TOP_CENTER_MIN_LEFT_RATIO = 0.30f
        private const val TOP_CENTER_MAX_RIGHT_RATIO = 0.70f
        private const val DARK_PILL_MAX_BOTTOM_RATIO = 0.22f
        private const val DARK_PILL_TOP_RIGHT_MIN_LEFT_RATIO = 0.65f
        private const val DARK_PILL_TOP_LEFT_MAX_RIGHT_RATIO = 0.35f
        private const val STRICT_TOP_CORNER_RIGHT_MIN_LEFT_RATIO = 0.60f
        private const val STRICT_TOP_CORNER_LEFT_MAX_RIGHT_RATIO = 0.38f
        private const val STRICT_TOP_RIGHT_COUNTDOWN_MIN_LEFT_RATIO = 0.62f
        private const val STRICT_TOP_RIGHT_COUNTDOWN_MAX_BOTTOM_RATIO = 0.20f
        private const val MIN_TRANSLUCENT_PILL_CONTRAST_RATIO = 1.12f
        private const val MIN_PLAIN_SKIP_VISUAL_CONTRAST_RATIO = 1.18f
        private const val MIN_JUMP_DISCLOSURE_PLAIN_SKIP_CONTRAST_RATIO = 1.10f
        private const val SUBSUME_OVERLAP_TOLERANCE_PX = 8
        private const val DARK_PILL_BOTTOM_RIGHT_MIN_TOP_RATIO = 0.78f
        private const val DARK_PILL_BOTTOM_RIGHT_MAX_BOTTOM_RATIO = 0.97f
        private const val DARK_PILL_BOTTOM_RIGHT_MIN_LEFT_RATIO = 0.58f
        private const val SELF_PROMO_MIN_LEFT_RATIO = 0.62f
        private const val SELF_PROMO_TOP_MAX_BOTTOM_RATIO = 0.22f
        private const val SELF_PROMO_BOTTOM_MIN_TOP_RATIO = 0.78f
        private const val SELF_PROMO_BOTTOM_MAX_BOTTOM_RATIO = 0.97f
        private const val SWIPE_UP_DISCLOSURE_MIN_TOP_RATIO = 0.50f
        private const val BOTTOM_RIGHT_MIN_TOP_RATIO = 0.72f
        private const val BOTTOM_RIGHT_MAX_BOTTOM_RATIO = 0.98f
        private const val BOTTOM_RIGHT_MIN_LEFT_RATIO = 0.55f
        private const val BARE_COUNTDOWN_MIN_LEFT_RATIO = 0.62f
        private const val BARE_COUNTDOWN_MAX_BOTTOM_RATIO = 0.20f
        private const val BARE_DIGIT_MIN_LEFT_RATIO = 0.72f
        private const val BARE_DIGIT_MIN_TOP_RATIO = 0.025f
        private const val BARE_DIGIT_MAX_BOTTOM_RATIO = 0.16f
        private const val BARE_DIGIT_MIN_CONTAINER_WIDTH_RATIO = 0.075f
        private const val BARE_DIGIT_MAX_CONTAINER_WIDTH_RATIO = 0.24f
        private const val SPLASH_PROMO_CTA_MIN_TOP_RATIO = 0.55f

        private const val MERGE_MAX_GAP_RATIO = 0.048f
        private const val COMMERCIAL_OVERLAP_TOLERANCE_RATIO = 0.006f

        private const val MINI_PROGRAM_CAPSULE_MIN_LEFT_RATIO = 0.52f
        private const val MINI_PROGRAM_CAPSULE_MAX_TOP_RATIO = 0.18f
        private const val MINI_PROGRAM_TOP_LEFT_MAX_RIGHT_RATIO = 0.50f
        private const val MINI_PROGRAM_TOP_LEFT_MIN_TOP_RATIO = 0.015f
        private const val MINI_PROGRAM_TOP_LEFT_MAX_BOTTOM_RATIO = 0.26f
        private const val MINI_PROGRAM_CLUSTER_MAX_DY_RATIO = 0.08f
        private const val MINI_PROGRAM_CLUSTER_MAX_DX_RATIO = 0.30f
        private const val MINI_PROGRAM_AD_BADGE_MAX_LEN = 10
        private const val MINI_PROGRAM_MIN_COUNTDOWN_SECONDS = 2
        private const val MINI_PROGRAM_MAX_COUNTDOWN_SECONDS = 9

        private val CJK_INTER_CHAR_SPACE_REGEX = Regex("""(?<=[\u4E00-\u9FFF]) (?=[\u4E00-\u9FFF])""")
        private val CUSTOM_LEADING_COUNTDOWN_REGEX = Regex(
            pattern = """^[（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?\s*[|·/:\-—]?\s*""",
            option = RegexOption.IGNORE_CASE
        )
        private val CUSTOM_TRAILING_COUNTDOWN_REGEX = Regex(
            pattern = """\s*[|·/:\-—]?\s*[（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?$""",
            option = RegexOption.IGNORE_CASE
        )
        private val DIGIT_REGEX = Regex("""[0-9]""")
        private val FULL_NUMBER_REGEX = Regex("""\d+""")
        private val COUNTDOWN_VALID_SECONDS_REGEX = Regex("""(?<!\d)(?:1[0-2]|0?[1-9])(?!\d)""")

        private val MINI_PROGRAM_EXPLICIT_AD_SKIP_REGEX = Regex(
            pattern = """^(\d{1,2}\s*[sS秒]?\s*[|·]?\s*)?(跳过广告|关闭广告|跳过开屏)(\s*[|·]?\s*\(?\d{1,2}\s*[sS秒]?\)?)?$""",
            option = RegexOption.IGNORE_CASE
        )

        private val MINI_PROGRAM_SKIP_WITH_COUNTDOWN_REGEX = Regex(
            pattern = """^(\d{1,2}\s*[sS秒]?\s*[|·]?\s*(跳过|关闭|\bskip\b)|(跳过|关闭|\bskip\b)\s*[|·]?\s*\(?\d{1,2}\s*[sS秒]?\)?)$""",
            option = RegexOption.IGNORE_CASE
        )

        private val MINI_PROGRAM_PLAIN_SKIP_OR_CLOSE_REGEX = Regex(
            pattern = """^(跳过|关闭|\bskip\b)$""",
            option = RegexOption.IGNORE_CASE
        )

        private val MINI_PROGRAM_COUNTDOWN_TOKEN_REGEX = Regex(
            pattern = """^[|·]?\(?\d{1,2}\s*[sS秒]?\)?[|·]?$"""
        )

        private val MINI_PROGRAM_CAPSULE_WORDS = listOf(
            "关闭小程序",
            "重新进入",
            "投诉",
            "更多",
            "返回微信",
            "返回支付宝"
        )

        private val EXPLICIT_AD_SKIP_REGEX = Regex(
            pattern = """^([（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?\s*[|·/:\-—]?\s*)?(?:点击\s*)?(跳过此?广告|关闭此?广告|跳过开屏|\bskip\s*ad\b)(\s*[|·/:\-—]?\s*[（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?)?$""",
            option = RegexOption.IGNORE_CASE
        )

        private val SKIP_WITH_COUNTDOWN_REGEX = Regex(
            pattern = """^([（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?\s*[|·/:\-—]?\s*(?:点击\s*)?(跳过|关闭|\bskip\b)|(?:点击\s*)?(跳过|关闭|\bskip\b)\s*[|·/:\-—]?\s*[（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?)$""",
            option = RegexOption.IGNORE_CASE
        )

        private val PLAIN_SKIP_REGEX = Regex(
            pattern = """^(?:点击\s*)?(跳过|\bskip\b)$""",
            option = RegexOption.IGNORE_CASE
        )

        private val BARE_COUNTDOWN_REGEX = Regex(
            pattern = """^(?:1[0-2]|0?[0-9])\s*(?:[sS]|秒)$"""
        )

        private val BARE_SINGLE_DIGIT_REGEX = Regex(
            pattern = """^[1-9]$"""
        )

        private val MERGEABLE_SKIP_WORD_REGEX = Regex(
            pattern = """^[|·/:\-—]?(?:点击\s*)?(跳过此?广告|关闭此?广告|跳过开屏|跳过|关闭|skip(?:\s*ad)?)[|·/:\-—]?$""",
            option = RegexOption.IGNORE_CASE
        )

        private val MERGEABLE_COUNTDOWN_TOKEN_REGEX = Regex(
            pattern = """^[|·/:\-—]?[（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?[|·/:\-—]?$"""
        )

        private val WIFI_PRELOAD_REGEX = Regex(
            pattern = """已?(?:Wi[-‐‑–]?Fi|WLAN)预加载""",
            option = RegexOption.IGNORE_CASE
        )

        private val SHORT_AD_BADGE_REGEX = Regex(
            pattern = """^(?:(?:开屏|互动|推荐|品牌|热启动|商业|推广|公益|创意)?广告(?:[|·/:\-—].*)?|.*[|·/:\-—]广告)$""",
            option = RegexOption.IGNORE_CASE
        )

        private val EXPLICIT_ENGLISH_AD_BADGE_CASE_SENSITIVE = setOf(
            "AD",
            "Ad"
        )

        private val ONBOARDING_OR_CONSENT_PHRASES = listOf(
            "欢迎使用",
            "新手引导",
            "隐私政策",
            "用户协议",
            "服务协议",
            "同意并继续",
            "同意并进入",
            "个人信息保护指引"
        )

        private val EXCLUDED_PHRASES = listOf(
            "跳过此步骤",
            "跳过此步",
            "跳过此项",
            "跳过当前",
            "跳过登录",
            "跳过注册",
            "跳过绑定",
            "跳过验证",
            "跳过更新",
            "跳过引导",
            "跳过片头",
            "跳过片尾",
            "不要跳过",
            "跳过本节",
            "跳过测评",
            "跳过设置",
            "允许跳过",
            "奖励跳过",
            "看视频跳过",
            "开通vip跳过",
            "免广告跳过",
            "不可跳过",
            "无法跳过",
            "不能跳过",
            "跳过本题",
            "跳过此题",
            "跳过该题",
            "跳过动画",
            "跳过剧情",
            "跳过这首",
            "跳过这一步",
            "跳过实名",
            "跳过教程",
            "暂时跳过",
            "skip intro",
            "skip next",
            "skipping",
            "skip login",
            "skip setup",
            "vip",
            "去广告",
            "免广告",
            "无广告",
            "会员",
            "开通",
            "购买",
            "领取",
            "下载",
            "详情",
            "支付",
            "付款",
            "立即",
            "免费",
            "续费",
            "充值",
            "升级"
        )

        private val COMMERCIAL_DANGER_PHRASES = listOf(
            "vip",
            "去广告",
            "免广告",
            "开通会员",
            "会员",
            "立即支付",
            "确认支付",
            "免费领取",
            "领取",
            "立即获取",
            "购买",
            "立即购买",
            "开通",
            "续费",
            "充值",
            "下载",
            "立即下载",
            "免费下载",
            "立即安装",
            "下单",
            "抢购",
            "领券",
            "付款"
        )

        private val ANTI_AD_PHRASES = listOf(
            "一键免广告",
            "去广告",
            "免广告",
            "无广告",
            "广告拦截",
            "拦截广告",
            "屏蔽广告",
            "过滤广告",
            "广告设置",
            "广告屏蔽",
            "广告管理",
            "关闭个性化广告",
            "个性化广告",
            "广告特权",
            "跳过广告特权",
            "不可跳过",
            "无法跳过",
            "不能跳过"
        )

        private val EXPLICIT_AD_BADGE_OR_HEADER_MARKERS = listOf(
            "开屏广告",
            "互动广告",
            "推荐广告",
            "品牌广告",
            "热启动广告",
            "美数广告",
            "已Wi-Fi预加载",
            "Wi-Fi预加载",
            "商业广告",
            "商业推广",
            "推广广告",
            "公益广告",
            "创意广告",
            "赞助内容",
            "广告主",
            "穿山甲",
            "穿山甲广告",
            "巨量引擎",
            "优量汇",
            "腾讯广告",
            "广点通",
            "百青藤",
            "百度广告",
            "快手广告",
            "快手联盟",
            "鲸鸿动能",
            "华为广告",
            "Petal Ads",
            "PetalAds",
            "小米广告",
            "OPPO广告",
            "vivo广告",
            "荣耀广告",
            "阿里妈妈",
            "淘宝联盟",
            "Sigmob",
            "倍孜",
            "BeiZi",
            "章鱼广告",
            "美数",
            "微博广告",
            "知乎广告",
            "哔哩哔哩广告",
            "已预加载",
            "免流量预加载",
            "已缓存",
            "关闭此广告",
            "为什么看到此广告",
            "了解广告"
        )

        private val AD_NETWORK_OR_VENDOR_MARKERS = listOf(
            "美数广告",
            "穿山甲",
            "穿山甲广告",
            "巨量引擎",
            "优量汇",
            "腾讯广告",
            "广点通",
            "百青藤",
            "百度广告",
            "快手广告",
            "快手联盟",
            "鲸鸿动能",
            "华为广告",
            "Petal Ads",
            "PetalAds",
            "小米广告",
            "OPPO广告",
            "vivo广告",
            "荣耀广告",
            "阿里妈妈",
            "淘宝联盟",
            "Sigmob",
            "倍孜",
            "BeiZi",
            "章鱼广告",
            "美数",
            "微博广告",
            "知乎广告",
            "哔哩哔哩广告"
        )

        private val GENERIC_AD_BADGE_PREFIXES = setOf(
            "开屏",
            "互动",
            "推荐",
            "品牌",
            "热启动",
            "商业",
            "推广",
            "公益",
            "创意",
            "关闭此",
            "为什么看到此",
            "了解"
        )

        private val AD_NETWORK_ADJACENT_VENDOR_TOKENS = setOf(
            "华为",
            "荣耀",
            "小米",
            "OPPO",
            "vivo",
            "腾讯",
            "百度",
            "快手",
            "穿山甲",
            "优量汇",
            "鲸鸿动能",
            "美数"
        )

        private val JUMP_DESTINATION_DISCLOSURE_MARKERS = listOf(
            "第三方应用",
            "互动跳转",
            "点击跳转第三方",
            "点击跳转至详情",
            "点击跳转详情",
            "跳转至详情页",
            "跳转详情页",
            "跳转详情",
            "跳转译情",
            "跳转精情",
            "跳转至第三方应用",
            "跳转第三方应用",
            "跳转到第三方应用",
            "跳转至三方应用",
            "跳转三方应用",
            "跳转三方APP",
            "跳转第三方",
            "跳转至第三方",
            "打开第三方应用",
            "打开三方应用",
            "前往第三方应用",
            "打开外部应用",
            "跳转微信小程序",
            "跳转至微信小程序",
            "打开微信小程序",
            "前往微信小程序",
            "微信小游戏",
            "跳转微信小游戏",
            "跳转至微信小游戏",
            "跳转快应用",
            "跳转至快应用",
            "打开快应用",
            "跳转至详情页或第三方应用",
            "跳转详情页或第三方应用",
            "前往详情页或第三方应用",
            "跳转至落地页",
            "跳转落地页",
            "前往官方旗舰店",
            "进入官方旗舰店",
            "上滑/点击查看详情",
            "点击查看详情",
            "即将跳转",
            "前往详情页面",
            "前往详情页",
            "前往详情"
        )

        private val SWIPE_UP_OCR_REGEX = Regex("""向上[滑灣湾涓清满溜沿润洞拖移](?:动|[一|｜lI\-—]滑)""")

        private val MOTION_AD_CUES = listOf(
            "摇一摇",
            "摇动手机",
            "转动手机",
            "翻转手机",
            "扭动手机",
            "扭一扭",
            "甩一甩",
            "晃动手机",
            "向上滑动",
            "向上滑一滑",
            "滑一滑跳转",
            "滑一滑",
            "滑动屏幕",
            "滑动屏暮",
            "滑动页面",
            "摇晃手机",
            "轻摇手机",
            "晃一晃",
            "左右扭动",
            "旋转手机",
            "前倾手机",
            "倾斜手机",
            "轻斜手机",
            "前后倾斜",
            "左右倾斜",
            "抬起手机",
            "点击或摇动",
            "摇动或点击",
            "点击或摇一摇",
            "摇一摇或点击",
            "点击或扭动",
            "扭动或点击",
            "点击或转动",
            "转动或点击",
            "点击或上滑",
            "上滑或点击",
            "点击或滑动",
            "滑动或点击",
            "点击或倾斜",
            "倾斜或点击",
            "点击或前倾",
            "点击图片或摇动",
            "点击图片或滑动",
            "点击屏幕或摇动",
            "点击屏幕或上滑",
            "全屏可点",
            "点击全屏",
            "上滑查看",
            "上滑跳转",
            "上滑进入",
            "上滑打开",
            "上滑解锁",
            "上滑/点击",
            "擦一擦",
            "刮一刮",
            "划一划",
            "向右滑动",
            "向左滑动"
        )

        private val LOWER_HALF_STANDALONE_MOTION_CUES = listOf(
            "滑动屏幕",
            "滑动屏暮",
            "滑动页面",
            "上滑/点击",
            "上滑查看",
            "上滑跳转",
            "上滑进入",
            "上滑打开",
            "上滑解锁",
            "翻转手机",
            "摇动手机",
            "摇一摇",
            "扭动手机",
            "转动手机"
        )

        private val DEDICATED_SPLASH_ACTIVITIES = setOf(
            "SplashActivity",
            "SplashScreenActivity",
            "SplashHomeActivity",
            "WelcomeSplashActivity",
            "MainSplashActivity",
            "BootSplashActivity",
            "SplashAdActivity",
            "SplashAdsActivity",
            "AdSplashActivity",
            "AdsSplashActivity",
            "AdActivity",
            "AdsActivity",
            "AdvertActivity",
            "AdvertsActivity",
            "SplashAdvertisementActivity",
            "StartUpActivity",
            "StartupActivity",
            "StartUpPagerActivity",
            "LodingActivity",
            "LoadingActivity",
            "LaunchActivity",
            "LauncherSplashActivity"
        )

        fun isDedicatedSplashActivity(activityName: String?): Boolean {
            val simple = activityName?.substringAfterLast('.')?.takeIf { it.isNotBlank() } ?: return false
            if (simple in DEDICATED_SPLASH_ACTIVITIES) return true
            return (simple.startsWith("Splash") && simple.endsWith("Activity")) ||
                simple.endsWith("SplashActivity") ||
                simple.endsWith("SplashAdActivity") ||
                simple.endsWith("AdSplashActivity") ||
                simple.endsWith("LaunchSplashActivity")
        }

        private val MOTION_DESTINATION_CUES = listOf(
            "跳转",
            "前往",
            "开启详情",
            "查看详情",
            "了解更多",
            "详情",
            "第三方",
            "点击",
            "打开",
            "旗舰店",
            "专营店",
            "店铺",
            "查看",
            "进入",
            "解锁",
            "可点"
        )

        private val SPLASH_PROMO_CTA_MARKERS = listOf(
            "立即参与",
            "立即参加",
            "马上参与",
            "参与活动",
            "立即了解",
            "了解更多",
            "查看详情",
            "了解详情",
            "点击试用",
            "立即体验",
            "抢先体验",
            "马上体验",
            "开启体验",
            "立即领取",
            "免费领取",
            "点击领取",
            "马上领取",
            "立即预约",
            "马上预约",
            "抢先预约",
            "点击进入",
            "进入详情",
            "进入会场",
            "进入活动",
            "进入主会场",
            "进入专区",
            "立即查看",
            "去查看",
            "立即抢购",
            "马上抢购",
            "立即逛逛",
            "去逛逛",
            "逛一逛",
            "去看看",
            "点击查看",
            "立即前往",
            "马上抢",
            "品牌特卖",
            "立即获取",
            "立即观看",
            "立即收听",
            "立即阅读",
            "立即开启",
            "点击开启",
            "开启回忆",
            "开启年度报告",
            "查看报告",
            "查看年度报告",
            "查看我的报告",
            "查看账单",
            "查看年度账单",
            "生成报告",
            "探索更多",
            "立即探索",
            "滑动屏幕"
        )

        private val NORMAL_APP_TAB_LABELS = setOf(
            "首页",
            "消息",
            "我的",
            "发现",
            "购物车",
            "分类",
            "社区",
            "动态",
            "关注",
            "通讯录",
            "推荐",
            "视频",
            "商城",
            "订单",
            "设置",
            "客服"
        )

        private val TOP_NAV_ACTION_LABELS = setOf(
            "返回",
            "搜索",
            "更多",
            "筛选",
            "排序"
        )

        private val SEARCH_BAR_CUES = listOf(
            "大家都在搜",
            "搜一搜",
            "请输入关键词",
            "输入搜索",
            "搜索"
        )

        // Aligned with SplashAdDisclosure.protectedActions plus payment/auth/permission/picker/destructive UI
        private val PROTECTED_EXACT_LABELS = setOf(
            "允许",
            "不允许",
            "仅在使用中允许",
            "始终允许",
            "仅允许这一次",
            "始终禁止",
            "确认支付",
            "立即支付",
            "授权登录",
            "选择图片",
            "选择照片",
            "选择文件",
            "上传文件"
        )

        private val PROTECTED_SUBSTRING_PHRASES = listOf(
            // Payment & financial
            "确认支付",
            "立即支付",
            "支付密码",
            "指纹支付",
            "刷脸支付",
            "免密支付",
            "立即付款",
            "确认付款",
            "去支付",
            "付款码",
            "收款码",
            "微信支付",
            "支付宝支付",
            "云闪付",
            "银行卡",
            "转账",
            "提现",
            "输入密码",
            // Login / auth / verification
            "授权登录",
            "一键登录",
            "验证码登录",
            "短信验证码",
            "获取验证码",
            "输入验证码",
            "登录密码",
            "设置密码",
            "修改密码",
            "忘记密码",
            "实名认证",
            "身份验证",
            "人脸识别",
            "安全验证",
            "账号登录",
            "手机号登录",
            // System permissions
            "仅在使用中允许",
            "始终允许",
            "仅允许这一次",
            "允许访问",
            "禁止后不再询问",
            "权限申请",
            "授权访问",
            // Photo / file picker
            "选择图片",
            "选择照片",
            "选择文件",
            "上传文件",
            "所有照片",
            "相机胶卷",
            "发送原图",
            // Uninstall / delete / confirmation dialogs
            "确认卸载",
            "是否卸载",
            "卸载应用",
            "卸载此应用",
            "确认删除",
            "永久删除",
            "是否删除",
            "清空数据",
            "恢复出厂",
            "注销账号",
            "解除绑定",
            "确认退出",
            "危险操作"
        )
    }
}
