package com.qingping.app.engine

import com.qingping.app.model.BlockType

/** A disclosure/gesture ad template can authorize skipping, never BACK or cancelling other dialogs. */
internal object SplashAdDisclosure {
    private const val COUNTDOWN_NUM = """(?:1[0-2]|0?[0-9])"""
    private const val COUNTDOWN_UNIT = """(?:秒|s)?"""
    private const val COUNTDOWN_TOKEN = """(?:\($COUNTDOWN_NUM$COUNTDOWN_UNIT\)|$COUNTDOWN_NUM$COUNTDOWN_UNIT)"""
    private const val SEP = """[|｜·•/:\-—]"""
    private const val SKIP_CORE = """(?:(?:点击)?(?:跳过(?:此?广告)?|关闭广告|跳过开屏)|Skip(?:Ad)?)"""

    private val preload = """(?:已(?:Wi-?Fi|WLAN)|Wi-?Fi|免流量)预加载"""
    private val header = Regex(
        """(?:(?:开屏|互动|品牌|推荐|热启动|商业|推广|公益|创意)?广告)$SEP$preload""",
        RegexOption.IGNORE_CASE
    )
    private val preloaded = Regex(preload, RegexOption.IGNORE_CASE)

    private val wifiDisclosure = Regex("""(?:互动广告$SEP?)?已Wi-?Fi预加载""", RegexOption.IGNORE_CASE)

    fun isStandaloneEvidence(compact: String): Boolean =
        compact == "翻转手机" || compact == "互动广告" || wifiDisclosure.matches(compact)

    private val motionCore =
        """(?:摇一摇(?:手机)?|(?:摇动|晃动|摇晃|轻摇|扭动|转动|旋转|翻转|前倾|倾斜|轻斜|抬起)手机|晃一晃|扭一扭|左右扭动|前后倾斜|左右倾斜|向上滑动|向上滑一滑|上滑|滑动屏幕|滑动页面|滑一滑|划一划|擦一擦|刮一刮|向右滑动|向左滑动|全屏可点|点击全屏)"""
    private val motion =
        """(?:点击(?:屏幕|图片)?(?:或|/)$motionCore|$motionCore(?:(?:或|/)点击(?:按钮)?)?)"""
    private const val jump = """(?:跳转[至到]?|前往|开启|打开|进入|查看|了解)"""
    private val place =
        """(?:详情页面?(?:(?:或|/)第?三方(?:应用|APP)?)?|第?三方(?:应用|APP)?(?:(?:或|/)详情页面?)?|外部应用|(?:微信小程序|微信小游戏|快应用)[\p{L}0-9·_-]{0,20}|落地页|详情|更多|[\p{L}0-9·]{1,24}(?:旗舰店|专营店|店铺))"""

    private val gestureLink = Regex(motion + jump + place, RegexOption.IGNORE_CASE)
    private val gesture = Regex(motion, RegexOption.IGNORE_CASE)
    private val gestureWithJump = Regex(motion + jump, RegexOption.IGNORE_CASE)
    private val destination = Regex("(?:点击)?" + jump + place, RegexOption.IGNORE_CASE)
    private val placeOnly = Regex(place, RegexOption.IGNORE_CASE)
    private val shakePhone = Regex(
        """(?:摇动|晃动|摇晃|轻摇)手机(?:(?:或|/)点击(?:按钮)?)?|摇一摇(?:手机)?(?:(?:或|/)点击(?:按钮)?)?""",
        RegexOption.IGNORE_CASE
    )
    private val shakePhoneWithDest = Regex(
        """(?:(?:摇动|晃动|摇晃|轻摇)手机|摇一摇(?:手机)?)(?:(?:或|/)点击(?:按钮)?)?""" + jump + place,
        RegexOption.IGNORE_CASE
    )
    private val swipeUp = Regex("""(?:向上滑动|向上滑一滑|滑动屏幕)(?:(?:或|/)点击(?:按钮)?)?""", RegexOption.IGNORE_CASE)
    private val swipeUpWithDest = Regex(
        """(?:向上滑动|向上滑一滑|滑动屏幕)(?:(?:或|/)点击(?:按钮)?)?""" + jump + place,
        RegexOption.IGNORE_CASE
    )

