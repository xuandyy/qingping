package com.qingping.app.engine.rules

import com.qingping.app.engine.ocr.OcrRect
import java.util.Locale

const val GLOBAL_SCOPE_KEY = "*"

fun customOcrRuleKey(packageName: String?): String =
    packageName?.trim()?.takeIf { it.isNotEmpty() && it != GLOBAL_SCOPE_KEY } ?: GLOBAL_SCOPE_KEY

enum class OcrRegionHint(val wireValue: String, val displayLabel: String) {
    ANY_TOP("any_top", "顶部区域"),
    TOP_RIGHT("top_right", "右上角"),
    TOP_CENTER("top_center", "顶部居中"),
    TOP_LEFT("top_left", "左上角"),
    BOTTOM_RIGHT("bottom_right", "右下角");

    companion object {
        fun fromWireValue(raw: String?): OcrRegionHint? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.wireValue == normalized }
        }

        fun inferFromBounds(bounds: OcrRect, screenWidth: Int, screenHeight: Int): OcrRegionHint {
            if (screenWidth <= 0 || screenHeight <= 0 || !bounds.isValid) {
                return ANY_TOP
            }
            val cxRatio = bounds.centerX.toFloat() / screenWidth
            val cyRatio = bounds.centerY.toFloat() / screenHeight

            if (bounds.top >= screenHeight * 0.70f &&
                bounds.bottom <= screenHeight * 0.98f &&
                bounds.left >= screenWidth * 0.50f
            ) {
                return BOTTOM_RIGHT
            }
            if (cyRatio >= 0.70f && cxRatio >= 0.50f) {
                return BOTTOM_RIGHT
            }
            if (bounds.bottom <= screenHeight * 0.28f) {
                if (bounds.left >= screenWidth * 0.50f && cxRatio >= 0.60f) {
                    return TOP_RIGHT
                }
                if (bounds.right <= screenWidth * 0.50f && cxRatio <= 0.40f) {
                    return TOP_LEFT
                }
                if (bounds.left >= screenWidth * 0.25f &&
                    bounds.right <= screenWidth * 0.75f &&
                    bounds.bottom <= screenHeight * 0.25f
                ) {
                    return TOP_CENTER
                }
            }
            return ANY_TOP
        }
    }
}

enum class CustomOcrRuleOrigin {
    LOCAL,
    EXTERNAL
}

data class CustomOcrRule(
    val packageName: String?,
    val appName: String = "",
    val skipKeywords: List<String> = emptyList(),
    val adEvidenceKeywords: List<String> = emptyList(),
    val regionHint: OcrRegionHint = OcrRegionHint.ANY_TOP,
    val enabled: Boolean = true,
    val origin: CustomOcrRuleOrigin = CustomOcrRuleOrigin.LOCAL
) {
    val scopeKey: String
        get() = customOcrRuleKey(packageName)

    val isGlobal: Boolean
        get() = packageName.isNullOrBlank() || packageName.trim() == GLOBAL_SCOPE_KEY
}

/** v2 stores one skip region per scope. Never move existing targets or truncate words when merging. */
fun mergeOcrRule(existing: CustomOcrRule?, incoming: CustomOcrRule): CustomOcrRule {
    require(existing == null || existing.scopeKey == incoming.scopeKey)
    require(existing == null || existing.skipKeywords.isEmpty() || incoming.skipKeywords.isEmpty() ||
        existing.regionHint == incoming.regionHint) {
        "已有跳过词位于${existing?.regionHint?.displayLabel}，不能与${incoming.regionHint.displayLabel}合并；原规则未改变"
    }
    fun mergeWords(a: List<String>, b: List<String>, max: Int): List<String> =
        (a + b).distinctBy { it.trim().replace(" ", "").lowercase(Locale.ROOT) }.also {
            require(it.size <= max) { "合并后的词条超过单条规则上限（$max），请先精简词条" }
        }
    return incoming.copy(
        appName = incoming.appName.ifBlank { existing?.appName.orEmpty() },
        regionHint = if (existing != null && existing.skipKeywords.isNotEmpty()) existing.regionHint else incoming.regionHint,
        skipKeywords = mergeWords(existing?.skipKeywords.orEmpty(), incoming.skipKeywords, OcrCustomRuleValidator.MAX_SKIP_KEYWORDS_PER_RULE),
        adEvidenceKeywords = mergeWords(existing?.adEvidenceKeywords.orEmpty(), incoming.adEvidenceKeywords, OcrCustomRuleValidator.MAX_EVIDENCE_KEYWORDS_PER_RULE)
    )
}

