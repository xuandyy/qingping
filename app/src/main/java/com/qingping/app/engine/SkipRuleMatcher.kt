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

    // Matches: "跳过", "3s 跳过", "跳过 5s", "跳过(3)", "5秒跳过广告", "Skip 3s"
    private val countdownSkipRegex = Regex(
        pattern = """^(\d{1,2}\s*[sS秒]?\s*[|｜·]?\s*)?(跳过|跳过广告|关闭广告|跳过开屏|skip)(\s*[|｜·]?\s*\(?\d{1,2}\s*[sS秒]?\)?)?$""",
        option = RegexOption.IGNORE_CASE
    )

    fun findMatch(
        packageName: String,
        activityName: String?,
        nodes: List<UiNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        splashSkipEnabled: Boolean,
        mistapGuardEnabled: Boolean
    ): MatchDecision {
        if (nodes.isEmpty()) return MatchDecision.None

        // 1. 优先拦截外部跳转确认弹窗（避免误点“允许打开淘宝/拼多多”等）
        if (mistapGuardEnabled) {
            val dialogMatch = findJumpConfirmationCancel(nodes)
            if (dialogMatch != null) return dialogMatch
        }

        if (!splashSkipEnabled) return MatchDecision.None

        val appRule = rules.appRulesByPackage[packageName]

        // 2. 应用专属控件 ID 精确匹配（借鉴 Android-Touch-Helper / SKIP）
        if (appRule != null && appRule.viewIds.isNotEmpty()) {
            val idSet = appRule.viewIds.toSet()
            val matched = nodes.firstOrNull { node ->
                node.isVisibleToUser &&
                    node.isEnabled &&
                    node.viewId != null &&
                    node.viewId in idSet &&
                    !isExcludedPhrase(node.labelText)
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

        // 3. 关键词 + 倒计时正则匹配（带防误点尺寸与排除词保护）
        val keywords = if (appRule != null && appRule.keywords.isNotEmpty()) {
            (appRule.keywords + rules.globalSkipKeywords).distinct()
        } else {
            rules.globalSkipKeywords
        }

        val keywordCandidate = nodes.firstOrNull { node ->
            isValidSkipCandidate(node, keywords, screenWidth, screenHeight)
        }
        if (keywordCandidate != null) {
            val clickIdx = resolveClickableIndex(nodes, keywordCandidate.index)
            val label = keywordCandidate.labelText.take(10).ifEmpty { "跳过" }
            return MatchDecision.ClickNode(
                nodeIndex = clickIdx,
                bounds = nodes[clickIdx].bounds,
                blockType = BlockType.SPLASH_SKIP,
                ruleLabel = "关键词匹配 · $label"
            )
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

    private fun findJumpConfirmationCancel(nodes: List<UiNodeSnapshot>): MatchDecision.ClickNode? {
        val hasJumpHint = nodes.any { node ->
            if (!node.isVisibleToUser) return@any false
            val label = node.labelText
            label.length in 3..80 && rules.jumpDialogHints.any { hint ->
                label.contains(hint, ignoreCase = true)
            }
        }
        if (!hasJumpHint) return null

        val cancelNode = nodes.firstOrNull { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@firstOrNull false
            val label = node.labelText
            if (label.isEmpty() || label.length > 10) return@firstOrNull false
            rules.jumpDialogCancelLabels.any { cancelLabel ->
                label.equals(cancelLabel, ignoreCase = true)
            }
        } ?: return null

        val clickIdx = resolveClickableIndex(nodes, cancelNode.index)
        return MatchDecision.ClickNode(
            nodeIndex = clickIdx,
            bounds = nodes[clickIdx].bounds,
            blockType = BlockType.DIALOG_CANCEL,
            ruleLabel = "跳转弹窗取消 · ${cancelNode.labelText}"
        )
    }

    private fun isValidSkipCandidate(
        node: UiNodeSnapshot,
        keywords: List<String>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (!node.isVisibleToUser || !node.isEnabled) return false
        val label = node.labelText
        if (label.isEmpty() || label.length > 12) return false
        if (isExcludedPhrase(label)) return false

        // 过滤明显不是跳过按钮的超大控件（例如整屏或宽幅文章卡片）
        if (screenWidth > 0 && screenHeight > 0 && node.bounds.isNonEmpty) {
            val tooWide = node.bounds.width > (screenWidth * 0.6f)
            val tooTall = node.bounds.height > (screenHeight * 0.25f)
            if (tooWide || tooTall) return false
        }

        // 忽略输入框，防止误点用户正在输入的“跳过”搜索词
        val cls = node.className.orEmpty()
        if (cls.contains("EditText", ignoreCase = true)) return false

        if (countdownSkipRegex.matches(label)) return true

        return keywords.any { kw ->
            label.equals(kw, ignoreCase = true) ||
                (label.contains(kw, ignoreCase = true) && label.length <= kw.length + 5)
        }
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