    private val skip = Regex(SKIP_CORE, RegexOption.IGNORE_CASE)
    private val digit = Regex(COUNTDOWN_TOKEN, RegexOption.IGNORE_CASE)
    private val countdown = Regex(
        """(?:$SKIP_CORE$SEP?$COUNTDOWN_TOKEN|$COUNTDOWN_TOKEN$SEP?$SKIP_CORE)""",
        RegexOption.IGNORE_CASE
    )

    private val protectedActions = setOf(
        "允许", "不允许", "仅在使用中允许", "始终允许", "仅允许这一次",
        "确认支付", "立即支付", "授权登录", "选择图片", "选择照片", "选择文件", "上传文件"
    )
    private val protectedPromoHints = listOf("支付", "授权", "密码", "登录", "验证码", "卸载", "删除", "权限", "退款", "转账")
    private val commercialOrDangerHints = listOf(
        "VIP", "会员", "开通", "购买", "付费", "支付", "授权", "密码", "登录",
        "下载", "安装", "领取", "立即获取", "优惠", "特权", "奖励", "看视频", "去广告", "免广告"
    )
    private val antiAdSettingHints = listOf(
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
    private val normalAppTabLabels = setOf(
        "首页", "消息", "我的", "发现", "购物车", "分类", "社区", "动态",
        "关注", "通讯录", "推荐", "视频", "商城", "订单", "设置", "客服"
    )
    private val topNavLabels = setOf("返回", "搜索", "更多", "筛选", "排序")

    private fun normalizedLabels(n: UiNodeSnapshot): List<Pair<String, String>> =
        n.candidateLabels.mapNotNull { raw ->
            val norm = SplashTextNormalizer.normalize(raw)
            val compact = SplashTextNormalizer.compact(norm)
            if (compact.isEmpty()) null else norm to compact
        }

    private fun labels(n: UiNodeSnapshot): List<String> = normalizedLabels(n).map { it.second }

    private fun UiRect.inside(b: UiRect) = left >= b.left && right <= b.right && top >= b.top && bottom <= b.bottom && isNonEmpty
    private fun UiRect.overlaps(b: UiRect) = isNonEmpty && b.isNonEmpty && left < b.right && right > b.left && top < b.bottom && bottom > b.top

    private fun isTopRegion(b: UiRect, h: Int): Boolean = b.bottom <= h * .28f

    private fun compact(b: UiRect, w: Int, h: Int): Boolean {
        if (!b.inside(UiRect(0, 0, w, h)) || b.width > w * .38f || b.height > h * .10f) return false
        val inTop = isTopRegion(b, h)
        val inBottomRight = b.top >= h * .75f && b.bottom <= h * .97f && b.left >= w * .55f
        return inTop || inBottomRight
    }

    private fun isDisclosedBadge(norm: String, compact: String): Boolean =
        SkipRuleMatcher.isStrongAdBadgeText(norm, compact)

    private fun hasCommercialOrDangerWord(label: String): Boolean =
        commercialOrDangerHints.any { label.contains(it, ignoreCase = true) }

    private fun hasSkipCue(label: String): Boolean =
        label.contains("跳过") || label.contains("skip", ignoreCase = true)

    private fun hasNormalAppNav(nodes: List<UiNodeSnapshot>, w: Int, h: Int): Boolean {
        var bottomTabs = 0
        var totalTabs = 0
        for (n in nodes) {
            if (!n.isVisibleToUser || !n.bounds.isNonEmpty) continue
            for (label in labels(n)) {
                if (label in normalAppTabLabels) {
                    totalTabs++
                    if (n.bounds.top >= h * .88f) bottomTabs++
                }
                if (n.bounds.bottom <= h * .16f && n.bounds.right <= w * .72f && label in topNavLabels) {
                    return true
                }
            }
        }
        return bottomTabs >= 2 || totalTabs >= 3
    }

    private fun hasAntiAdSetting(nodes: List<UiNodeSnapshot>): Boolean =
        nodes.any { n ->
            n.isVisibleToUser && labels(n).any { label ->
                antiAdSettingHints.any { hint -> label.contains(hint, ignoreCase = true) }
            }
        }

    private fun isSplashPromoLine(label: String): Boolean {
        if (destination.matches(label)) return true
        if (label.length !in 3..24) return false
        if (skip.matches(label) || digit.matches(label) || countdown.matches(label)) return false
        if (label in protectedActions || label in normalAppTabLabels || label in topNavLabels) return false
        if (protectedPromoHints.any { label.contains(it, ignoreCase = true) }) return false
        if (SkipRuleMatcher.isAntiAdLabelText(label)) return false
        return true
    }

    private fun belongs(nodes: List<UiNodeSnapshot>, node: Int, ancestor: Int): Boolean {
        var i = node
        while (i in nodes.indices && i >= ancestor) {
            if (i == ancestor) return true
            val parent = nodes[i].parentIndex
            if (parent >= i) return false
            i = parent
        }
        return false
    }

    private fun hasProtectedAction(nodes: List<UiNodeSnapshot>): Boolean =
        nodes.any { n ->
            n.isVisibleToUser && n.isEnabled && labels(n).any { label ->
                label in protectedActions || label.contains("支付授权")
            }
        }

    private fun findDisclosedEdges(nodes: List<UiNodeSnapshot>, w: Int, h: Int): List<UiNodeSnapshot>? {
        if (w <= 0 || h <= 0) return null
        val screen = UiRect(0, 0, w, h)
        val edges = nodes.filter { n ->
            n.isVisibleToUser && n.bounds.inside(screen) &&
                n.bounds.height < h * .15f && (n.bounds.bottom <= h * .28f || n.bounds.top >= h * .50f)
        }
        fun top(n: UiNodeSnapshot) = n.bounds.bottom <= h * .28f
        val badges = edges.filter { n -> normalizedLabels(n).any { (norm, comp) -> isDisclosedBadge(norm, comp) } }
        val hasHeader = edges.any { n -> top(n) && labels(n).any(header::matches) } ||
            badges.any { b ->
                top(b) && edges.any { n ->
                    n.index != b.index && top(n) && labels(n).any(preloaded::matches) &&
                        kotlin.math.abs(b.bounds.centerY - n.bounds.centerY) < h * .035f &&
                        n.bounds.left >= b.bounds.left && n.bounds.left - b.bounds.right < w * .15f
                }
            }
        val low = nodes.filter { n ->
            n.isVisibleToUser && n.bounds.inside(screen) && !top(n) && (
                (n.bounds.height < h * .15f && n.bounds.top >= h * .50f) ||
                    (n.bounds.top >= h * .45f && n.bounds.width <= w * .30f && n.bounds.height <= h * .42f)
                )
        }
        val hasMotionBadge = badges.isNotEmpty()
        fun followedBy(a: UiRect, b: UiRect): Boolean {
            val followingLine = b.centerY > a.bottom && b.centerY - a.centerY <= h * .09f &&
                kotlin.math.abs(a.centerX - b.centerX) <= w * .23f
            val followingWord = b.left >= a.right && b.left - a.right <= w * .10f &&
                a.centerY in b.top until b.bottom && b.centerY in a.top until a.bottom
            val followingVerticalBanner = a.height > a.width && a.width <= w * .30f &&
                b.top >= a.bottom - h * .05f && b.top - a.bottom <= h * .22f &&
                kotlin.math.abs(a.centerX - b.centerX) <= w * .28f
            return followingLine || followingWord || followingVerticalBanner
        }
        val hasMotion = hasMotionBadge && (
            low.any { n -> labels(n).any(gestureLink::matches) } ||
                low.any { g ->
                    labels(g).any { first ->
                        val tailMatcher: ((String) -> Boolean)? = when {
                            gesture.matches(first) -> destination::matches
                            gestureWithJump.matches(first) -> { text ->
                                placeOnly.matches(text) || destination.matches(text)
                            }
                            else -> null
                        }
                        tailMatcher != null && low.any { d ->
                            d.index != g.index && followedBy(g.bounds, d.bounds) && labels(d).any(tailMatcher)
                        }
                    }
                }
            )
        val allowStandalonePromo = !hasAntiAdSetting(nodes) && !hasNormalAppNav(nodes, w, h)
        val hasBadgeWithDest = allowStandalonePromo && hasMotionBadge && low.any { labels(it).any(destination::matches) }
        val hasStandaloneSwipeUp = allowStandalonePromo && (
            low.any { n -> labels(n).any(swipeUpWithDest::matches) } ||
                low.any { g ->
                    labels(g).any(swipeUp::matches) &&
                        low.any { d -> d.index != g.index && followedBy(g.bounds, d.bounds) && labels(d).any(::isSplashPromoLine) }
                }
            )
        val hasStandaloneShakeDest = allowStandalonePromo && (
            low.any { n -> labels(n).any(shakePhoneWithDest::matches) } ||
                low.any { g ->
                    labels(g).any(shakePhone::matches) &&
                        low.any { d -> d.index != g.index && followedBy(g.bounds, d.bounds) && labels(d).any(destination::matches) }
                }
            )
        if (hasHeader || hasMotion || hasBadgeWithDest || hasStandaloneSwipeUp || hasStandaloneShakeDest) return edges
        // Only claim the template when we can also check an independent skip control.
        return edges.takeIf {
            allowStandalonePromo && edges.any { labels(it).any(::isStandaloneEvidence) } &&
                findAnchors(edges, w, h).isNotEmpty()
        }
    }

    private fun findAnchors(edges: List<UiNodeSnapshot>, w: Int, h: Int): List<UiNodeSnapshot> =
        edges.filter { n ->
            n.isEnabled && compact(n.bounds, w, h) &&
                normalizedLabels(n).any { (norm, comp) ->
                    !SkipRuleMatcher.isBuiltinExcludedPhrase(norm) &&
                        (skip.matches(comp) || countdown.matches(comp))
                }
        }

    private fun resolveClickableTarget(nodes: List<UiNodeSnapshot>, anchor: UiNodeSnapshot): UiNodeSnapshot? {
        var target = anchor
        repeat(3) {
            if (!target.isClickable) {
                target = nodes.getOrNull(target.parentIndex) ?: return null
            }
        }
        return target.takeIf { it.isClickable }
    }

    private fun resolveUniqueSafeTarget(
        nodes: List<UiNodeSnapshot>,
        anchors: List<UiNodeSnapshot>,
        w: Int,
        h: Int
    ): UiNodeSnapshot? {
        val targets = mutableSetOf<Int>()
        for (anchor in anchors) {
            val target = resolveClickableTarget(nodes, anchor) ?: return null
            if (!target.isVisibleToUser || !target.isEnabled ||
                !compact(target.bounds, w, h) || !anchor.bounds.inside(target.bounds)
            ) {
                return null
            }
            val pieces = nodes.filter { it.isVisibleToUser && belongs(nodes, it.index, target.index) }
            if (pieces.any { !it.bounds.inside(target.bounds) || (it.index != target.index && it.isClickable) } ||
                nodes.any { n ->
                    n.isVisibleToUser && n.isEnabled && n.isClickable &&
                        n.bounds.overlaps(target.bounds) && !belongs(nodes, target.index, n.index)
                }
            ) {
                return null
            }
            val words = pieces.flatMap(::labels)
            if (words.isEmpty()) return null
            if (pieces.any { p -> p.candidateLabels.any { SkipRuleMatcher.isBuiltinExcludedPhrase(it) } }) return null
            if (words.any(::hasCommercialOrDangerWord)) return null
            if (words.any { !skip.matches(it) && !digit.matches(it) && !countdown.matches(it) }) return null
            val allowPlainSkip = isTopRegion(target.bounds, h)
            val hasValidLabel = words.any(countdown::matches) ||
                (words.any(skip::matches) && words.any(digit::matches)) ||
                (allowPlainSkip && words.any(skip::matches))
            if (!hasValidLabel) return null
            targets.add(target.index)
        }
        return targets.singleOrNull()?.let(nodes::get)
    }

    // null = not this template; None = recognized but unsafe/ambiguous, so no legacy fallback.
    fun match(nodes: List<UiNodeSnapshot>, w: Int, h: Int, canSkip: Boolean): MatchDecision? {
        val edges = findDisclosedEdges(nodes, w, h) ?: return null
        if (!canSkip || hasProtectedAction(nodes)) return MatchDecision.None
        val anchors = findAnchors(edges, w, h)
        val action = resolveUniqueSafeTarget(nodes, anchors, w, h) ?: return MatchDecision.None
        return MatchDecision.ClickNode(
            action.index,
            action.bounds,
            BlockType.SPLASH_SKIP,
            "开屏广告 · 独立倒计时按钮",
            semanticOnly = true
        )
    }

    /**
     * Returns true ONLY on genuine high-risk conflicts:
     * 1) a protected action node is visible;
     * 2) a skip anchor or its target subtree contains commercial/VIP/danger words;
     * 3) a skip target/anchor overlaps another clickable non-ancestor control;
     * 4) multiple non-overlapping skip anchors create ambiguity.
     *
     * Returns false when Layer 1 merely cannot perform a semantic click (e.g. non-clickable
     * self-drawn Canvas/View exposing text only, or zero Layer-1 anchors), allowing Layer 2 OCR.
     */
    fun hasUnsafeTemplateConflict(nodes: List<UiNodeSnapshot>, screenWidth: Int, screenHeight: Int): Boolean {
        if (hasProtectedAction(nodes)) return true
        val edges = findDisclosedEdges(nodes, screenWidth, screenHeight) ?: return false

        // Merged skip + commercial/VIP node in compact corner (e.g. "跳过 3 VIP去广告")
        val hasCommercialSkipNode = edges.any { n ->
            n.isEnabled && compact(n.bounds, screenWidth, screenHeight) &&
                labels(n).any { hasSkipCue(it) && hasCommercialOrDangerWord(it) }
        }
        if (hasCommercialSkipNode) return true

        val anchors = findAnchors(edges, screenWidth, screenHeight)
        if (anchors.isEmpty()) return false

        val resolvedRegions = ArrayList<Pair<Int?, UiRect>>(anchors.size)
        for (anchor in anchors) {
            if (labels(anchor).any(::hasCommercialOrDangerWord)) return true

            val clickable = resolveClickableTarget(nodes, anchor)
            val usableTarget = clickable?.takeIf {
                it.isVisibleToUser && it.isEnabled &&
                    compact(it.bounds, screenWidth, screenHeight) &&
                    anchor.bounds.inside(it.bounds)
            }

            if (usableTarget != null) {
                val pieces = nodes.filter { it.isVisibleToUser && belongs(nodes, it.index, usableTarget.index) }
                if (pieces.flatMap(::labels).any(::hasCommercialOrDangerWord)) return true
                if (pieces.any { it.index != usableTarget.index && it.isClickable }) return true
                val hasOverlappingClickable = nodes.any { n ->
                    n.isVisibleToUser && n.isEnabled && n.isClickable &&
                        n.index != usableTarget.index &&
                        n.bounds.overlaps(usableTarget.bounds) &&
                        !belongs(nodes, usableTarget.index, n.index)
                }
                if (hasOverlappingClickable) return true
                resolvedRegions.add(usableTarget.index to usableTarget.bounds)
            } else {
                // Non-clickable / self-drawn skip node: only veto if it overlaps another clickable non-ancestor control
                val hasOverlappingClickable = nodes.any { n ->
                    n.isVisibleToUser && n.isEnabled && n.isClickable &&
                        n.index != anchor.index &&
                        n.bounds.overlaps(anchor.bounds) &&
                        !belongs(nodes, anchor.index, n.index) &&
                        !belongs(nodes, n.index, anchor.index)
                }
                if (hasOverlappingClickable) return true
                resolvedRegions.add(null to anchor.bounds)
            }
        }

        // Multiple disjoint skip anchors create ambiguity -> veto OCR
        for (i in resolvedRegions.indices) {
            for (j in i + 1 until resolvedRegions.size) {
                val (idxA, rectA) = resolvedRegions[i]
                val (idxB, rectB) = resolvedRegions[j]
                if (idxA != null && idxA == idxB) continue
                if (!rectA.overlaps(rectB)) return true
            }
        }

        return false
    }
}
