package com.qingping.app.engine

import com.qingping.app.model.BlockType
import com.qingping.app.model.RuleSource

sealed interface MatchDecision {
    data class ClickNode(
        val nodeIndex: Int,
        val bounds: UiRect,
        val blockType: BlockType,
        val ruleLabel: String,
        val semanticOnly: Boolean = false,
        val scopedRule: Boolean = false,
        val allowGestureEscalationOnNoEffect: Boolean = true,
        val ruleSource: RuleSource = RuleSource.BUILTIN
    ) : MatchDecision

    data class TapNormalized(
        val xRatio: Float,
        val yRatio: Float,
        val blockType: BlockType,
        val ruleLabel: String,
        val ruleSource: RuleSource = RuleSource.BUILTIN
    ) : MatchDecision

    data object None : MatchDecision
}

internal object SplashTextNormalizer {
    private val ZERO_WIDTH_REGEX = Regex("""[\u200B-\u200D\uFEFF\u2060]""")
    private val WHITESPACE_REGEX = Regex("""[\s\u00A0\u3000]+""")
    private val CJK_SPACE_REGEX = Regex("""(?<=[\u4E00-\u9FFF])\s+(?=[\u4E00-\u9FFF])""")

    fun normalize(raw: String): String {
        if (raw.isEmpty()) return ""
        val noZeroWidth = ZERO_WIDTH_REGEX.replace(raw, "")
        val sb = StringBuilder(noZeroWidth.length)
        for (ch in noZeroWidth) {
            sb.append(
                when (ch) {
                    in '\uFF10'..'\uFF19' -> ('0'.code + (ch.code - 0xFF10)).toChar()
                    in '\uFF21'..'\uFF3A' -> ('A'.code + (ch.code - 0xFF21)).toChar()
                    in '\uFF41'..'\uFF5A' -> ('a'.code + (ch.code - 0xFF41)).toChar()
                    '\uFF5C' -> '|'
                    '\uFF08' -> '('
                    '\uFF09' -> ')'
                    '\uFF1A' -> ':'
                    '\uFF0F' -> '/'
                    '\uFF1E' -> '>'
                    '\uFF0D', '\u2010', '\u2011', '\u2013', '\u2014' -> '-'
                    '\u3000', '\u00A0' -> ' '
                    else -> ch
                }
            )
        }
        val collapsed = WHITESPACE_REGEX.replace(sb.toString(), " ").trim()
        return CJK_SPACE_REGEX.replace(collapsed, "")
    }

    fun compact(raw: String): String {
        val norm = normalize(raw)
        if (norm.isEmpty()) return ""
        return norm.replace(" ", "")
    }
}

class SkipRuleMatcher(private val rules: SkipRuleConfig) {

    private val adActivityNames = setOf(
        "AdActivity",
        "AdsActivity",
        "AdvertActivity",
        "AdvertsActivity",
        "SplashAdActivity",
        "SplashAdsActivity",
        "AdSplashActivity",
        "AdsSplashActivity"
    )

    internal fun matchesScopedActivity(
        expected: String,
        actual: String?,
        packageName: String? = null
    ): Boolean {
        val exp = expected.trim()
        val act = actual?.trim()
        if (exp.isEmpty() || act.isNullOrEmpty()) return false
        if (act == exp) return true
        if (exp.startsWith(".")) {
            if (!packageName.isNullOrBlank() && act == packageName + exp) return true
            if (act.endsWith(exp)) return true
        }
        if (!exp.contains('.')) {
            return act.substringAfterLast('.') == exp
        }
        return false
    }

    fun needsScopedVersion(packageName: String, activity: String?): Boolean {
        val scoped = rules.appRulesByPackage[packageName]?.scopedSplash ?: return false
        if (scoped.versionName == null) return false
        val expectedActivity = scoped.activityName ?: return true
        return matchesScopedActivity(expectedActivity, activity, packageName)
    }

    fun isAdActivity(name: String?): Boolean = name?.substringAfterLast('.') in adActivityNames

    private fun hasLabel(nodes: List<UiNodeSnapshot>, label: String) = nodes.any {
        it.isVisibleToUser && it.candidateLabels.any { text -> SplashTextNormalizer.compact(text) == label }
    }

    fun hasLaunchAdEvidence(nodes: List<UiNodeSnapshot>): Boolean =
        hasJumpAdEvidence(nodes) || hasStandaloneSplashEvidence(nodes)

    internal fun hasStandaloneSplashEvidence(nodes: List<UiNodeSnapshot>): Boolean =
        nodes.any { node ->
            node.isVisibleToUser && node.bounds.isNonEmpty && node.candidateLabels.any {
                SplashAdDisclosure.isStandaloneEvidence(SplashTextNormalizer.compact(it))
            }
        } && !hasAdSettingsScreenSignal(nodes) && !hasOnboardingOrAgreementSignal(nodes) &&
            !hasNormalAppNavigationUi(nodes, 0, 0) && !hasProtectedAccessibilitySignal(nodes)

    // Standalone splash labels must not extend BACK or dialog cancellation to ordinary pages.
    internal fun hasJumpAdEvidence(nodes: List<UiNodeSnapshot>): Boolean {
        val visiblePairs = nodes.asSequence()
            .filter { it.isVisibleToUser }
            .flatMap { it.candidateLabels.asSequence() }
            .map { raw ->
                val norm = SplashTextNormalizer.normalize(raw)
                norm to SplashTextNormalizer.compact(norm)
            }
            .filter { (_, compact) -> compact.isNotEmpty() && !isAntiAdLabel(compact) }
            .toList()
        if (visiblePairs.isEmpty()) return false

        val visibleCompacts = visiblePairs.map { it.second }
        val hasStrongBadge = visiblePairs.any { (norm, compact) ->
            isStrongAdBadgeText(norm, compact) && !isExcludedPhrase(norm)
        }
        val hasMotionCue = visibleCompacts.any { label ->
            LAUNCH_AD_MOTION_CUES.any { cue -> label.contains(cue, ignoreCase = true) }
        }
        val hasJumpCue = visibleCompacts.any { label ->
            LAUNCH_AD_JUMP_CUES.any { cue -> label.contains(cue, ignoreCase = true) } ||
                JUMP_STORE_REGEX.containsMatchIn(label)
        }
        val hasActionCue = hasMotionCue || hasJumpCue

        val inferredHeight = maxOf(nodes.maxOfOrNull { it.bounds.bottom } ?: 0, 1280)
        val hasLowerHalfSwipeUp = nodes.any { n ->
            n.isVisibleToUser &&
                n.bounds.isNonEmpty &&
                n.bounds.top >= inferredHeight * 0.45f &&
                n.candidateLabels.any { raw ->
                    val compact = SplashTextNormalizer.compact(raw)
                    !isAntiAdLabel(compact) && (
                        compact.contains("向上滑动") ||
                            compact.contains("向上滑一滑") ||
                            compact.contains("滑动屏幕")
                        )
                }
        }
        val hasExplicitCountdownSkip = nodes.any { n ->
            n.isVisibleToUser && n.isEnabled && n.candidateLabels.any { raw ->
                val norm = SplashTextNormalizer.normalize(raw)
                !isExcludedPhrase(norm) && explicitCountdownSkipRegex.matches(norm)
            }
        }
        val hasAnySkip = nodes.any { n ->
            n.isVisibleToUser && n.isEnabled && n.candidateLabels.any { raw ->
                val norm = SplashTextNormalizer.normalize(raw)
                !isExcludedPhrase(norm) && countdownSkipRegex.matches(norm)
            }
        }

        val hasInteractiveSplashCue = !hasNormalAppNavigationUi(nodes, 0, inferredHeight) &&
            !hasAdSettingsScreenSignal(nodes) && (
            (hasJumpCue && hasMotionCue) ||
                (hasLowerHalfSwipeUp && hasExplicitCountdownSkip)
            )

        if (!hasStrongBadge && !hasInteractiveSplashCue) return false

        return hasInteractiveSplashCue ||
            hasActionCue ||
            hasLowerHalfSwipeUp ||
            hasAnySkip
    }

