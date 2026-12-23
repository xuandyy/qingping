package com.qingping.app.engine

import com.qingping.app.model.BlockType

sealed interface MatchDecision {
    data class ClickNode(
        val nodeIndex: Int,
        val bounds: UiRect,
        val blockType: BlockType,
        val ruleLabel: String,
        val semanticOnly: Boolean = false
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

    private val adActivityNames = setOf("AdActivity", "AdvertActivity", "SplashAdActivity", "AdSplashActivity")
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
        if (!hasClassicBadge && !hasRecommendationWithStrongCue) return false

        return hasRecommendationWithStrongCue ||
            visibleLabels.any { label ->
                LAUNCH_AD_ACTION_CUES.any { cue -> label.contains(cue, ignoreCase = true) }
            } ||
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
        if (packageName == "com.youdao.dict" && nodes.any { n ->
                n.isVisibleToUser && n.candidateLabels.any { youdaoVip.containsMatchIn(it) }
            }
        ) {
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
        withinMistapDialogWindow: Boolean = true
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
    private val youdaoCountdown = Regex("""跳过\s*[0-9]\s*(?:[sS秒])?""")

    private fun findYoudaoSkip(nodes: List<UiNodeSnapshot>, w: Int, h: Int): MatchDecision {
        fun compactTop(b: UiRect) = b.isNonEmpty && b.left >= 0 && b.right <= w && b.top >= 0 &&
            b.bottom <= h * 0.25f && b.width <= w * 0.37f && b.height <= h * 0.10f
        fun beside(left: UiRect, right: UiRect) = left.right <= right.left &&
            right.left - left.right <= w * 0.15f && left.centerY in right.top until right.bottom &&
            right.centerY in left.top until left.bottom
        val vips = nodes.filter { n -> n.isVisibleToUser && compactTop(n.bounds) &&
            n.candidateLabels.any { youdaoVip.matches(it) } }
        val skip = nodes.singleOrNull { n -> n.isVisibleToUser && n.isEnabled && compactTop(n.bounds) &&
            n.candidateLabels.any { youdaoCountdown.matches(it) } &&
            n.candidateLabels.none { youdaoVip.containsMatchIn(it) || isExcludedPhrase(it) } &&
            vips.any { beside(n.bounds, it.bounds) } } ?: return MatchDecision.None

        // 文字可能位于按钮内，绝不把包含右侧付费按钮的公共容器当点击目标。
        val target = nodes[resolveClickableIndex(nodes, skip.index)]
        val b = target.bounds
        if (!target.isClickable || !target.isVisibleToUser || !target.isEnabled || !compactTop(b) ||
            target.candidateLabels.any { youdaoVip.containsMatchIn(it) || isExcludedPhrase(it) } ||
            b.left > skip.bounds.left || b.right < skip.bounds.right ||
            b.top > skip.bounds.top || b.bottom < skip.bounds.bottom ||
            vips.none { beside(b, it.bounds) } || vips.any { b.left < it.bounds.right &&
                it.bounds.left < b.right && b.top < it.bounds.bottom && it.bounds.top < b.bottom })
            return MatchDecision.None
        return MatchDecision.ClickNode(target.index, b, BlockType.SPLASH_SKIP, "有道词典 · 开屏跳过倒计时", semanticOnly = true)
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
            "点击跳转至详情"
        )

        private val LAUNCH_AD_ACTION_CUES = listOf(
            "点击跳转第三方应用",
            "第三方应用",
            "互动跳转",
            "扭动手机",
            "点击跳转至详情",
            "跳转详情页"
        )
    }
}
