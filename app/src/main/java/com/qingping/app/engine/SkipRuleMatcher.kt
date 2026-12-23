package com.qingping.app.engine

import com.qingping.app.model.BlockType

sealed interface MatchDecision {
    data class ClickNode(
        val nodeIndex: Int,
        val bounds: UiRect,
        val blockType: BlockType,
        val ruleLabel: String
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

    private val splashActivityHintRegex = Regex(
        pattern = """splash|welcome|launch|startup|advert|adactivity""",
        option = RegexOption.IGNORE_CASE
    )

    private val closeCountdown = Regex("""^关闭\s*[0-9]\s*(?:秒|[sS])?$""")
    private fun hasLabel(nodes: List<UiNodeSnapshot>, label: String) = nodes.any {
        it.isVisibleToUser && it.candidateLabels.any { text -> text == label }
    }

    fun hasLaunchAdEvidence(nodes: List<UiNodeSnapshot>): Boolean {
        val marked = hasLabel(nodes, "广告") || hasLabel(nodes, "开屏广告")
        if (!marked) return false
        return hasLabel(nodes, "点击跳转第三方应用") || nodes.any { n ->
            n.isVisibleToUser && n.isEnabled && n.candidateLabels.any { countdownSkipRegex.matches(it) }
        }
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
        withinMistapDialogWindow: Boolean = true
    ): MatchDecision {
        if (nodes.isEmpty()) return MatchDecision.None

        // 1. 仅在保护窗内拦截外部跳转确认弹窗，且放行支付宝/微信等安全支付跳转
        if (mistapGuardEnabled && withinMistapDialogWindow) {
            val explicitAdActivity = activityName?.let { Regex("""(?:AdActivity|AdvertActivity)$""",
                RegexOption.IGNORE_CASE).containsMatchIn(it.substringAfterLast('.')) } == true
            val dialogMatch = findJumpConfirmationCancel(nodes, explicitAdActivity || hasLaunchAdEvidence(nodes))
            if (dialogMatch != null) return dialogMatch
        }

        if (!splashSkipEnabled) return MatchDecision.None

        val isSplashActivity = !activityName.isNullOrBlank() &&
            splashActivityHintRegex.containsMatchIn(activityName)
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

        // 2. 应用专属控件 ID 精确匹配（仅在开屏窗/开屏页内执行，防止误点应用内正常关闭按钮）
        if (appRule != null && appRule.viewIds.isNotEmpty()) {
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
            if (matchedLabel != null) {
                val clickIdx = resolveClickableIndex(nodes, node.index)
                return MatchDecision.ClickNode(
                    nodeIndex = clickIdx,
                    bounds = nodes[clickIdx].bounds,
                    blockType = BlockType.SPLASH_SKIP,
                    ruleLabel = "关键词匹配 · ${matchedLabel.take(10)}"
                )
            }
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
        val namesAdDestination = visibleLabels.any { text ->
            rules.jumpDialogHints.any { hint ->
                (hint.startsWith("前往") || hint.startsWith("打开")) &&
                    hint !in setOf("打开第三方应用", "打开外部应用") && text.contains(hint)
            }
        }
        if (!adContext && !namesAdDestination) return null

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
        val cancelText = cancelNode.candidateLabels.firstOrNull().orEmpty().ifBlank { "取消" }
        return MatchDecision.ClickNode(
            nodeIndex = clickIdx,
            bounds = nodes[clickIdx].bounds,
            blockType = BlockType.DIALOG_CANCEL,
            ruleLabel = "跳转弹窗取消 · $cancelText"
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
                label.equals(kw, ignoreCase = true) ||
                    (label.contains(kw, ignoreCase = true) && label.length <= kw.length + 4)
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
}