object OcrCustomRuleValidator {

    const val MAX_CUSTOM_OCR_RULES = 200
    const val MAX_SKIP_KEYWORDS_PER_RULE = 10
    const val MAX_EVIDENCE_KEYWORDS_PER_RULE = 15
    const val MIN_SKIP_KEYWORD_LENGTH = 2
    const val MAX_SKIP_KEYWORD_LENGTH = 12
    const val MIN_EVIDENCE_KEYWORD_LENGTH = 2
    const val MAX_EVIDENCE_KEYWORD_LENGTH = 16

    val FORBIDDEN_COORDINATE_KEYS: Set<String> = setOf(
        "tapPoint",
        "x",
        "y",
        "tapX",
        "tapY",
        "bounds",
        "rect",
        "coordinates"
    )

    data class ValidationResult(
        val valid: Boolean,
        val normalized: String = "",
        val errorReason: String? = null
    )

    private val WHITESPACE_COLLAPSE_REGEX = Regex("""\s+""")

    private val FORBIDDEN_EXACT_SKIP_WORDS: Set<String> = setOf(
        "关闭",
        "取消",
        "返回",
        "确定",
        "确认",
        "同意",
        "允许",
        "完成",
        "继续",
        "下一步",
        "打开",
        "进入",
        "首页",
        "我的",
        "搜索",
        "发现",
        "消息",
        "设置",
        "菜单",
        "更多",
        "分享",
        "删除",
        "卸载"
    )

    private val FORBIDDEN_SKIP_SUBSTRINGS: List<String> = listOf(
        "确定",
        "确认",
        "同意",
        "允许",
        "立即获取",
        "获取",
        "下载",
        "安装",
        "开通",
        "购买",
        "抢购",
        "支付",
        "付款",
        "下单",
        "充值",
        "续费",
        "领取",
        "免费领",
        "登录",
        "注册",
        "授权",
        "绑定",
        "删除",
        "卸载",
        "清空",
        "注销",
        "微信",
        "支付宝",
        "银行",
        "会员",
        "vip",
        "去广告",
        "免广告",
        "隐私",
        "协议",
        "权限",
        "密码",
        "验证",
        "实名",
        "转账",
        "提现",
        "查看详情",
        "了解详情",
        "去看看",
        "立即体验",
        "立即前往",
        "立即打开",
        "跳过登录",
        "跳过验证",
        "跳过引导",
        "跳过此步骤",
        "跳过片头",
        "允许跳过"
    )

    private val FORBIDDEN_GENERIC_EVIDENCE_WORDS: Set<String> = setOf(
        "首页",
        "我的",
        "消息",
        "搜索",
        "发现",
        "设置",
        "返回",
        "确定",
        "确认",
        "取消",
        "同意",
        "登录",
        "注册",
        "推荐",
        "关注",
        "全部",
        "更多",
        "分享",
        "收藏",
        "评论",
        "点赞",
        "购物",
        "购物车",
        "分类",
        "通知",
        "跳过",
        "关闭"
    )