    private fun isAntiAdLabel(compactLabel: String): Boolean = isAntiAdLabelText(compactLabel)

    /**
     * Checks whether the current accessibility tree exposes any protected/sensitive UI signal
     * (permissions, payment, password/login auth, system picker, or destructive confirmations)
     * so Layer 2 OCR fallback never captures or clicks on sensitive pages.
     */
    fun hasProtectedAccessibilitySignal(nodes: List<UiNodeSnapshot>): Boolean {
        if (nodes.isEmpty()) return false
        for (node in nodes) {
            if (!node.isVisibleToUser) continue
            val viewId = node.viewId
            if (viewId != null && PROTECTED_VIEW_ID_HINTS.any { hint -> viewId.contains(hint, ignoreCase = true) }) {
                return true
            }
            for (rawLabel in node.candidateLabels) {
                val compact = SplashTextNormalizer.compact(rawLabel)
                if (compact.isEmpty()) continue
                if (compact in PROTECTED_EXACT_LABELS) return true
                if (PROTECTED_SUBSTRING_PHRASES.any { phrase -> compact.contains(phrase, ignoreCase = true) }) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Returns true when Layer 1 explicitly recognized a known high-risk splash template
     * (Youdao VIP-neighbour layout or an unsafe/ambiguous SplashAdDisclosure conflict),
     * preventing Layer 2 OCR from overriding Layer 1's safety veto.
     *
     * Allows Layer 2 OCR on hybrid self-drawn ads where disclosure text is visible in
     * Accessibility with zero Layer-1 skip anchors and no protected actions.
     */
    fun isSplashTemplateSafetyVetoed(
        packageName: String,
        nodes: List<UiNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean = splashTemplateConflict(packageName, nodes, screenWidth, screenHeight) != null

    internal fun splashTemplateConflict(
        packageName: String, nodes: List<UiNodeSnapshot>, screenWidth: Int, screenHeight: Int
    ): SplashConflict? {
        if (nodes.isEmpty()) return null
        if (packageName == "com.youdao.dict" && hasUnsafeYoudaoVipLayout(nodes, screenWidth, screenHeight)) {
            return SplashConflict.COMMERCIAL
        }
        return SplashAdDisclosure.conflict(nodes, screenWidth, screenHeight)
    }

    fun findMatch(
        packageName: String,
        activityName: String?,
        nodes: List<UiNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        splashSkipEnabled: Boolean,
        mistapGuardEnabled: Boolean,
        withinSplashWindow: Boolean = true,
        withinMistapDialogWindow: Boolean = true,
        scopedLaunchActivity: String? = null,
        scopedAppVersion: String? = null
    ): MatchDecision {
        if (nodes.isEmpty()) return MatchDecision.None

        // Keep the stricter VIP-neighbour rule ahead of a generic disclosure, even if both are present.
        if (packageName == "com.youdao.dict" && nodes.any { n ->
                n.isVisibleToUser &&
                    n.candidateLabels.any { youdaoVip.containsMatchIn(SplashTextNormalizer.normalize(it)) }
            }
        ) {
            return if (splashSkipEnabled && withinSplashWindow) findYoudaoSkip(nodes, screenWidth, screenHeight)
            else MatchDecision.None
        }
        SplashAdDisclosure.match(nodes, screenWidth, screenHeight, splashSkipEnabled && withinSplashWindow)?.let {
            if (it is MatchDecision.ClickNode &&
                (hasProtectedAccessibilitySignal(nodes) || hasOnboardingOrAgreementSignal(nodes) ||
                    hasAdSettingsScreenSignal(nodes) ||
                    hasAdjacentCommercialDangerNode(nodes, nodes[it.nodeIndex], screenWidth, screenHeight))
            ) return MatchDecision.None
            return it
        }

        // 1. 仅在保护窗内拦截外部跳转确认弹窗，且放行支付宝/微信等安全支付跳转
        if (mistapGuardEnabled && withinMistapDialogWindow) {
            val dialogMatch = findJumpConfirmationCancel(nodes, isAdActivity(activityName) || hasJumpAdEvidence(nodes))
            if (dialogMatch != null) return dialogMatch
        }

        if (!splashSkipEnabled) return MatchDecision.None

        val isSplashActivity = isAdActivity(activityName)
        if (!withinSplashWindow && !isSplashActivity) {
            return MatchDecision.None
        }

        val appRule = rules.appRulesByPackage[packageName]
        if (packageName == "com.Qunar" && withinSplashWindow &&
            hasLabel(nodes, "广告") && hasLabel(nodes, "点击跳转第三方应用")
        ) {
            val close = nodes.firstOrNull { n ->
                n.isVisibleToUser && n.isEnabled && n.bounds.isNonEmpty &&
                    n.bounds.width < screenWidth * 0.42f && n.bounds.height < screenHeight * 0.15f &&
                    n.candidateLabels.any { closeCountdown.matches(SplashTextNormalizer.normalize(it)) }
            }
            if (close != null) {
                return MatchDecision.ClickNode(
                    close.index,
                    close.bounds,
                    BlockType.SPLASH_SKIP,
                    "去哪儿 · 开屏广告关闭倒计时"
                )
            }
        }

        val scoped = appRule?.scopedSplash?.takeIf { it.hasAnyConstraint }
        if (appRule != null && scoped != null) {
            val activityOk = scoped.activityName == null || (
                scopedLaunchActivity != null &&
                    matchesScopedActivity(scoped.activityName, scopedLaunchActivity, packageName) &&
                    matchesScopedActivity(scoped.activityName, activityName, packageName)
                )
            val versionOk = scoped.versionName == null || scoped.versionName == scopedAppVersion
            val evidenceOk = scoped.evidenceViewId == null || nodes.any {
                it.viewId == scoped.evidenceViewId && it.isVisibleToUser && it.bounds.isNonEmpty
            }
            val scopeSafe = (withinSplashWindow || isSplashActivity) &&
                !hasProtectedAccessibilitySignal(nodes) &&
                !isSplashTemplateSafetyVetoed(packageName, nodes, screenWidth, screenHeight) &&
                !hasNormalAppNavigationUi(nodes, screenWidth, screenHeight)

            if (activityOk && versionOk && evidenceOk && scopeSafe) {
                if (appRule.viewIds.isNotEmpty()) {
                    val matchedViewIdNodes = nodes.filter { n ->
                        n.isVisibleToUser &&
                            n.isEnabled &&
                            n.viewId != null &&
                            n.viewId in appRule.viewIds &&
                            isReasonableButtonBounds(n.bounds, screenWidth, screenHeight) &&
                            n.candidateLabels.none { isExcludedPhrase(it) }
                    }
                    resolveScopedTarget(
                        nodes = nodes,
                        candidates = matchedViewIdNodes,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight,
                        appName = appRule.appName,
                        ruleSource = appRule.source
                    )?.let { return it }
                }

                if (appRule.keywords.isNotEmpty()) {
                    val normalizedAppKeywords = appRule.keywords
                        .map { SplashTextNormalizer.normalize(it) }
                        .filter { it.isNotEmpty() }
                    val matchedKeywordNodes = nodes.filter { n ->
                        n.isVisibleToUser &&
                            n.isEnabled &&
                            !n.className.orEmpty().contains("EditText", ignoreCase = true) &&
                            isReasonableButtonBounds(n.bounds, screenWidth, screenHeight) &&
                            n.candidateLabels.none { isExcludedPhrase(it) } &&
                            n.candidateLabels.any { raw ->
                                val norm = SplashTextNormalizer.normalize(raw)
                                norm.isNotEmpty() && norm.length <= 16 &&
                                    normalizedAppKeywords.any { kw ->
                                        norm.equals(kw, ignoreCase = true) ||
                                            (countdownSkipRegex.matches(norm) && norm.contains(kw, ignoreCase = true))
                                    }
                            }
                    }
                    resolveScopedTarget(
                        nodes = nodes,
                        candidates = matchedKeywordNodes,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight,
                        appName = appRule.appName,
                        ruleSource = appRule.source
                    )?.let { return it }
                }
            }
        }

        // 2. 应用专属控件 ID 精确匹配（仅对无 scope 限定的规则生效；带 scope 的规则不得绕过 scope）
        if (appRule != null && scoped == null && appRule.viewIds.isNotEmpty()) {
            val matched = nodes.firstOrNull { node ->
                node.isVisibleToUser &&
                    node.isEnabled &&
                    node.viewId != null &&
                    node.viewId in appRule.viewIds &&
                    node.candidateLabels.none { isExcludedPhrase(it) } &&
                    isReasonableButtonBounds(node.bounds, screenWidth, screenHeight)
            }
            if (matched != null) {
                val clickIdx = resolveSafeSplashClickIndex(nodes, matched.index, screenWidth, screenHeight)
                return MatchDecision.ClickNode(
                    nodeIndex = clickIdx,
                    bounds = nodes[clickIdx].bounds,
                    blockType = BlockType.SPLASH_SKIP,
                    ruleLabel = "专属规则 · ${appRule.appName}",
                    ruleSource = appRule.source
                )
            }
        }

        // 3. 关键词 + 倒计时正则匹配（带 scope 的规则在 scope 未命中时不把其 keywords 注入通用匹配；受保护界面与广告设置页坚决不触发）
        if (!hasProtectedAccessibilitySignal(nodes) &&
            !hasAdSettingsScreenSignal(nodes) &&
            (isSplashActivity || (!hasNormalAppNavigationUi(nodes, screenWidth, screenHeight) && !hasOnboardingOrAgreementSignal(nodes)))
        ) {
            val extraAppKeywords = if (scoped == null) appRule?.keywords.orEmpty() else emptyList()
            val globalChineseKeywords = rules.globalSkipKeywords
                .map { SplashTextNormalizer.normalize(it) }
                .filter { kw -> kw.isNotEmpty() && kw.any { it.code > 127 } }
                .distinct()
            val chineseKeywords = (extraAppKeywords + rules.globalSkipKeywords)
                .map { SplashTextNormalizer.normalize(it) }
                .filter { kw -> kw.isNotEmpty() && kw.any { it.code > 127 } }
                .distinct()

            for (node in nodes) {
                val matchedLabel = matchSkipLabel(node, chineseKeywords, screenWidth, screenHeight)
                if (matchedLabel != null && (isSplashActivity || hasLaunchAdEvidence(nodes) ||
                        matchedLabel in DIRECT_AD_SKIP_LABELS)
                ) {
                    val clickIdx = resolveSafeSplashClickIndex(nodes, node.index, screenWidth, screenHeight)
                    val target = nodes[clickIdx]
                    if (screenWidth > 0 && screenHeight > 0 && target.bounds.isNonEmpty &&
                        hasAdjacentCommercialDangerNode(nodes, target, screenWidth, screenHeight)
                    ) {
                        continue
                    }
                    val matchedOnlyByExternalKeyword = appRule != null &&
                        scoped == null &&
                        appRule.source == RuleSource.EXTERNAL &&
                        extraAppKeywords.isNotEmpty() &&
                        matchSkipLabel(node, globalChineseKeywords, screenWidth, screenHeight) == null
                    return MatchDecision.ClickNode(
                        nodeIndex = clickIdx,
                        bounds = target.bounds,
                        blockType = BlockType.SPLASH_SKIP,
                        ruleLabel = "广告跳过控件",
                        ruleSource = if (matchedOnlyByExternalKeyword) RuleSource.EXTERNAL else RuleSource.BUILTIN
                    )
                }
            }
        }

        // 3b. 开屏自推广/倒计时活动页跳过（仅开屏窗内，防误触普通页面和首次引导页）
        if (withinSplashWindow) {
            findSelfPromoCountdownSkip(nodes, screenWidth, screenHeight)?.let { return it }
        }

        // 4. 可选的页面坐标兜底（仅当明确配置了活动页提示时触发）
        val tapPoint = appRule?.tapPoint
        if (tapPoint != null &&
            !activityName.isNullOrBlank() &&
            tapPoint.activityHint.isNotBlank() &&
            activityName.contains(tapPoint.activityHint, ignoreCase = true)
        ) {
            return MatchDecision.TapNormalized(
                xRatio = tapPoint.xRatio,
                yRatio = tapPoint.yRatio,
                blockType = BlockType.SPLASH_SKIP,
                ruleLabel = "坐标兜底 · ${appRule.appName}",
                ruleSource = appRule.source
            )
        }

        return MatchDecision.None
    }

    private data class ResolvedScopedTarget(
        val nodeIndex: Int,
        val bounds: UiRect,
        val semanticOnly: Boolean,
        val hasExplicitSkipLabel: Boolean
    )

    private fun resolveScopedTarget(
        nodes: List<UiNodeSnapshot>,
        candidates: List<UiNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        appName: String,
        ruleSource: RuleSource = RuleSource.BUILTIN
    ): MatchDecision.ClickNode? {
        if (candidates.isEmpty()) return null
        val byTargetIndex = LinkedHashMap<Int, ResolvedScopedTarget>()
        for (matched in candidates) {
            val clickIdx = resolveClickableIndex(nodes, matched.index)
            val clickableNode = nodes[clickIdx]
            val canUseClickable = clickableNode.isClickable &&
                clickableNode.isVisibleToUser &&
                clickableNode.isEnabled &&
                isReasonableButtonBounds(clickableNode.bounds, screenWidth, screenHeight) &&
                clickableNode.candidateLabels.none { isExcludedPhrase(it) }

            val targetIdx = if (canUseClickable) clickIdx else matched.index
            val targetNode = nodes[targetIdx]
            val hasSkipLabel = matched.candidateLabels.any { raw ->
                val norm = SplashTextNormalizer.normalize(raw)
                norm.isNotEmpty() && !isExcludedPhrase(norm) && countdownSkipRegex.matches(norm)
            } || targetNode.candidateLabels.any { raw ->
                val norm = SplashTextNormalizer.normalize(raw)
                norm.isNotEmpty() && !isExcludedPhrase(norm) && countdownSkipRegex.matches(norm)
            }

            val existing = byTargetIndex[targetIdx]
            if (existing == null) {
                byTargetIndex[targetIdx] = ResolvedScopedTarget(
                    nodeIndex = targetIdx,
                    bounds = targetNode.bounds,
                    semanticOnly = canUseClickable,
                    hasExplicitSkipLabel = hasSkipLabel
                )
            } else if (hasSkipLabel && !existing.hasExplicitSkipLabel) {
                byTargetIndex[targetIdx] = existing.copy(hasExplicitSkipLabel = true)
            }
        }

        val resolved = byTargetIndex.values.toList()
        val chosen = when {
            resolved.size == 1 -> resolved.single()
            else -> {
                val skipLabeled = resolved.filter { it.hasExplicitSkipLabel }
                if (skipLabeled.size == 1) skipLabeled.single() else return null
            }
        }
        return MatchDecision.ClickNode(
            nodeIndex = chosen.nodeIndex,
            bounds = chosen.bounds,
            blockType = BlockType.SPLASH_SKIP,
            ruleLabel = "限定开屏规则 · $appName",
            semanticOnly = chosen.semanticOnly,
            scopedRule = true,
            ruleSource = ruleSource
        )
    }

    private val youdaoVip = Regex("""VIP\s*去广告""", RegexOption.IGNORE_CASE)
    private val youdaoVipLabel = Regex("""^VIP\s*去广告\s*[>›»]?$""", RegexOption.IGNORE_CASE)

    private fun rectsOverlap(a: UiRect, b: UiRect): Boolean =
        a.isNonEmpty && b.isNonEmpty && a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    private fun isAncestorOrSame(nodes: List<UiNodeSnapshot>, ancestorIdx: Int, nodeIdx: Int): Boolean {
        var idx = nodeIdx
        var steps = 0
        while (idx in nodes.indices && steps < 24) {
            if (idx == ancestorIdx) return true
            val parent = nodes[idx].parentIndex
            if (parent !in nodes.indices || parent == idx) break
            idx = parent
            steps++
        }
        return false
    }

    /**
     * Returns true when Youdao's screen contains a VIP node coupled with or adjacent to a Layer-1
     * skip/countdown node in the top region (or merged / sharing a clickable parent), so Layer 2 OCR
     * must not run and risk tapping VIP.
     *
     * Returns false when VIP去广告 is alone at top with zero unsafe Layer-1 skip anchors (allowing
     * Layer 2 OCR to detect a self-drawn bottom-right skip pill while Layer 2's own VIP overlap
     * veto guards against touching VIP).
     */
    private fun hasUnsafeYoudaoVipLayout(nodes: List<UiNodeSnapshot>, w: Int, h: Int): Boolean {
        val vips = nodes.filter { n ->
            n.isVisibleToUser && n.candidateLabels.any { youdaoVip.containsMatchIn(SplashTextNormalizer.normalize(it)) }
        }
        if (vips.isEmpty()) return false
        val effW = if (w > 0) w else 1080
        val effH = if (h > 0) h else 2400

        for (n in nodes) {
            if (!n.isVisibleToUser) continue
            val hasSkipToken = n.candidateLabels.any { raw ->
                val norm = SplashTextNormalizer.normalize(raw)
                youdaoCountdown.matches(norm) ||
                    countdownSkipRegex.matches(norm) ||
                    norm.contains("跳过") ||
                    norm.contains("skip", ignoreCase = true)
            }
            if (!hasSkipToken) continue

            // Merged "跳过 3 VIP去广告" or VIP label on the skip node itself
            if (n.candidateLabels.any { youdaoVip.containsMatchIn(SplashTextNormalizer.normalize(it)) }) return true

            val skipClickIdx = resolveClickableIndex(nodes, n.index)
            val skipBounds = nodes[skipClickIdx].bounds
            for (vip in vips) {
                val vipClickIdx = resolveClickableIndex(nodes, vip.index)
                if (skipClickIdx == vipClickIdx ||
                    isAncestorOrSame(nodes, skipClickIdx, vip.index) ||
                    isAncestorOrSame(nodes, vipClickIdx, n.index)
                ) {
                    return true
                }
                if (rectsOverlap(n.bounds, vip.bounds) || rectsOverlap(skipBounds, vip.bounds)) {
                    return true
                }
                // Any Layer-1 skip node in the top region alongside a top VIP control stays Layer-1 semantic-only
                val bothInTop = n.bounds.bottom <= effH * 0.30f && vip.bounds.bottom <= effH * 0.30f
                if (bothInTop) {
                    return true
                }
                val dx = maxOf(0, maxOf(n.bounds.left - vip.bounds.right, vip.bounds.left - n.bounds.right))
                val dy = maxOf(0, maxOf(n.bounds.top - vip.bounds.bottom, vip.bounds.top - n.bounds.bottom))
                if (dx <= effW * 0.25f && dy <= effH * 0.10f) {
                    return true
                }
            }
        }
        return false
    }

    private fun findYoudaoSkip(nodes: List<UiNodeSnapshot>, w: Int, h: Int): MatchDecision {
        fun compactTop(b: UiRect) = b.isNonEmpty && b.left >= 0 && b.right <= w && b.top >= 0 &&
            b.bottom <= h * 0.25f && b.width <= w * 0.37f && b.height <= h * 0.10f
        fun compactBottomRight(b: UiRect) = b.isNonEmpty && b.left >= w * 0.55f && b.right <= w &&
            b.top >= h * 0.72f && b.bottom <= h * 0.98f && b.width <= w * 0.38f && b.height <= h * 0.10f
        fun beside(left: UiRect, right: UiRect) = left.right <= right.left &&
            right.left - left.right <= w * 0.15f && left.centerY in right.top until right.bottom &&
            right.centerY in left.top until left.bottom
        val vips = nodes.filter { n ->
            n.isVisibleToUser && compactTop(n.bounds) &&
                n.candidateLabels.any { youdaoVipLabel.matches(SplashTextNormalizer.normalize(it)) }
        }

        // 1. 顶部并排布局：独立倒计时按钮紧贴 VIP 去广告按钮左侧
        val topSkip = nodes.singleOrNull { n ->
            n.isVisibleToUser && n.isEnabled && compactTop(n.bounds) &&
                n.candidateLabels.any { youdaoCountdown.matches(SplashTextNormalizer.normalize(it)) } &&
                n.candidateLabels.none {
                    val norm = SplashTextNormalizer.normalize(it)
                    youdaoVip.containsMatchIn(norm) || isExcludedPhrase(norm)
                } &&
                vips.any { beside(n.bounds, it.bounds) }
        }
        if (topSkip != null) {
            // 文字可能位于按钮内，绝不把包含右侧付费按钮的公共容器当点击目标。
            val target = nodes[resolveClickableIndex(nodes, topSkip.index)]
            val b = target.bounds
            if (target.isClickable && target.isVisibleToUser && target.isEnabled && compactTop(b) &&
                target.candidateLabels.none {
                    val norm = SplashTextNormalizer.normalize(it)
                    youdaoVip.containsMatchIn(norm) || isExcludedPhrase(norm)
                } &&
                b.left <= topSkip.bounds.left && b.right >= topSkip.bounds.right &&
                b.top <= topSkip.bounds.top && b.bottom >= topSkip.bounds.bottom &&
                vips.any { beside(b, it.bounds) } && vips.none { rectsOverlap(b, it.bounds) } &&
                vips.none { resolveClickableIndex(nodes, it.index) == target.index || isAncestorOrSame(nodes, target.index, it.index) }
            ) {
                return MatchDecision.ClickNode(
                    target.index,
                    b,
                    BlockType.SPLASH_SKIP,
                    "有道词典 · 开屏跳过倒计时",
                    semanticOnly = true,
                    allowGestureEscalationOnNoEffect = false
                )
            }
            return MatchDecision.None
        }

        // 2. 顶部 VIP 去广告 + 右下角独立倒计时跳过（与 VIP 远距分离、绝不共用可点击父容器）
        if (vips.isEmpty() || hasProtectedAccessibilitySignal(nodes) || hasUnsafeYoudaoVipLayout(nodes, w, h)) {
            return MatchDecision.None
        }
        val bottomSkip = nodes.singleOrNull { n ->
            n.isVisibleToUser && n.isEnabled && compactBottomRight(n.bounds) &&
                n.candidateLabels.any { youdaoCountdown.matches(SplashTextNormalizer.normalize(it)) } &&
                n.candidateLabels.none {
                    val norm = SplashTextNormalizer.normalize(it)
                    youdaoVip.containsMatchIn(norm) || isExcludedPhrase(norm)
                }
        } ?: return MatchDecision.None

        val target = nodes[resolveClickableIndex(nodes, bottomSkip.index)]
        val b = target.bounds
        if (!target.isClickable || !target.isVisibleToUser || !target.isEnabled || !compactBottomRight(b) ||
            target.candidateLabels.any {
                val norm = SplashTextNormalizer.normalize(it)
                youdaoVip.containsMatchIn(norm) || isExcludedPhrase(norm)
            } ||
            b.left > bottomSkip.bounds.left || b.right < bottomSkip.bounds.right ||
            b.top > bottomSkip.bounds.top || b.bottom < bottomSkip.bounds.bottom ||
            vips.any { rectsOverlap(b, it.bounds) || resolveClickableIndex(nodes, it.index) == target.index || isAncestorOrSame(nodes, target.index, it.index) } ||
            nodes.any { other ->
                other.isVisibleToUser && other.isEnabled && other.isClickable &&
                    other.index != target.index &&
                    rectsOverlap(other.bounds, b) &&
                    !isAncestorOrSame(nodes, other.index, target.index)
            }
        ) {
            return MatchDecision.None
        }
        return MatchDecision.ClickNode(
            target.index,
            b,
            BlockType.SPLASH_SKIP,
            "有道词典 · 开屏跳过倒计时",
            semanticOnly = true,
            allowGestureEscalationOnNoEffect = false
        )
    }

    private fun hasAdSettingsScreenSignal(nodes: List<UiNodeSnapshot>): Boolean {
        for (node in nodes) {
            if (!node.isVisibleToUser) continue
            for (raw in node.candidateLabels) {
                val compact = SplashTextNormalizer.compact(raw)
                if (compact.isEmpty()) continue
                if (AD_SETTINGS_SCREEN_CUES.any { cue -> compact.contains(cue, ignoreCase = true) }) {
                    return true
                }
            }
        }
        return false
    }

    private fun hasOnboardingOrAgreementSignal(nodes: List<UiNodeSnapshot>): Boolean {
        for (node in nodes) {
            if (!node.isVisibleToUser) continue
            for (raw in node.candidateLabels) {
                val compact = SplashTextNormalizer.compact(raw)
                if (compact.isEmpty()) continue
                if (ONBOARDING_OR_AGREEMENT_CUES.any { cue -> compact.contains(cue, ignoreCase = true) }) {
                    return true
                }
            }
        }
        return false
    }

    private fun findSelfPromoCountdownSkip(
        nodes: List<UiNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): MatchDecision.ClickNode? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        if (hasProtectedAccessibilitySignal(nodes)) return null
        if (hasNormalAppNavigationUi(nodes, screenWidth, screenHeight)) return null
        if (hasAdSettingsScreenSignal(nodes)) return null
        if (hasOnboardingOrAgreementSignal(nodes)) return null

        val hasPromoCta = nodes.any { n ->
            n.isVisibleToUser &&
                n.bounds.isNonEmpty &&
                n.bounds.top >= screenHeight * 0.45f &&
                n.candidateLabels.any { raw ->
                    val compact = SplashTextNormalizer.compact(raw)
                    !isAntiAdLabel(compact) &&
                        SPLASH_PROMO_CTA_CUES.any { cue -> compact.contains(cue, ignoreCase = true) }
                }
        }

        fun isCompactSize(b: UiRect): Boolean =
            b.isNonEmpty &&
                b.left >= 0 && b.top >= 0 && b.right <= screenWidth && b.bottom <= screenHeight &&
                b.width <= screenWidth * 0.38f && b.height <= screenHeight * 0.10f

        fun isTopCorner(b: UiRect): Boolean {
            if (!isCompactSize(b)) return false
            val inTopRight = b.bottom <= screenHeight * 0.22f && b.left >= screenWidth * 0.62f
            val inTopLeft = b.bottom <= screenHeight * 0.22f && b.right <= screenWidth * 0.38f
            return inTopRight || inTopLeft
        }

        fun isBottomRightCorner(b: UiRect): Boolean =
            isCompactSize(b) &&
                b.top >= screenHeight * 0.72f &&
                b.bottom <= screenHeight * 0.98f &&
                b.left >= screenWidth * 0.55f

        fun isAllowedCorner(b: UiRect): Boolean =
            isTopCorner(b) || (hasPromoCta && isBottomRightCorner(b))

        val candidates = mutableSetOf<Int>()
        for (node in nodes) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val cls = node.className.orEmpty()
            if (cls.contains("EditText", ignoreCase = true)) continue
            if (!isAllowedCorner(node.bounds)) continue
            val matchesExplicitCountdown = node.candidateLabels.any { raw ->
                val norm = SplashTextNormalizer.normalize(raw)
                norm.isNotEmpty() &&
                    norm.length <= 16 &&
                    !isExcludedPhrase(norm) &&
                    explicitCountdownSkipRegex.matches(norm)
            }
            if (!matchesExplicitCountdown) continue

            val clickIdx = resolveClickableIndex(nodes, node.index)
            val target = nodes[clickIdx]
            if (!target.isClickable || !target.isVisibleToUser || !target.isEnabled) continue
            if (!isAllowedCorner(target.bounds)) continue
            if (target.candidateLabels.any { isExcludedPhrase(it) }) continue
            candidates.add(clickIdx)
        }

        val uniqueIdx = candidates.singleOrNull() ?: return null
        val target = nodes[uniqueIdx]
        if (hasAdjacentCommercialDangerNode(nodes, target, screenWidth, screenHeight)) return null
        return MatchDecision.ClickNode(
            nodeIndex = uniqueIdx,
            bounds = target.bounds,
            blockType = BlockType.SPLASH_SKIP,
            ruleLabel = "开屏活动 · 倒计时跳过"
        )
    }

    private fun hasAdjacentCommercialDangerNode(
        nodes: List<UiNodeSnapshot>,
        target: UiNodeSnapshot,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val tb = target.bounds
        val maxDx = (screenWidth * 0.16f).toInt().coerceAtLeast(100)
        val maxDy = (screenHeight * 0.08f).toInt().coerceAtLeast(80)
        val dangerCues = listOf(
            "vip", "去广告", "免广告", "开通会员", "会员",
            "立即支付", "确认支付", "立即购买", "开通", "续费", "充值",
            "立即获取", "立即下载"
        )
        return nodes.any { other ->
            if (!other.isVisibleToUser || !other.bounds.isNonEmpty) return@any false
            val hasDanger = other.candidateLabels.any { raw ->
                val compact = SplashTextNormalizer.compact(raw)
                dangerCues.any { cue -> compact.contains(cue, ignoreCase = true) }
            }
            if (!hasDanger) return@any false
            if (other.index == target.index || isAncestorOrSame(nodes, target.index, other.index) ||
                isAncestorOrSame(nodes, other.index, target.index) || rectsOverlap(tb, other.bounds)
            ) {
                return@any true
            }
            val dx = maxOf(0, maxOf(tb.left - other.bounds.right, other.bounds.left - tb.right))
            val dy = maxOf(0, maxOf(tb.top - other.bounds.bottom, other.bounds.top - tb.bottom))
            dx <= maxDx && dy <= maxDy
        }
    }

    internal fun hasNormalAppNavigationUi(
        nodes: List<UiNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val effH = if (screenHeight > 0) screenHeight else maxOf(nodes.maxOfOrNull { it.bounds.bottom } ?: 0, 1280)
        val effW = if (screenWidth > 0) screenWidth else maxOf(nodes.maxOfOrNull { it.bounds.right } ?: 0, 720)
        var bottomTabs = 0
        var totalTabs = 0
        for (node in nodes) {
            if (!node.isVisibleToUser) continue
            for (raw in node.candidateLabels) {
                val compact = SplashTextNormalizer.compact(raw)
                if (compact.isEmpty()) continue
                if (node.bounds.isNonEmpty && node.bounds.bottom <= effH * 0.40f &&
                    SEARCH_BAR_CUES.any { cue -> compact.contains(cue, ignoreCase = true) }
                ) {
                    return true
                }
                if (compact in NORMAL_APP_TAB_LABELS) {
                    totalTabs++
                    if (node.bounds.isNonEmpty && node.bounds.top >= effH * 0.88f) {
                        bottomTabs++
                    }
                }
                if (node.bounds.isNonEmpty &&
                    node.bounds.bottom <= effH * 0.16f &&
                    node.bounds.right <= effW * 0.72f &&
                    compact in TOP_NAV_ACTION_LABELS
                ) {
                    return true
                }
            }
        }
        return bottomTabs >= 2 || totalTabs >= 3
    }

    private fun findJumpConfirmationCancel(nodes: List<UiNodeSnapshot>, adContext: Boolean): MatchDecision.ClickNode? {
        // 弹窗节点树通常较小，过滤正常内容大页面，降低误点搜索栏“取消”的风险
        if (nodes.size > 48) return null

        val visibleLabels = nodes.asSequence()
            .filter { it.isVisibleToUser }
            .flatMap { it.candidateLabels.asSequence() }
            .map { SplashTextNormalizer.normalize(it) }
            .filter { it.length in 2..90 }
            .toList()

        val hasJumpHint = visibleLabels.any { label ->
            rules.jumpDialogHints.any { hint -> label.contains(hint, ignoreCase = true) }
        }
        if (!hasJumpHint) return null
        // Generic "是否允许打开 + 取消" also appears in legitimate upload/share flows.
        if (!adContext) return null

        // 如果弹窗明确提示前往支付宝/微信/云闪付等安全支付或常用工具，放行不拦截
        val mentionsSafeTarget = visibleLabels.any { label ->
            rules.jumpDialogSafeTargetHints.any { safe -> label.contains(safe, ignoreCase = true) }
        }
        if (mentionsSafeTarget) return null

        val cancelNode = nodes.firstOrNull { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
            node.candidateLabels.any { raw ->
                val label = SplashTextNormalizer.normalize(raw)
                label.length <= 10 && rules.jumpDialogCancelLabels.any { cancelLabel ->
                    label.equals(cancelLabel, ignoreCase = true)
                }
            }
        } ?: return null

        val clickIdx = resolveClickableIndex(nodes, cancelNode.index)
        return MatchDecision.ClickNode(
            nodeIndex = clickIdx,
            bounds = nodes[clickIdx].bounds,
            blockType = BlockType.DIALOG_CANCEL,
            ruleLabel = "广告跳转确认窗取消"
        )
    }

    private fun matchSkipLabel(
        node: UiNodeSnapshot,
        chineseKeywords: List<String>,
        screenWidth: Int,
        screenHeight: Int
    ): String? {
        if (!node.isVisibleToUser || !node.isEnabled) return null
        val cls = node.className.orEmpty()
        if (cls.contains("EditText", ignoreCase = true)) return null
        if (!isReasonableButtonBounds(node.bounds, screenWidth, screenHeight)) return null
        if (node.candidateLabels.any { isExcludedPhrase(it) }) return null

        for (raw in node.candidateLabels) {
            val label = SplashTextNormalizer.normalize(raw)
            if (label.isEmpty() || label.length > 16) continue
            if (isExcludedPhrase(label)) continue

            if (countdownSkipRegex.matches(label)) return label

            val matchedCn = chineseKeywords.any { kw ->
                label.equals(kw, ignoreCase = true)
            }
            if (matchedCn) return label
        }
        return null
    }

    private fun isReasonableButtonBounds(
        bounds: UiRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0 || !bounds.isNonEmpty) return true
        val tooWide = bounds.width > (screenWidth * 0.58f)
        val tooTall = bounds.height > (screenHeight * 0.22f)
        return !tooWide && !tooTall
    }

    private fun isExcludedPhrase(label: String): Boolean {
        if (label.isEmpty()) return false
        if (isBuiltinExcludedPhrase(label)) return true
        val norm = SplashTextNormalizer.normalize(label)
        val compact = SplashTextNormalizer.compact(norm)
        return rules.excludedSkipPhrases.any { phrase ->
            val p = SplashTextNormalizer.compact(phrase)
            p.isNotEmpty() && (norm.contains(phrase, ignoreCase = true) || compact.contains(p, ignoreCase = true))
        }
    }

    private fun hasCommercialAncestorDanger(label: String): Boolean {
        val compact = SplashTextNormalizer.compact(label)
        if (compact.isEmpty()) return false
        return COMMERCIAL_ANCESTOR_DANGER_CUES.any { cue -> compact.contains(cue, ignoreCase = true) }
    }

    private fun resolveSafeSplashClickIndex(
        nodes: List<UiNodeSnapshot>,
        startIndex: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Int {
        if (startIndex !in nodes.indices) return startIndex
        if (nodes[startIndex].isClickable) return startIndex
        var idx = nodes[startIndex].parentIndex
        var steps = 1
        while (idx in nodes.indices && steps <= 4) {
            val candidate = nodes[idx]
            if (screenWidth > 0 && screenHeight > 0 && candidate.bounds.isNonEmpty) {
                val oversized = candidate.bounds.width > screenWidth * 0.48f ||
                    candidate.bounds.height > screenHeight * 0.14f ||
                    !isReasonableButtonBounds(candidate.bounds, screenWidth, screenHeight)
                if (oversized) return startIndex
            }
            if (candidate.isClickable) {
                val selfSafe = candidate.isVisibleToUser &&
                    candidate.isEnabled &&
                    candidate.candidateLabels.none { isExcludedPhrase(it) || hasCommercialAncestorDanger(it) }
                if (!selfSafe) return startIndex
                val hasDangerousOtherDescendant = nodes.any { other ->
                    other.isVisibleToUser &&
                        other.index != idx &&
                        other.index != startIndex &&
                        isAncestorOrSame(nodes, idx, other.index) &&
                        !isAncestorOrSame(nodes, startIndex, other.index) &&
                        !isAncestorOrSame(nodes, other.index, startIndex) &&
                        other.candidateLabels.any { isExcludedPhrase(it) || hasCommercialAncestorDanger(it) }
                }
                return if (hasDangerousOtherDescendant) startIndex else idx
            }
            val parent = candidate.parentIndex
            if (parent !in nodes.indices || parent == idx) break
            idx = parent
            steps++
        }
        return startIndex
    }

    private fun resolveClickableIndex(nodes: List<UiNodeSnapshot>, startIndex: Int): Int {
        var idx = startIndex
        var steps = 0
        while (idx in nodes.indices && steps < 4) {
            if (nodes[idx].isClickable) return idx
            val parent = nodes[idx].parentIndex
            if (parent !in nodes.indices) break
            idx = parent
            steps++
        }
        return startIndex
    }

    companion object {
        private const val COUNTDOWN_NUM = """(?:1[0-2]|0?[0-9])"""
        private const val COUNTDOWN_UNIT = """(?:\s*(?:秒|[sS]))?"""
        private const val COUNTDOWN_TOKEN = """(?:\($COUNTDOWN_NUM$COUNTDOWN_UNIT\)|$COUNTDOWN_NUM$COUNTDOWN_UNIT)"""
        private const val SEP = """[|｜·•/:\-—]"""
        private const val SKIP_CORE = """(?:(?:点击)?(?:跳过此广告|跳过广告|关闭广告|跳过开屏|跳过)|\bskip(?:\s+ad)?\b)"""

        // 精确匹配开屏倒计时/跳过按钮："跳过", "3s 跳过", "跳过 02", "跳过/3", "跳过(3)", "5秒跳过广告", "点击跳过此广告", "Skip", "Skip Ad", "Skip 3s", "10s Skip"
        // 明确排除 "Skip 15s"（视频快进）、"Skip next"、"Skipping" 等误判
        internal val countdownSkipRegex = Regex(
            pattern = """^(?:$COUNTDOWN_TOKEN\s*$SEP?\s*$SKIP_CORE|$SKIP_CORE(?:\s*$SEP?\s*$COUNTDOWN_TOKEN)?)$""",
            option = RegexOption.IGNORE_CASE
        )

        internal val explicitCountdownSkipRegex = Regex(
            pattern = """^(?:$COUNTDOWN_TOKEN\s*$SEP?\s*$SKIP_CORE|$SKIP_CORE\s*$SEP?\s*$COUNTDOWN_TOKEN)$""",
            option = RegexOption.IGNORE_CASE
        )

        private val closeCountdown = Regex(
            pattern = """^关闭\s*$SEP?\s*$COUNTDOWN_TOKEN$""",
            option = RegexOption.IGNORE_CASE
        )

        private val youdaoCountdown = Regex(
            pattern = """^(?:(?:点击)?跳过\s*$SEP?\s*$COUNTDOWN_TOKEN|$COUNTDOWN_TOKEN\s*$SEP?\s*(?:点击)?跳过)$""",
            option = RegexOption.IGNORE_CASE
        )

        private val JUMP_STORE_REGEX = Regex(
            """(?:跳转[至到]?|前往|进入)[\p{L}0-9·]{1,24}(?:旗舰店|专营店|店铺)"""
        )

        private val DIRECT_AD_SKIP_LABELS = setOf(
            "跳过广告",
            "跳过此广告",
            "点击跳过广告",
            "点击跳过此广告",
            "关闭广告",
            "跳过开屏"
        )

        // Aligned with SplashAdDisclosure.protectedActions plus permission/payment/auth/picker cues.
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
            "支付授权",
            "支付密码",
            "指纹支付",
            "刷脸支付",
            "免密支付",
            "立即付款",
            "确认付款",
            "付款码",
            "收款码",
            "微信支付",
            "支付宝支付",
            "云闪付",
            "银行卡",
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
            // Destructive confirmations
            "确认卸载",
            "是否卸载",
            "卸载应用",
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

        private val PROTECTED_VIEW_ID_HINTS = listOf(
            "permission_allow",
            "permission_deny",
            "password"
        )

        private val ANTI_AD_LABELS = listOf(
            "一键免广告",
            "免广告",
            "去广告",
            "无广告",
            "广告设置",
            "广告屏蔽",
            "广告管理",
            "关闭个性化广告",
            "个性化广告",
            "广告拦截",
            "拦截广告",
            "屏蔽广告",
            "广告过滤",
            "过滤广告",
            "广告特权",
            "跳过广告特权",
            "不可跳过",
            "无法跳过",
            "不能跳过",
            "举报广告",
            "投诉广告"
        )

        private val BUILTIN_EXCLUDED_SKIP_PHRASES = listOf(
            "奖励跳过",
            "看视频跳过",
            "开通vip跳过",
            "免广告跳过",
            "跳过广告特权",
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
            "暂时跳过"
        )

        private val STANDARD_AD_BADGES_LOWER = setOf(
            "广告",
            "品牌广告",
            "互动广告",
            "开屏广告",
            "推荐广告",
            "热启动广告",
            "商业广告",
            "商业推广",
            "推广广告",
            "赞助",
            "赞助内容",
            "广告主",
            "公益广告",
            "创意广告",
            "美数广告",
            "腾讯广告",
            "百度广告",
            "穿山甲广告",
            "快手广告",
            "华为广告",
            "小米广告",
            "oppo广告",
            "vivo广告",
            "荣耀广告",
            "微博广告",
            "知乎广告",
            "哔哩哔哩广告",
            "章鱼广告"
        )

        private val SDK_AND_PRELOAD_BADGE_CUES = listOf(
            "穿山甲",
            "巨量引擎",
            "优量汇",
            "广点通",
            "百青藤",
            "快手联盟",
            "鲸鸿动能",
            "阿里妈妈",
            "Sigmob",
            "倍孜",
            "美数",
            "已Wi-Fi预加载",
            "Wi-Fi预加载",
            "已WLAN预加载",
            "免流量预加载",
            "关闭此广告",
            "为什么看到此广告",
            "了解广告"
        )

        private val LAUNCH_AD_MOTION_CUES = listOf(
            "摇一摇",
            "摇动手机",
            "晃动手机",
            "摇晃手机",
            "轻摇手机",
            "晃一晃",
            "扭一扭",
            "扭动手机",
            "左右扭动",
            "转动手机",
            "旋转手机",
            "翻转手机",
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
            "点击屏幕或摇动",
            "点击屏幕或上滑",
            "点击图片或摇动",
            "点击图片或滑动",
            "全屏可点",
            "点击全屏",
            "向上滑动",
            "向上滑一滑",
            "上滑查看",
            "上滑跳转",
            "上滑进入",
            "上滑打开",
            "上滑解锁",
            "上滑/点击",
            "滑动屏幕",
            "滑动页面",
            "滑一滑",
            "划一划",
            "擦一擦",
            "刮一刮",
            "向右滑动",
            "向左滑动"
        )

        private val LAUNCH_AD_JUMP_CUES = listOf(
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
            "跳转至详情页",
            "跳转详情页",
            "跳转到详情页",
            "前往详情页面",
            "前往详情页",
            "进入详情页",
            "点击跳转至详情",
            "点击跳转详情",
            "点击跳转至",
            "点击查看详情",
            "上滑/点击查看详情",
            "跳转至落地页",
            "跳转落地页",
            "前往官方旗舰店",
            "进入官方旗舰店",
            "互动跳转",
            "即将跳转",
            "点击了解更多",
            "点击跳转第三方应用",
            "第三方应用"
        )

        private val SPLASH_PROMO_CTA_CUES = listOf(
            "立即参与",
            "立即参加",
            "马上参与",
            "参与活动",
            "立即了解",
            "了解更多",
            "查看详情",
            "了解详情",
            "立即体验",
            "抢先体验",
            "马上体验",
            "开启体验",
            "点击试用",
            "立即领取",
            "免费领取",
            "点击领取",
            "马上领取",
            "立即逛逛",
            "去逛逛",
            "逛一逛",
            "去看看",
            "点击查看",
            "立即查看",
            "去查看",
            "点击进入",
            "立即进入",
            "进入会场",
            "进入活动",
            "进入专区",
            "立即前往",
            "点击前往",
            "立即抢购",
            "马上抢购",
            "马上抢",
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
            "立即预约",
            "抢先预约",
            "立即探索",
            "探索更多",
            "立即观看",
            "立即收听",
            "向上滑动",
            "向上滑一滑",
            "滑动屏幕"
        )

        private val COMMERCIAL_ANCESTOR_DANGER_CUES = listOf(
            "vip",
            "去广告",
            "免广告",
            "开通",
            "会员",
            "购买",
            "付费",
            "支付",
            "续费",
            "充值",
            "立即获取",
            "立即下载",
            "立即打开",
            "立即领取",
            "查看详情",
            "跳转"
        )

        private val AD_SETTINGS_SCREEN_CUES = listOf(
            "广告设置",
            "广告管理",
            "广告屏蔽",
            "关闭个性化广告",
            "个性化广告",
            "广告拦截",
            "拦截广告",
            "广告过滤",
            "过滤广告"
        )

        private val ONBOARDING_OR_AGREEMENT_CUES = listOf(
            "欢迎使用",
            "隐私政策",
            "用户协议",
            "服务协议",
            "隐私保护",
            "新手引导",
            "功能引导",
            "使用引导",
            "同意并继续",
            "同意并进入",
            "同意协议",
            "阅读并同意",
            "请阅读并同意",
            "青少年模式",
            "未成年人保护"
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

        internal fun isAntiAdLabelText(compactLabel: String): Boolean {
            if (compactLabel.isEmpty()) return false
            return ANTI_AD_LABELS.any { phrase -> compactLabel.contains(phrase, ignoreCase = true) }
        }

        internal fun isBuiltinExcludedPhrase(label: String): Boolean {
            if (label.isEmpty()) return false
            val compact = SplashTextNormalizer.compact(label)
            if (compact.isEmpty()) return false
            return BUILTIN_EXCLUDED_SKIP_PHRASES.any { phrase ->
                compact.contains(phrase, ignoreCase = true)
            }
        }

        internal fun isStrongAdBadgeText(norm: String, compact: String): Boolean {
            if (compact.isEmpty() || isAntiAdLabelText(compact)) return false
            if (norm == "AD" || norm == "Ad" ||
                norm.equals("Sponsored", ignoreCase = true) ||
                norm.equals("Advertisement", ignoreCase = true)
            ) {
                return true
            }
            if (compact.lowercase() in STANDARD_AD_BADGES_LOWER) return true
            if (compact.length <= 10 &&
                (compact.startsWith("广告") || compact.endsWith("广告")) &&
                !isBuiltinExcludedPhrase(norm) &&
                !countdownSkipRegex.matches(norm)
            ) {
                return true
            }
            if (compact.length <= 18 &&
                !compact.contains('“') && !compact.contains('”') &&
                !compact.contains('「') && !compact.contains('」') &&
                SDK_AND_PRELOAD_BADGE_CUES.any { cue -> compact.contains(cue, ignoreCase = true) }
            ) {
                return true
            }
            return false
        }
    }
}
