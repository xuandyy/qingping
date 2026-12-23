package com.qingping.app.engine

import com.qingping.app.model.BlockType

/** A disclosure/gesture ad template can authorize skipping, never BACK or cancelling other dialogs. */
internal object SplashAdDisclosure {
    private val badge = Regex("""(?:开屏|互动)?广告""")
    private val preload = """已(?:Wi[-‐‑–]?Fi|WLAN)预加载"""
    private val header = Regex("""(?:开屏|互动)?广告[|｜·]$preload""", RegexOption.IGNORE_CASE)
    private val preloaded = Regex(preload, RegexOption.IGNORE_CASE)
    private val motion = """(?:摇一摇(?:手机)?|(?:转动|翻转)手机)(?:或点击(?:按钮)?)?"""
    private const val jump = "跳转[至到]?"
    private val place = """(?:详情页(?:或第三方应用)?|第三方应用(?:或详情页)?|[\p{L}0-9·]{1,24}(?:旗舰店|专营店|店铺))"""
    private val gestureLink = Regex(motion + jump + place)
    private val gesture = Regex(motion)
    private val gestureWithJump = Regex(motion + jump)
    private val destination = Regex(jump + place)
    private val placeOnly = Regex(place)
    private val skip = Regex("""(?:跳过(?:广告)?|Skip)""", RegexOption.IGNORE_CASE)
    private val digit = Regex("""[0-9](?:秒|s)?""", RegexOption.IGNORE_CASE)
    private val countdown = Regex("""(?:(?:跳过(?:广告)?|Skip)[|｜·]?\(?[0-9](?:秒|s)?\)?|[0-9](?:秒|s)?[|｜·]?(?:跳过(?:广告)?|Skip))""", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("""\s+""")
    private val protectedActions = setOf("允许", "不允许", "仅在使用中允许", "始终允许", "仅允许这一次", "确认支付", "立即支付", "授权登录", "选择图片", "选择照片", "选择文件", "上传文件")
    private fun labels(n: UiNodeSnapshot) = n.candidateLabels.map { it.replace(whitespace, "") }
    private fun UiRect.inside(b: UiRect) = left >= b.left && right <= b.right && top >= b.top && bottom <= b.bottom && isNonEmpty
    private fun UiRect.overlaps(b: UiRect) = left < b.right && right > b.left && top < b.bottom && bottom > b.top
    private fun compact(b: UiRect, w: Int, h: Int) = b.inside(UiRect(0, 0, w, h)) && b.width <= w * .38f &&
        b.height <= h * .10f && b.bottom <= h * .28f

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

    // null = not this template; None = recognized but unsafe/ambiguous, so no legacy fallback.
    fun match(nodes: List<UiNodeSnapshot>, w: Int, h: Int, canSkip: Boolean): MatchDecision? {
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
                tail != null && low.any { d -> followedBy(g.bounds,d.bounds) && labels(d).any(tail::matches) }
            } })
        if (!hasHeader && !hasMotion) return null
        if (!canSkip || nodes.any { n -> n.isVisibleToUser && n.isEnabled &&
                n.candidateLabels.any { it in protectedActions } }) return MatchDecision.None

        val anchors = edges.filter { n -> n.isEnabled && compact(n.bounds, w, h) &&
            labels(n).any { skip.matches(it) || countdown.matches(it) } }
        val targets = mutableSetOf<Int>()
        for (anchor in anchors) {
            var target = anchor
            repeat(3) {
                if (!target.isClickable) target = nodes.getOrNull(target.parentIndex) ?: return MatchDecision.None
            }
            if (!target.isClickable || !target.isVisibleToUser || !target.isEnabled ||
                !compact(target.bounds,w,h) || !anchor.bounds.inside(target.bounds)) return MatchDecision.None
            val pieces = nodes.filter { it.isVisibleToUser && belongs(nodes, it.index, target.index) }
            if (pieces.any { !it.bounds.inside(target.bounds) || (it.index != target.index && it.isClickable) } ||
                nodes.any { n -> n.isVisibleToUser && n.isEnabled && n.isClickable &&
                    n.bounds.overlaps(target.bounds) && !belongs(nodes, target.index, n.index) }) return MatchDecision.None
            val words = pieces.flatMap(::labels)
            if (words.any { !skip.matches(it) && !digit.matches(it) && !countdown.matches(it) } ||
                !(words.any(countdown::matches) || words.any(skip::matches) && words.any(digit::matches)))
                return MatchDecision.None
            targets.add(target.index)
        }
        val action = targets.singleOrNull()?.let(nodes::get) ?: return MatchDecision.None
        return MatchDecision.ClickNode(action.index, action.bounds, BlockType.SPLASH_SKIP,
            "开屏广告 · 独立倒计时按钮", semanticOnly = true)
    }
}