    fun validatePackageName(packageName: String?): ValidationResult {
        val trimmed = packageName?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == GLOBAL_SCOPE_KEY) {
            return ValidationResult(valid = true, normalized = "")
        }
        if (ExternalRuleParserAndValidator.isProtectedPackage(trimmed)) {
            return ValidationResult(
                valid = false,
                errorReason = "受保护的应用（系统/支付/银行/微信/支付宝等）禁止配置自定义规则"
            )
        }
        if (!ExternalRuleParserAndValidator.isValidPackageName(trimmed)) {
            return ValidationResult(
                valid = false,
                errorReason = "应用包名格式无效"
            )
        }
        return ValidationResult(valid = true, normalized = trimmed)
    }

    fun validateSkipKeyword(
        raw: String,
        extraExcluded: Collection<String> = emptyList()
    ): ValidationResult {
        if (hasControlChars(raw)) {
            return ValidationResult(valid = false, errorReason = "跳过词不能包含换行或控制字符")
        }
        val normalized = collapseWhitespace(raw)
        if (normalized.length !in MIN_SKIP_KEYWORD_LENGTH..MAX_SKIP_KEYWORD_LENGTH) {
            return ValidationResult(
                valid = false,
                errorReason = "跳过词长度须在 $MIN_SKIP_KEYWORD_LENGTH-$MAX_SKIP_KEYWORD_LENGTH 个字符之间"
            )
        }
        if (!containsMeaningfulLetter(normalized)) {
            return ValidationResult(valid = false, errorReason = "跳过词不能仅为纯数字或标点符号")
        }

        val compactLower = normalized.replace(" ", "").lowercase(Locale.ROOT)
        if (compactLower in FORBIDDEN_EXACT_SKIP_WORDS) {
            return ValidationResult(
                valid = false,
                errorReason = "“$normalized”过于宽泛或属于高风险通用词，禁止作为跳过词"
            )
        }
        for (danger in FORBIDDEN_SKIP_SUBSTRINGS) {
            if (compactLower.contains(danger)) {
                return ValidationResult(
                    valid = false,
                    errorReason = "跳过词包含高风险或商业诱导敏感词（$danger）"
                )
            }
        }
        for (excluded in extraExcluded) {
            val exCompact = collapseWhitespace(excluded).replace(" ", "").lowercase(Locale.ROOT)
            if (exCompact.isNotEmpty() && (compactLower == exCompact || compactLower.contains(exCompact))) {
                return ValidationResult(
                    valid = false,
                    errorReason = "跳过词命中内置安全排除短语"
                )
            }
        }

        return ValidationResult(valid = true, normalized = normalized)
    }

    fun validateAdEvidenceKeyword(raw: String): ValidationResult {
        if (hasControlChars(raw)) {
            return ValidationResult(valid = false, errorReason = "广告特征词不能包含换行或控制字符")
        }
        val normalized = collapseWhitespace(raw)
        if (normalized.length !in MIN_EVIDENCE_KEYWORD_LENGTH..MAX_EVIDENCE_KEYWORD_LENGTH) {
            return ValidationResult(
                valid = false,
                errorReason = "广告特征词长度须在 $MIN_EVIDENCE_KEYWORD_LENGTH-$MAX_EVIDENCE_KEYWORD_LENGTH 个字符之间"
            )
        }
        if (!containsMeaningfulLetter(normalized)) {
            return ValidationResult(valid = false, errorReason = "广告特征词不能仅为纯数字或标点符号")
        }

        val compactLower = normalized.replace(" ", "").lowercase(Locale.ROOT)
        if (compactLower in FORBIDDEN_GENERIC_EVIDENCE_WORDS) {
            return ValidationResult(
                valid = false,
                errorReason = "“$normalized”属于常见应用导航或弹窗词，不能作为广告特征词"
            )
        }

        return ValidationResult(valid = true, normalized = normalized)
    }

    fun sanitizeRule(
        rule: CustomOcrRule,
        extraExcluded: Collection<String> = emptyList()
    ): CustomOcrRule? {
        val pkgResult = validatePackageName(rule.packageName)
        if (!pkgResult.valid) return null
        val normalizedPkg = pkgResult.normalized.takeIf { it.isNotEmpty() }

        val validSkips = ArrayList<String>()
        val seenSkips = HashSet<String>()
        for (kw in rule.skipKeywords) {
            if (validSkips.size >= MAX_SKIP_KEYWORDS_PER_RULE) break
            val res = validateSkipKeyword(kw, extraExcluded)
            if (res.valid) {
                val key = res.normalized.replace(" ", "").lowercase(Locale.ROOT)
                if (seenSkips.add(key)) {
                    validSkips.add(res.normalized)
                }
            }
        }

        val validEvidence = ArrayList<String>()
        val seenEvidence = HashSet<String>()
        for (kw in rule.adEvidenceKeywords) {
            if (validEvidence.size >= MAX_EVIDENCE_KEYWORDS_PER_RULE) break
            val res = validateAdEvidenceKeyword(kw)
            if (res.valid) {
                val key = res.normalized.replace(" ", "").lowercase(Locale.ROOT)
                if (seenEvidence.add(key)) {
                    validEvidence.add(res.normalized)
                }
            }
        }

        if (validSkips.isEmpty() && validEvidence.isEmpty()) return null

        val safeAppName = rule.appName.trim().take(64)
        return rule.copy(
            packageName = normalizedPkg,
            appName = safeAppName,
            skipKeywords = validSkips,
            adEvidenceKeywords = validEvidence
        )
    }

    private fun hasControlChars(raw: String): Boolean =
        raw.any { it == '\n' || it == '\r' || it == '\t' || it.code < 0x20 }

    private fun collapseWhitespace(raw: String): String =
        WHITESPACE_COLLAPSE_REGEX.replace(raw.trim(), " ")

    private fun containsMeaningfulLetter(text: String): Boolean =
        text.any { it.isLetter() }
}
