package com.qingping.app.engine

import com.qingping.app.model.BlockType

sealed interface MatchDecision {
    data class ClickNode(
        val nodeIndex: Int,
        val bounds: UiRect,
        val blockType: BlockType,
        val ruleLabel: String,
        val semanticOnly: Boolean = false,
        val scopedRule: Boolean = false
    ) : MatchDecision

    data class TapNormalized(
        val xRatio: Float,
        val yRatio: Float,
        val blockType: BlockType,
        val ruleLabel: String
    ) : MatchDecision

    data object None : MatchDecision
}

class SkipRuleMatcher(private val rules: SkipRuleConfig) {

    // 精确匹配开屏倒计时/跳过按钮："跳过", "3s 跳过", "跳过 5s", "跳过(3)", "5秒跳过广告", "Skip", "Skip 3s", "3s Skip"
    // 明确排除 "Skip 15s"（视频快进）、"Skip next"、"Skipping" 等误判
    private val countdownSkipRegex = Regex(
        pattern = """^([0-9]\s*[sS秒]?\s*[|｜·]?\s*)?(跳过|跳过广告|关闭广告|跳过开屏|\bskip\b)(\s*[|｜·]?\s*\(?[0-9]\s*[sS秒]?\)?)?$""",
        option = RegexOption.IGNORE_CASE
    )

    private val explicitCountdownSkipRegex = Regex(
        pattern = """^([0-9]\s*[sS秒]?\s*[|｜·]?\s*(跳过|跳过广告|关闭广告|跳过开屏|\bskip\b)|(跳过|跳过广告|关闭广告|跳过开屏|\bskip\b)\s*[|｜·]?\s*\(?[0-9]\s*[sS秒]?\)?)$""",
        option = RegexOption.IGNORE_CASE
    )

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
    fun needsScopedVersion(packageName: String, activity: String?): Boolean =
        activity != null && rules.appRulesByPackage[packageName]?.scopedSplash?.activityName == activity

    fun isAdActivity(name: String?): Boolean = name?.substringAfterLast('.') in adActivityNames

    private val closeCountdown = Regex("""^关闭\s*[0-9]\s*(?:秒|[sS])?$""")
    private fun hasLabel(nodes: List<UiNodeSnapshot>, label: String) = nodes.any {
        it.isVisibleToUser && it.candidateLabels.any { text -> text == label }
    }

    fun hasLaunchAdEvidence(nodes: List<UiNodeSnapshot>): Boolean {
        val visibleLabels = nodes.asSequence()
            .filter { it.isVisibleToUser }
            .flatMap { it.candidateLabels.asSequence() }
            .map { it.replace(WHITESPACE_REGEX, "") }
            .filter { it.isNotEmpty() && !isAntiAdLabel(it) }
            .toList()
        if (visibleLabels.isEmpty()) return false

        val hasClassicBadge = visibleLabels.any { it == "广告" || it == "开屏广告" || it == "美数广告" }
        val hasRecommendationWithStrongCue = visibleLabels.any { it == "推荐广告" } &&
            visibleLabels.any { label ->
                LAUNCH_AD_STRONG_CUES.any { cue -> label.contains(cue, ignoreCase = true) }
            }

        val inferredHeight = maxOf(nodes.maxOfOrNull { it.bounds.bottom } ?: 0, 1280)
        val hasLowerHalfSwipeUp = nodes.any { n ->
            n.isVisibleToUser &&
                n.bounds.isNonEmpty &&
                n.bounds.top >= inferredHeight * 0.45f &&
                n.candidateLabels.any { raw ->
                    val compact = raw.replace(WHITESPACE_REGEX, "")
                    !isAntiAdLabel(compact) && (compact.contains("向上滑动") || compact.contains("向上滑一滑"))
                }
        }
        val hasDirectSplashDestination = visibleLabels.any { label ->
            LAUNCH_AD_DIRECT_DEST_CUES.any { cue -> label.contains(cue, ignoreCase = true) }
        }
        val hasShakePhone = visibleLabels.any { label -> label.contains("摇动手机") }
        val hasExplicitCountdownSkip = nodes.any { n ->
            n.isVisibleToUser && n.isEnabled && n.candidateLabels.any {
                !isExcludedPhrase(it) && explicitCountdownSkipRegex.matches(it.trim())
            }
        }

        val hasInteractiveSplashCue = !hasNormalAppNavigationUi(nodes, 0, inferredHeight) && (
            (hasDirectSplashDestination && (hasShakePhone || hasLowerHalfSwipeUp)) ||
                (hasLowerHalfSwipeUp && hasExplicitCountdownSkip)
            )

        if (!hasClassicBadge && !hasRecommendationWithStrongCue && !hasInteractiveSplashCue) return false

        return hasRecommendationWithStrongCue ||
            hasInteractiveSplashCue ||
            visibleLabels.any { label ->
                LAUNCH_AD_ACTION_CUES.any { cue -> label.contains(cue, ignoreCase = true) }
            } ||
            hasLowerHalfSwipeUp ||
            nodes.any { n ->
                n.isVisibleToUser && n.isEnabled && n.candidateLabels.any { countdownSkipRegex.matches(it) }
            }
    }

