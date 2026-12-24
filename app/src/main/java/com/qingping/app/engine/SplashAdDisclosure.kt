package com.qingping.app.engine

import com.qingping.app.model.BlockType

/** A disclosure/gesture ad template can authorize skipping, never BACK or cancelling other dialogs. */
internal object SplashAdDisclosure {
    private val badge = Regex("""(?:开屏|互动)?广告""")
    private val preload = """已(?:Wi[-‐‑–]?Fi|WLAN)预加载"""
    private val header = Regex("""(?:开屏|互动)?广告[|｜·]$preload""", RegexOption.IGNORE_CASE)
    private val preloaded = Regex(preload, RegexOption.IGNORE_CASE)
    private val motion = """(?:摇一摇(?:手机)?|(?:摇动|转动|翻转|扭动)手机|向上滑动)(?:或点击(?:按钮)?)?"""
    private const val jump = """(?:跳转[至到]?|前往|开启)"""
    private val place = """(?:详情页面?(?:(?:或|/)第三方应用)?|第三方应用(?:(?:或|/)详情页面?)?|[\p{L}0-9·]{1,24}(?:旗舰店|专营店|店铺))"""
    private val gestureLink = Regex(motion + jump + place)
    private val gesture = Regex(motion)
    private val gestureWithJump = Regex(motion + jump)
    private val destination = Regex("(?:点击)?" + jump + place)
    private val placeOnly = Regex(place)
    private val shakePhone = Regex("""摇动手机(?:或点击(?:按钮)?)?""")
    private val shakePhoneWithDest = Regex("""摇动手机(?:或点击(?:按钮)?)?""" + jump + place)
    private val swipeUp = Regex("""向上滑动(?:或点击(?:按钮)?)?""")
    private val swipeUpWithDest = Regex("""向上滑动(?:或点击(?:按钮)?)?""" + jump + place)
    private val skip = Regex("""(?:跳过(?:广告)?|Skip)""", RegexOption.IGNORE_CASE)
    private val digit = Regex("""[0-9](?:秒|s)?""", RegexOption.IGNORE_CASE)
    private val countdown = Regex("""(?:(?:跳过(?:广告)?|Skip)[|｜·]?\(?[0-9](?:秒|s)?\)?|[0-9](?:秒|s)?[|｜·]?(?:跳过(?:广告)?|Skip))""", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("""\s+""")
    private val protectedActions = setOf("允许", "不允许", "仅在使用中允许", "始终允许", "仅允许这一次", "确认支付", "立即支付", "授权登录", "选择图片", "选择照片", "选择文件", "上传文件")
    private val protectedPromoHints = listOf("支付", "授权", "密码", "登录", "验证码", "卸载", "删除", "权限", "退款", "转账")
    private val antiAdSettingHints = listOf("广告设置", "广告管理", "广告屏蔽", "关闭个性化广告", "个性化广告", "广告拦截")
    private val normalAppTabLabels = setOf("首页", "消息", "我的", "发现", "购物车", "分类", "社区", "动态", "关注", "通讯录", "推荐", "视频", "商城", "订单", "设置", "客服")
    private val topNavLabels = setOf("返回", "搜索", "更多", "筛选", "排序")
    private fun labels(n: UiNodeSnapshot) = n.candidateLabels.map { it.replace(whitespace, "") }
    private fun UiRect.inside(b: UiRect) = left >= b.left && right <= b.right && top >= b.top && bottom <= b.bottom && isNonEmpty
    private fun UiRect.overlaps(b: UiRect) = left < b.right && right > b.left && top < b.bottom && bottom > b.top
    private fun compact(b: UiRect, w: Int, h: Int): Boolean {
        if (!b.inside(UiRect(0, 0, w, h)) || b.width > w * .38f || b.height > h * .10f) return false
        val inTop = b.bottom <= h * .28f
        val inBottomRight = b.top >= h * .75f && b.bottom <= h * .97f && b.left >= w * .55f
        return inTop || inBottomRight
    }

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
        if (antiAdSettingHints.any { label.contains(it, ignoreCase = true) }) return false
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
        nodes.any { n -> n.isVisibleToUser && n.isEnabled && n.candidateLabels.any { it in protectedActions } }

    private fun findDisclosedEdges(nodes: List<UiNodeSnapshot>, w: Int, h: Int): List<UiNodeSnapshot>? {
        if (w <= 0 || h <= 0) return null
        val screen = UiRect(0, 0, w, h)
        val edges = nodes.filter { n -> n.isVisibleToUser && n.bounds.inside(screen) &&
            n.bounds.height < h * .15f && (n.bounds.bottom <= h * .28f || n.bounds.top >= h * .50f) }
        fun top(n: UiNodeSnapshot) = n.bounds.bottom <= h * .28f
        val badges = edges.filter { n -> labels(n).any(badge::matches) }
        val hasHeader = edges.any { n -> top(n) && labels(n).any(header::matches) } ||
            badges.any { b -> top(b) && edges.any { n -> top(n) && labels(n).any(preloaded::matches) &&
                kotlin.math.abs(b.bounds.centerY - n.bounds.centerY) < h * .035f &&
                n.bounds.left >= b.bounds.left && n.bounds.left - b.bounds.right < w * .15f } }
        val low = edges.filterNot(::top)
        val hasMotionBadge = badges.isNotEmpty() || low.any { n -> labels(n).any { it == "推荐广告" } }
        fun followedBy(a: UiRect, b: UiRect): Boolean {
            val followingLine = b.centerY > a.bottom && b.centerY - a.centerY <= h * .09f &&
                kotlin.math.abs(a.centerX - b.centerX) <= w * .23f
            val followingWord = b.left >= a.right && b.left - a.right <= w * .10f &&
                a.centerY in b.top until b.bottom && b.centerY in a.top until a.bottom
            return followingLine || followingWord
        }
        val hasMotion = hasMotionBadge && (low.any { n -> labels(n).any(gestureLink::matches) } ||
            low.any { g -> labels(g).any { first ->
                val tail = when {
                    gesture.matches(first) -> destination
                    gestureWithJump.matches(first) -> placeOnly
                    else -> null
                }
                tail != null && low.any { d -> followedBy(g.bounds, d.bounds) && labels(d).any(tail::matches) }
            } })
        val allowStandalonePromo = !hasAntiAdSetting(nodes) && !hasNormalAppNav(nodes, w, h)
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
        return if (hasHeader || hasMotion || hasStandaloneSwipeUp || hasStandaloneShakeDest) edges else null
    }

    private fun findAnchors(edges: List<UiNodeSnapshot>, w: Int, h: Int): List<UiNodeSnapshot> =
        edges.filter { n -> n.isEnabled && compact(n.bounds, w, h) &&
            labels(n).any { skip.matches(it) || countdown.matches(it) } }

    private fun resolveUniqueSafeTarget(
        nodes: List<UiNodeSnapshot>,
        anchors: List<UiNodeSnapshot>,
        w: Int,
        h: Int
    ): UiNodeSnapshot? {
        val targets = mutableSetOf<Int>()
        for (anchor in anchors) {
            var target = anchor
            repeat(3) {
                if (!target.isClickable) target = nodes.getOrNull(target.parentIndex) ?: return null
            }
            if (!target.isClickable || !target.isVisibleToUser || !target.isEnabled ||
                !compact(target.bounds,w,h) || !anchor.bounds.inside(target.bounds)) return null
            val pieces = nodes.filter { it.isVisibleToUser && belongs(nodes, it.index, target.index) }
            if (pieces.any { !it.bounds.inside(target.bounds) || (it.index != target.index && it.isClickable) } ||
                nodes.any { n -> n.isVisibleToUser && n.isEnabled && n.isClickable &&
                    n.bounds.overlaps(target.bounds) && !belongs(nodes, target.index, n.index) }) return null
            val words = pieces.flatMap(::labels)
            if (words.any { !skip.matches(it) && !digit.matches(it) && !countdown.matches(it) } ||
                !(words.any(countdown::matches) || words.any(skip::matches) && words.any(digit::matches)))
                return null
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
        return MatchDecision.ClickNode(action.index, action.bounds, BlockType.SPLASH_SKIP,
            "开屏广告 · 独立倒计时按钮", semanticOnly = true)
    }

    /**
     * Returns true only when Layer 2 OCR must be vetoed because either:
     * 1) a protected action node is visible, or
     * 2) a disclosed splash template has at least one accessibility skip/countdown anchor that
     *    failed safety, overlap, or uniqueness checks.
     *
     * Returns false when disclosure text is present with zero Layer-1 skip anchors and no
     * protected actions (e.g., hybrid self-drawn Canvas/SurfaceView skip button).
     */
    fun hasUnsafeTemplateConflict(nodes: List<UiNodeSnapshot>, screenWidth: Int, screenHeight: Int): Boolean {
        if (hasProtectedAction(nodes)) return true
        val edges = findDisclosedEdges(nodes, screenWidth, screenHeight) ?: return false
        val anchors = findAnchors(edges, screenWidth, screenHeight)
        if (anchors.isEmpty()) return false
        return resolveUniqueSafeTarget(nodes, anchors, screenWidth, screenHeight) == null
    }
}