    private fun isAntiAdLabel(compactLabel: String): Boolean {
        return ANTI_AD_LABELS.any { phrase -> compactLabel.contains(phrase, ignoreCase = true) }
    }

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
                val compact = rawLabel.replace(WHITESPACE_REGEX, "")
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
    ): Boolean {
        if (nodes.isEmpty()) return false
        if (packageName == "com.youdao.dict" && hasUnsafeYoudaoVipLayout(nodes, screenWidth, screenHeight)) {
            return true
        }
        return SplashAdDisclosure.hasUnsafeTemplateConflict(nodes, screenWidth, screenHeight)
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
        if (packageName == "com.youdao.dict" && nodes.any { n -> n.isVisibleToUser &&
                n.candidateLabels.any { youdaoVip.containsMatchIn(it) } }) {
            return if (splashSkipEnabled && withinSplashWindow) findYoudaoSkip(nodes, screenWidth, screenHeight)
                else MatchDecision.None
        }
        SplashAdDisclosure.match(nodes, screenWidth, screenHeight, splashSkipEnabled && withinSplashWindow)?.let { return it }

        // 1. 仅在保护窗内拦截外部跳转确认弹窗，且放行支付宝/微信等安全支付跳转
        if (mistapGuardEnabled && withinMistapDialogWindow) {
            val dialogMatch = findJumpConfirmationCancel(nodes, isAdActivity(activityName) || hasLaunchAdEvidence(nodes))
            if (dialogMatch != null) return dialogMatch
        }

        if (!splashSkipEnabled) return MatchDecision.None

        val isSplashActivity = isAdActivity(activityName)
        if (!withinSplashWindow && !isSplashActivity) {
            return MatchDecision.None
        }

        val appRule = rules.appRulesByPackage[packageName]
        if (packageName == "com.Qunar" && withinSplashWindow &&
            hasLabel(nodes, "广告") && hasLabel(nodes, "点击跳转第三方应用")) {
            val close = nodes.firstOrNull { n ->
                n.isVisibleToUser && n.isEnabled && n.bounds.isNonEmpty &&
                    n.bounds.width < screenWidth * 0.42f && n.bounds.height < screenHeight * 0.15f &&
                    n.candidateLabels.any { closeCountdown.matches(it) }
            }
            if (close != null) return MatchDecision.ClickNode(close.index, close.bounds,
                BlockType.SPLASH_SKIP, "去哪儿 · 开屏广告关闭倒计时")
        }

        // Scoped opt-in packs never broaden legacy keywords, parent clicks, or gesture fallback.
        val scoped = appRule?.scopedSplash
        if (scoped != null && scoped.activityName == scopedLaunchActivity && scopedLaunchActivity == activityName &&
            scoped.versionName == scopedAppVersion &&
            nodes.any { it.viewId == scoped.evidenceViewId && it.isVisibleToUser && it.bounds.isNonEmpty } &&
            withinSplashWindow && !hasProtectedAccessibilitySignal(nodes) &&
            !isSplashTemplateSafetyVetoed(packageName, nodes, screenWidth, screenHeight) &&
            hasLaunchAdEvidence(nodes) && !hasNormalAppNavigationUi(nodes, screenWidth, screenHeight)) {
            val candidates = nodes.filter { n ->
                n.isVisibleToUser && n.isEnabled && n.isClickable && n.viewId in appRule.viewIds &&
                    n.className == "android.widget.TextView" && n.childCount == 0 &&
                    isReasonableButtonBounds(n.bounds, screenWidth, screenHeight) &&
                    n.candidateLabels.none { isExcludedPhrase(it) } &&
                    n.text?.trim()?.let { it.length <= 14 && it.contains("跳过") && countdownSkipRegex.matches(it) } == true
            }
            if (candidates.size == 1) {
                val n = candidates.single()
                return MatchDecision.ClickNode(n.index, n.bounds, BlockType.SPLASH_SKIP,
                    "限定开屏规则 · ${appRule.appName}", semanticOnly = true, scopedRule = true)
            }
        }

        // 2. 应用专属控件 ID 精确匹配（仅在开屏窗/开屏页内执行，防止误点应用内正常关闭按钮）
        if (appRule != null && appRule.scopedSplash == null && appRule.viewIds.isNotEmpty()) {
            val matched = nodes.firstOrNull { node ->
                node.isVisibleToUser &&
                    node.isEnabled &&
                    node.viewId != null &&
                    node.viewId in appRule.viewIds &&
                    node.candidateLabels.none { isExcludedPhrase(it) } &&
                    isReasonableButtonBounds(node.bounds, screenWidth, screenHeight)
            }
            if (matched != null) {
                val clickIdx = resolveClickableIndex(nodes, matched.index)
                return MatchDecision.ClickNode(
                    nodeIndex = clickIdx,
                    bounds = nodes[clickIdx].bounds,
                    blockType = BlockType.SPLASH_SKIP,
                    ruleLabel = "专属规则 · ${appRule.appName}"
                )
            }
        }

        // 3. 关键词 + 倒计时正则匹配（同时检查 text 与 contentDescription）
        val chineseKeywords = (appRule?.keywords.orEmpty() + rules.globalSkipKeywords)
            .filter { kw -> kw.any { it.code > 127 } }
            .distinct()

        for (node in nodes) {
            val matchedLabel = matchSkipLabel(node, chineseKeywords, screenWidth, screenHeight)
            if (matchedLabel != null && (isSplashActivity || hasLaunchAdEvidence(nodes) ||
                    matchedLabel in setOf("跳过广告", "关闭广告", "跳过开屏"))) {
                val clickIdx = resolveClickableIndex(nodes, node.index)
                return MatchDecision.ClickNode(
                    nodeIndex = clickIdx,
                    bounds = nodes[clickIdx].bounds,
                    blockType = BlockType.SPLASH_SKIP,
                    ruleLabel = "广告跳过控件"
                )
            }
        }

        // 3b. 开屏自推广活动页倒计时跳过（仅开屏窗内，要求明确倒计时数字+角落紧凑按钮+开屏推广CTA+无普通导航/受保护UI）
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
                ruleLabel = "坐标兜底 · ${appRule.appName}"
            )
        }

        return MatchDecision.None
    }

    private val youdaoVip = Regex("""VIP\s*去广告""", RegexOption.IGNORE_CASE)
    private val youdaoVipLabel = Regex("""^VIP\s*去广告\s*[>›»]?$""", RegexOption.IGNORE_CASE)
    private val youdaoCountdown = Regex(
        """^(?:跳过\s*[|｜·]?\s*[0-9]\s*(?:[sS秒])?|[0-9]\s*(?:[sS秒])?\s*[|｜·]?\s*跳过)$"""
    )

    private fun rectsOverlap(a: UiRect, b: UiRect): Boolean =
        a.isNonEmpty && b.isNonEmpty && a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    private fun isAncestorOrSame(nodes: List<UiNodeSnapshot>, ancestorIdx: Int, nodeIdx: Int): Boolean {
        var idx = nodeIdx
        var steps = 0
        while (idx in nodes.indices && steps < 16) {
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
            n.isVisibleToUser && n.candidateLabels.any { youdaoVip.containsMatchIn(it) }
        }
        if (vips.isEmpty()) return false
        val effW = if (w > 0) w else 1080
        val effH = if (h > 0) h else 2400

        for (n in nodes) {
            if (!n.isVisibleToUser) continue
            val hasSkipToken = n.candidateLabels.any { raw ->
                val trimmed = raw.trim()
                youdaoCountdown.matches(trimmed) ||
                    countdownSkipRegex.matches(trimmed) ||
                    trimmed.contains("跳过") ||
                    trimmed.contains("skip", ignoreCase = true)
            }
            if (!hasSkipToken) continue

            // Merged "跳过 3 VIP去广告" or VIP label on the skip node itself
            if (n.candidateLabels.any { youdaoVip.containsMatchIn(it) }) return true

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
        val vips = nodes.filter { n -> n.isVisibleToUser && compactTop(n.bounds) &&
            n.candidateLabels.any { youdaoVipLabel.matches(it.trim()) } }

        // 1. 顶部并排布局：独立倒计时按钮紧贴 VIP 去广告按钮左侧
        val topSkip = nodes.singleOrNull { n -> n.isVisibleToUser && n.isEnabled && compactTop(n.bounds) &&
            n.candidateLabels.any { youdaoCountdown.matches(it.trim()) } &&
            n.candidateLabels.none { youdaoVip.containsMatchIn(it) || isExcludedPhrase(it) } &&
            vips.any { beside(n.bounds, it.bounds) } }
        if (topSkip != null) {
            // 文字可能位于按钮内，绝不把包含右侧付费按钮的公共容器当点击目标。
            val target = nodes[resolveClickableIndex(nodes, topSkip.index)]
            val b = target.bounds
            if (target.isClickable && target.isVisibleToUser && target.isEnabled && compactTop(b) &&
                target.candidateLabels.none { youdaoVip.containsMatchIn(it) || isExcludedPhrase(it) } &&
                b.left <= topSkip.bounds.left && b.right >= topSkip.bounds.right &&
                b.top <= topSkip.bounds.top && b.bottom >= topSkip.bounds.bottom &&
                vips.any { beside(b, it.bounds) } && vips.none { rectsOverlap(b, it.bounds) } &&
                vips.none { resolveClickableIndex(nodes, it.index) == target.index || isAncestorOrSame(nodes, target.index, it.index) }
            ) {
                return MatchDecision.ClickNode(target.index, b, BlockType.SPLASH_SKIP, "有道词典 · 开屏跳过倒计时", semanticOnly = true)
            }
            return MatchDecision.None
        }

        // 2. 顶部 VIP 去广告 + 右下角独立倒计时跳过（与 VIP 远距分离、绝不共用可点击父容器）
        if (vips.isEmpty() || hasProtectedAccessibilitySignal(nodes) || hasUnsafeYoudaoVipLayout(nodes, w, h)) {
            return MatchDecision.None
        }
        val bottomSkip = nodes.singleOrNull { n ->
            n.isVisibleToUser && n.isEnabled && compactBottomRight(n.bounds) &&
                n.candidateLabels.any { youdaoCountdown.matches(it.trim()) } &&
                n.candidateLabels.none { youdaoVip.containsMatchIn(it) || isExcludedPhrase(it) }
        } ?: return MatchDecision.None

        val target = nodes[resolveClickableIndex(nodes, bottomSkip.index)]
        val b = target.bounds
        if (!target.isClickable || !target.isVisibleToUser || !target.isEnabled || !compactBottomRight(b) ||
            target.candidateLabels.any { youdaoVip.containsMatchIn(it) || isExcludedPhrase(it) } ||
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
        return MatchDecision.ClickNode(target.index, b, BlockType.SPLASH_SKIP, "有道词典 · 开屏跳过倒计时", semanticOnly = true)
    }

    private fun findSelfPromoCountdownSkip(
        nodes: List<UiNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int
    ): MatchDecision.ClickNode? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        if (hasProtectedAccessibilitySignal(nodes)) return null
        if (hasNormalAppNavigationUi(nodes, screenWidth, screenHeight)) return null

        val hasPromoCta = nodes.any { n ->
            n.isVisibleToUser &&
                n.bounds.isNonEmpty &&
                n.bounds.top >= screenHeight * 0.45f &&
                n.candidateLabels.any { raw ->
                    val compact = raw.replace(WHITESPACE_REGEX, "")
                    !isAntiAdLabel(compact) &&
                        SPLASH_PROMO_CTA_CUES.any { cue -> compact.contains(cue) }
                }
        }
        if (!hasPromoCta) return null

        fun isCompactCorner(b: UiRect): Boolean {
            if (!b.isNonEmpty || b.left < 0 || b.top < 0 || b.right > screenWidth || b.bottom > screenHeight) return false
            if (b.width > screenWidth * 0.38f || b.height > screenHeight * 0.10f) return false
            val inTopRight = b.bottom <= screenHeight * 0.28f && b.left >= screenWidth * 0.50f
            val inTopLeft = b.bottom <= screenHeight * 0.28f && b.right <= screenWidth * 0.45f
            val inBottomRight = b.top >= screenHeight * 0.72f && b.bottom <= screenHeight * 0.98f && b.left >= screenWidth * 0.55f
            return inTopRight || inTopLeft || inBottomRight
        }

        val candidates = mutableSetOf<Int>()
        for (node in nodes) {
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val cls = node.className.orEmpty()
            if (cls.contains("EditText", ignoreCase = true)) continue
            if (!isCompactCorner(node.bounds)) continue
            val matchesExplicitCountdown = node.candidateLabels.any { label ->
                label.isNotEmpty() &&
                    label.length <= 12 &&
                    !isExcludedPhrase(label) &&
                    explicitCountdownSkipRegex.matches(label.trim())
            }
            if (!matchesExplicitCountdown) continue

            val clickIdx = resolveClickableIndex(nodes, node.index)
            val target = nodes[clickIdx]
            if (!target.isClickable || !target.isVisibleToUser || !target.isEnabled) continue
            if (!isCompactCorner(target.bounds)) continue
            if (target.candidateLabels.any { isExcludedPhrase(it) }) continue
            candidates.add(clickIdx)
        }

        val uniqueIdx = candidates.singleOrNull() ?: return null
        val target = nodes[uniqueIdx]
        return MatchDecision.ClickNode(
            nodeIndex = uniqueIdx,
            bounds = target.bounds,
            blockType = BlockType.SPLASH_SKIP,
            ruleLabel = "开屏活动 · 倒计时跳过"
        )
    }

    private fun hasNormalAppNavigationUi(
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
                val compact = raw.replace(WHITESPACE_REGEX, "")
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
            node.candidateLabels.any { label ->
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

        for (label in node.candidateLabels) {
            if (label.isEmpty() || label.length > 12) continue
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
        return rules.excludedSkipPhrases.any { phrase ->
            label.contains(phrase, ignoreCase = true)
        }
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
        private val WHITESPACE_REGEX = Regex("""\s+""")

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
            "屏蔽广告"
        )

        private val LAUNCH_AD_STRONG_CUES = listOf(
            "互动跳转",
            "扭动手机",
            "扭一扭",
            "摇动手机",
            "晃动手机",
            "点击跳转至详情",
            "前往详情页面",
            "前往详情页"
        )

        private val LAUNCH_AD_DIRECT_DEST_CUES = listOf(
            "前往详情页面",
            "前往详情页",
            "第三方应用"
        )

        private val LAUNCH_AD_ACTION_CUES = listOf(
            "点击跳转第三方应用",
            "第三方应用",
            "互动跳转",
            "扭动手机",
            "扭一扭",
            "摇动手机",
            "晃动手机",
            "向上滑一滑",
            "点击了解更多",
            "点击跳转至详情",
            "跳转详情页",
            "前往详情页面",
            "前往详情页"
        )

        private val SPLASH_PROMO_CTA_CUES = listOf(
            "立即参与",
            "立即参加",
            "马上参与",
            "立即了解",
            "了解更多",
            "查看详情",
            "立即体验",
            "点击试用",
            "立即领取",
            "立即逛逛",
            "去逛逛",
            "去看看",
            "点击查看",
            "立即前往",
            "向上滑动",
            "向上滑一滑"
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
    }
}
