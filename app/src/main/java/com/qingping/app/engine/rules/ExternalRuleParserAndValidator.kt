package com.qingping.app.engine.rules

import com.qingping.app.engine.AppSkipRule
import com.qingping.app.engine.ScopedSplash
import com.qingping.app.engine.SkipRuleConfig
import com.qingping.app.model.RuleSource
import java.util.Locale

object ExternalRuleParserAndValidator {

    const val SUPPORTED_SCHEMA_VERSION = 2
    const val MAX_RAW_BYTES = 1_048_576
    const val MAX_RULES = 500
    const val MAX_VIEW_IDS_PER_RULE = 20
    const val MAX_KEYWORDS_PER_RULE = 10
    const val MAX_PACKAGE_NAME_LENGTH = 128
    const val MAX_VIEW_ID_LENGTH = 128
    const val MIN_KEYWORD_LENGTH = 2
    const val MAX_KEYWORD_LENGTH = 12

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    private val VIEW_ID_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+:id/[a-zA-Z0-9_.-]+$")

    private val PROTECTED_PACKAGES: Set<String> = setOf(
        "com.qingping.app",
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.intentresolver",
        "com.tencent.mm",
        "com.eg.android.alipaygphone",
        "com.unionpay"
    )

    private val PROTECTED_PACKAGE_SUBSTRINGS: List<String> = listOf(
        "bank",
        "wallet",
        "pay",
        "securitycenter",
        "keyguard",
        "inputmethod"
    )

    private val DANGEROUS_KEYWORDS: List<String> = listOf(
        "确定",
        "确认",
        "同意",
        "允许",
        "支付",
        "付款",
        "登录",
        "注册",
        "下载",
        "安装",
        "打开",
        "立即",
        "继续",
        "下一步",
        "完成",
        "删除",
        "卸载",
        "购买",
        "开通",
        "领取",
        "微信",
        "支付宝",
        "银行",
        "关闭",
        "取消",
        "返回",
        "跳过登录",
        "跳过验证",
        "跳过引导"
    )

    fun parseAndValidate(
        rawJson: String,
        builtinConfig: SkipRuleConfig,
        fallbackBundleName: String = "外部规则包",
        nowMs: Long = System.currentTimeMillis()
    ): RuleImportPreview {
        val defaultName = fallbackBundleName.trim().ifEmpty { "外部规则包" }.take(64)
        val rawBytes = rawJson.toByteArray(Charsets.UTF_8).size
        if (rawBytes > MAX_RAW_BYTES) {
            return fatalPreview(
                bundleName = defaultName,
                bundleVersion = "",
                error = "规则文件超过 1 MB 上限，已拒绝导入"
            )
        }
        val cleaned = rawJson.removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty()) {
            return fatalPreview(
                bundleName = defaultName,
                bundleVersion = "",
                error = "规则文件内容为空"
            )
        }

        val parsed = try {
            GovernanceJson.parse(cleaned)
        } catch (_: JsonSyntaxException) {
            return fatalPreview(
                bundleName = defaultName,
                bundleVersion = "",
                error = "JSON 格式无效，无法解析规则文件"
            )
        }

        @Suppress("UNCHECKED_CAST")
        val root = parsed as? Map<String, Any?> ?: return fatalPreview(
            bundleName = defaultName,
            bundleVersion = "",
            error = "规则文件根节点必须为 JSON 对象"
        )

        val bundleName = extractString(root, "bundleName")
            ?.ifEmpty { null }
            ?: extractString(root, "name")?.ifEmpty { null }
            ?: defaultName
        val normalizedBundleName = bundleName.take(64)

        val bundleVersion = extractVersionString(root) ?: "1.0"

        if (!root.containsKey("appRules")) {
            val isGkdStyle = root.containsKey("apps") ||
                root.containsKey("globalGroups") ||
                root.containsKey("categories")
            val message = if (isGkdStyle) {
                "暂不支持 GKD 或其他第三方规则格式，仅支持清屏原生 JSON 格式（需包含 appRules 数组）"
            } else {
                "非清屏原生规则格式：缺少 appRules 数组"
            }
            return fatalPreview(normalizedBundleName, bundleVersion, message)
        }

        var schemaVersion = 1
        if (root.containsKey("schemaVersion")) {
            val rawSchema = root["schemaVersion"]
            val schemaNum = when (rawSchema) {
                is Long -> rawSchema.takeIf { it in 1..SUPPORTED_SCHEMA_VERSION.toLong() }?.toInt()
                is Int -> rawSchema
                else -> null
            }
            if (schemaNum == null || schemaNum < 1 || schemaNum > SUPPORTED_SCHEMA_VERSION) {
                return fatalPreview(
                    normalizedBundleName,
                    bundleVersion,
                    "不支持的规则结构版本（schemaVersion=$rawSchema）"
                )
            }
            schemaVersion = schemaNum
        }
        if (root.keys.any { it !in setOf("schemaVersion", "bundleName", "name", "bundleVersion", "version", "importedAtMs", "appRules") }) {
            return fatalPreview(normalizedBundleName, bundleVersion, "含有无法表达的包级条件")
        }

        val rawRules = root["appRules"] as? List<*> ?: return fatalPreview(
            normalizedBundleName,
            bundleVersion,
            "非清屏原生规则格式：appRules 必须为数组"
        )

        if (rawRules.isEmpty()) {
            return fatalPreview(
                normalizedBundleName,
                bundleVersion,
                "规则文件中未包含任何应用规则"
            )
        }

        if (rawRules.size > MAX_RULES) {
            return fatalPreview(
                normalizedBundleName,
                bundleVersion,
                "规则数量超过上限（最多 $MAX_RULES 条，当前 ${rawRules.size} 条），已拒绝导入"
            )
        }

        val excludedPhrasesLower = builtinConfig.excludedSkipPhrases
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()

        val acceptedRules = ArrayList<AppSkipRule>()
        val rejectedEntries = ArrayList<RejectedRuleEntry>()
        val conflictingPackages = ArrayList<String>()
        val seenPackages = HashSet<String>()

        for ((index, item) in rawRules.withIndex()) {
            val fallbackId = "#${index + 1}"
            @Suppress("UNCHECKED_CAST")
            val ruleObj = item as? Map<String, Any?>
            if (ruleObj == null) {
                rejectedEntries.add(RejectedRuleEntry(fallbackId, "规则条目格式错误，必须为对象"))
                continue
            }

            val rawPkg = ruleObj["packageName"] as? String
            val pkg = rawPkg?.trim().orEmpty()
            if (pkg.isEmpty()) {
                rejectedEntries.add(RejectedRuleEntry(fallbackId, "包名为空"))
                continue
            }

            if (isProtectedPackage(pkg)) {
                rejectedEntries.add(
                    RejectedRuleEntry(pkg, "属于受保护的系统、支付或清屏自身应用，不允许外部规则接管")
                )
                continue
            }

            if (!isValidPackageName(pkg)) {
                rejectedEntries.add(RejectedRuleEntry(pkg, "包名格式无效或超过长度上限"))
                continue
            }

            if (!seenPackages.add(pkg)) {
                rejectedEntries.add(RejectedRuleEntry(pkg, "同一规则包内存在重复包名，已跳过重复项"))
                continue
            }

            val allowedRuleKeys = if (schemaVersion == 2) {
                setOf("packageName", "appName", "viewIds", "keywords", "tapPoint", "scope")
            } else {
                setOf("packageName", "appName", "viewIds", "keywords", "tapPoint")
            }
            if (ruleObj.keys.any { it !in allowedRuleKeys }) {
                rejectedEntries.add(RejectedRuleEntry(pkg, "含有无法表达的规则条件"))
                continue
            }

            if (ruleObj.containsKey("tapPoint") && ruleObj["tapPoint"] != null) {
                rejectedEntries.add(
                    RejectedRuleEntry(pkg, "外部规则禁止包含固定坐标点击（tapPoint）")
                )
                continue
            }

            val viewIdsValue = ruleObj["viewIds"]
            val rawViewIds: List<*> = when (viewIdsValue) {
                null -> emptyList<Any?>()
                is List<*> -> viewIdsValue
                else -> {
                    rejectedEntries.add(RejectedRuleEntry(pkg, "viewIds 字段必须为字符串数组"))
                    continue
                }
            }
            if (rawViewIds.size > MAX_VIEW_IDS_PER_RULE) {
                rejectedEntries.add(
                    RejectedRuleEntry(pkg, "viewIds 数量超过单条上限（最多 $MAX_VIEW_IDS_PER_RULE 个）")
                )
                continue
            }

            val keywordsValue = ruleObj["keywords"]
            val rawKeywords: List<*> = when (keywordsValue) {
                null -> emptyList<Any?>()
                is List<*> -> keywordsValue
                else -> {
                    rejectedEntries.add(RejectedRuleEntry(pkg, "keywords 字段必须为字符串数组"))
                    continue
                }
            }
            if (rawKeywords.size > MAX_KEYWORDS_PER_RULE) {
                rejectedEntries.add(
                    RejectedRuleEntry(pkg, "keywords 数量超过单条上限（最多 $MAX_KEYWORDS_PER_RULE 个）")
                )
                continue
            }

            val validViewIds = LinkedHashSet<String>()
            var invalidViewIdCount = 0
            for (rawId in rawViewIds) {
                val idStr = (rawId as? String)?.trim()
                if (idStr != null && isValidViewId(idStr)) {
                    validViewIds.add(idStr)
                } else {
                    invalidViewIdCount++
                }
            }

            val validKeywords = LinkedHashSet<String>()
            var lastKeywordRejectReason: String? = null
            for (rawKw in rawKeywords) {
                val kwStr = (rawKw as? String)?.trim()
                if (kwStr == null) {
                    lastKeywordRejectReason = "关键词类型无效"
                    continue
                }
                val kwError = validateKeyword(kwStr, excludedPhrasesLower)
                if (kwError == null) {
                    validKeywords.add(kwStr)
                } else {
                    lastKeywordRejectReason = kwError
                }
            }

            if (validViewIds.isEmpty() && validKeywords.isEmpty()) {
                val reason = when {
                    lastKeywordRejectReason != null && invalidViewIdCount > 0 ->
                        "viewIds 与 keywords 均未通过安全校验（$lastKeywordRejectReason）"
                    lastKeywordRejectReason != null -> lastKeywordRejectReason
                    invalidViewIdCount > 0 -> "所有 viewIds 格式无效或包含非法字符"
                    else -> "缺少有效的 viewIds 或 keywords"
                }
                rejectedEntries.add(RejectedRuleEntry(pkg, reason))
                continue
            }

            var parsedScope: ScopedSplash? = null
            if (schemaVersion == 2 && ruleObj.containsKey("scope") && ruleObj["scope"] != null) {
                val (scope, scopeError) = parseOptionalScope(ruleObj["scope"], validViewIds)
                if (scopeError != null) {
                    rejectedEntries.add(RejectedRuleEntry(pkg, scopeError))
                    continue
                }
                parsedScope = scope
            }

            val appName = (ruleObj["appName"] as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(64)
                ?: pkg

            acceptedRules.add(
                AppSkipRule(
                    packageName = pkg,
                    appName = appName,
                    viewIds = validViewIds,
                    keywords = validKeywords.toList(),
                    tapPoint = null,
                    scopedSplash = parsedScope
                )
            )
            if (builtinConfig.appRulesByPackage.containsKey(pkg)) {
                conflictingPackages.add(pkg)
            }
        }

        val candidateBundle = if (acceptedRules.isNotEmpty()) {
            ExternalRuleBundle(
                schemaVersion = schemaVersion,
                bundleName = normalizedBundleName,
                bundleVersion = bundleVersion,
                importedAtMs = nowMs,
                rules = acceptedRules
            )
        } else {
            null
        }

        return RuleImportPreview(
            bundleName = normalizedBundleName,
            bundleVersion = bundleVersion,
            acceptedCount = candidateBundle?.rules?.size ?: 0,
            rejectedEntries = rejectedEntries,
            conflictingPackages = conflictingPackages,
            candidateBundle = candidateBundle,
            fatalError = null
        )
    }

    private val ACTIVITY_NAME_REGEX = Regex("^\\.?[a-zA-Z_][a-zA-Z0-9_$]*(\\.[a-zA-Z_][a-zA-Z0-9_$]*)*$")
    private val VERSION_NAME_REGEX = Regex("^[0-9A-Za-z.][0-9A-Za-z._+-]{0,39}$")

    /** Optional scope constraints for schema v2; every sub-field is optional. */
    private fun parseOptionalScope(
        rawScope: Any?,
        validViewIds: Set<String>
    ): Pair<ScopedSplash?, String?> {
        val scope = rawScope as? Map<*, *>
            ?: return null to "scope 字段必须为对象"
        if (scope.keys.any { it !in setOf("activityName", "versionName", "evidenceViewId") }) {
            return null to "scope 含有不支持的限定字段"
        }

        val activityName = when (val raw = scope["activityName"]) {
            null -> null
            is String -> raw.trim().takeIf { it.isNotEmpty() }?.also { act ->
                if (act.length > 200 || !ACTIVITY_NAME_REGEX.matches(act)) {
                    return null to "scope.activityName 格式无效"
                }
            }
            else -> return null to "scope.activityName 必须为字符串"
        }

        val versionName = when (val raw = scope["versionName"]) {
            null -> null
            is String -> raw.trim().takeIf { it.isNotEmpty() }?.also { ver ->
                if (!VERSION_NAME_REGEX.matches(ver)) {
                    return null to "scope.versionName 格式无效"
                }
            }
            else -> return null to "scope.versionName 必须为字符串"
        }

        val evidenceViewId = when (val raw = scope["evidenceViewId"]) {
            null -> null
            is String -> raw.trim().takeIf { it.isNotEmpty() }?.also { ev ->
                if (!isValidViewId(ev)) {
                    return null to "scope.evidenceViewId 格式无效"
                }
                if (validViewIds.size == 1 && ev in validViewIds) {
                    return null to "scope.evidenceViewId 不能与唯一目标控件 ID 相同"
                }
            }
            else -> return null to "scope.evidenceViewId 必须为字符串"
        }

        val parsed = ScopedSplash(
            activityName = activityName,
            versionName = versionName,
            evidenceViewId = evidenceViewId
        )
        return (if (parsed.hasAnyConstraint) parsed else null) to null
    }

    internal fun isValidPackageName(packageName: String): Boolean {
        if (packageName.isEmpty() || packageName.length > MAX_PACKAGE_NAME_LENGTH) return false
        return PACKAGE_NAME_REGEX.matches(packageName)
    }

    internal fun isProtectedPackage(packageName: String): Boolean {
        val lower = packageName.trim().lowercase(Locale.ROOT)
        if (lower in PROTECTED_PACKAGES) return true
        if (lower.startsWith("com.qingping.app.")) return true
        return PROTECTED_PACKAGE_SUBSTRINGS.any { lower.contains(it) }
    }

    internal fun isValidViewId(viewId: String): Boolean {
        if (viewId.isEmpty() || viewId.length > MAX_VIEW_ID_LENGTH) return false
        if (viewId.any { it.isWhitespace() } || viewId.contains('*') || viewId.contains('?')) {
            return false
        }
        if (!VIEW_ID_REGEX.matches(viewId)) return false
        val idPackage = viewId.substringBefore(":id/")
        if (isProtectedPackage(idPackage)) return false
        return true
    }

    internal fun validateKeyword(
        keyword: String,
        excludedPhrasesLower: Set<String>
    ): String? {
        if (keyword.length !in MIN_KEYWORD_LENGTH..MAX_KEYWORD_LENGTH) {
            return "关键词长度须在 $MIN_KEYWORD_LENGTH-$MAX_KEYWORD_LENGTH 个字符之间"
        }
        if (keyword.any { it == '\n' || it == '\r' || it == '\t' || it.code < 0x20 }) {
            return "关键词包含非法控制字符"
        }

        val lower = keyword.lowercase(Locale.ROOT)
        if (lower in excludedPhrasesLower || excludedPhrasesLower.any { lower.contains(it) }) {
            return "关键词命中内置排除短语"
        }

        val withoutCloseAd = keyword.replace("关闭广告", "")
        for (danger in DANGEROUS_KEYWORDS) {
            val hit = if (danger == "关闭") {
                withoutCloseAd.contains("关闭")
            } else {
                keyword.contains(danger)
            }
            if (hit) {
                return "关键词包含高风险操作或商业敏感词（$danger）"
            }
        }

        val hasSplashCue = keyword.contains("跳过") ||
            lower.contains("skip") ||
            keyword.contains("关闭广告")
        if (!hasSplashCue) {
            return "关键词缺少明确的开屏跳过标识（需包含“跳过”、\"skip\"或“关闭广告”）"
        }

        return null
    }

    private fun extractString(map: Map<String, Any?>, key: String): String? =
        (map[key] as? String)?.trim()

    private fun extractVersionString(root: Map<String, Any?>): String? {
        val raw = root["bundleVersion"] ?: root["version"] ?: return null
        return when (raw) {
            is String -> raw.trim().takeIf { it.isNotEmpty() }?.take(32)
            is Long -> raw.toString()
            is Int -> raw.toString()
            is Number -> raw.toString().take(32)
            else -> null
        }
    }

    private fun fatalPreview(
        bundleName: String,
        bundleVersion: String,
        error: String
    ): RuleImportPreview = RuleImportPreview(
        bundleName = bundleName,
        bundleVersion = bundleVersion,
        acceptedCount = 0,
        rejectedEntries = emptyList(),
        conflictingPackages = emptyList(),
        candidateBundle = null,
        fatalError = error
    )
}

object RuleMerger {

    fun merge(
        builtinConfig: SkipRuleConfig,
        externalBundle: ExternalRuleBundle?,
        disabledRuleKeys: Set<String>
    ): MergedRuleState {
        val builtinMap = builtinConfig.appRulesByPackage
        val externalMap = LinkedHashMap<String, AppSkipRule>()
        externalBundle?.rules.orEmpty().forEach { rule ->
            if (!externalMap.containsKey(rule.packageName)) {
                externalMap[rule.packageName] = rule.copy(tapPoint = null)
            }
        }

        val enabledExternalPackages = HashSet<String>()
        for (pkg in externalMap.keys) {
            if (ruleKeyFor(RuleSource.EXTERNAL, pkg) !in disabledRuleKeys) {
                enabledExternalPackages.add(pkg)
            }
        }

        val governedRules = ArrayList<GovernedAppRule>(externalMap.size + builtinMap.size)
        for ((pkg, extRule) in externalMap) {
            val key = ruleKeyFor(RuleSource.EXTERNAL, pkg)
            governedRules.add(
                GovernedAppRule(
                    ruleKey = key,
                    packageName = pkg,
                    appName = extRule.appName,
                    source = RuleSource.EXTERNAL,
                    viewIds = extRule.viewIds,
                    keywords = extRule.keywords,
                    enabled = pkg in enabledExternalPackages,
                    conflictsWithBuiltin = builtinMap.containsKey(pkg),
                    overriddenByExternal = false,
                    scopedSplash = extRule.scopedSplash
                )
            )
        }

        for ((pkg, builtinRule) in builtinMap) {
            val key = ruleKeyFor(RuleSource.BUILTIN, pkg)
            governedRules.add(
                GovernedAppRule(
                    ruleKey = key,
                    packageName = pkg,
                    appName = builtinRule.appName,
                    source = RuleSource.BUILTIN,
                    viewIds = builtinRule.viewIds,
                    keywords = builtinRule.keywords,
                    enabled = key !in disabledRuleKeys,
                    conflictsWithBuiltin = false,
                    overriddenByExternal = pkg in enabledExternalPackages
                )
            )
        }

        val effectiveAppRules = LinkedHashMap<String, AppSkipRule>()
        for ((pkg, builtinRule) in builtinMap) {
            if (ruleKeyFor(RuleSource.BUILTIN, pkg) !in disabledRuleKeys) {
                effectiveAppRules[pkg] = builtinRule.copy(source = RuleSource.BUILTIN)
            }
        }
        for ((pkg, extRule) in externalMap) {
            if (pkg in enabledExternalPackages) {
                effectiveAppRules[pkg] = extRule.copy(tapPoint = null, source = RuleSource.EXTERNAL)
            }
        }

        // Preserve all builtin safety lists verbatim; external rules may only affect appRulesByPackage.
        val effectiveConfig = builtinConfig.copy(
            appRulesByPackage = effectiveAppRules
        )

        val disabledCount = governedRules.count { !it.enabled }
        val conflictCount = externalMap.keys.count { builtinMap.containsKey(it) }

        return MergedRuleState(
            effectiveConfig = effectiveConfig,
            governedRules = governedRules,
            builtinCount = builtinMap.size,
            externalCount = externalMap.size,
            disabledCount = disabledCount,
            conflictCount = conflictCount,
            activeCount = effectiveAppRules.size,
            externalBundleName = externalBundle?.bundleName,
            externalBundleVersion = externalBundle?.bundleVersion,
            externalImportedAtMs = externalBundle?.importedAtMs
        )
    }
}

object ExternalRuleJsonCodec {

    fun toJson(bundle: ExternalRuleBundle): String {
        val root = LinkedHashMap<String, Any?>()
        root["schemaVersion"] = bundle.schemaVersion
        root["bundleName"] = bundle.bundleName
        root["bundleVersion"] = bundle.bundleVersion
        root["importedAtMs"] = bundle.importedAtMs
        root["appRules"] = bundle.rules.map { rule ->
            LinkedHashMap<String, Any?>().apply {
                put("packageName", rule.packageName)
                put("appName", rule.appName)
                put("viewIds", rule.viewIds.toList())
                if (rule.keywords.isNotEmpty() || rule.scopedSplash == null) {
                    put("keywords", rule.keywords)
                }
                val scoped = rule.scopedSplash
                if (scoped != null && scoped.hasAnyConstraint) {
                    val scopeMap = LinkedHashMap<String, Any?>()
                    scoped.activityName?.let { scopeMap["activityName"] = it }
                    scoped.versionName?.let { scopeMap["versionName"] = it }
                    scoped.evidenceViewId?.let { scopeMap["evidenceViewId"] = it }
                    put("scope", scopeMap)
                }
            }
        }
        return GovernanceJson.stringify(root)
    }

    private val EMPTY_BASE_CONFIG = SkipRuleConfig(
        globalSkipKeywords = emptyList(),
        excludedSkipPhrases = emptyList(),
        jumpDialogHints = emptyList(),
        jumpDialogSafeTargetHints = emptyList(),
        jumpDialogCancelLabels = emptyList(),
        defaultSafeBridgePackages = emptySet(),
        appRulesByPackage = emptyMap()
    )

    fun fromStorageJson(
        raw: String,
        builtinConfig: SkipRuleConfig? = null
    ): ExternalRuleBundle? {
        if (raw.toByteArray(Charsets.UTF_8).size > ExternalRuleParserAndValidator.MAX_RAW_BYTES) {
            return null
        }
        val cleaned = raw.removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty()) return null

        val parsed = try {
            GovernanceJson.parse(cleaned)
        } catch (_: JsonSyntaxException) {
            return null
        }

        @Suppress("UNCHECKED_CAST")
        val root = parsed as? Map<String, Any?> ?: return null
        val schemaVersion = when (val rawSchema = root["schemaVersion"]) {
            is Long -> rawSchema.takeIf { it in 1..ExternalRuleParserAndValidator.SUPPORTED_SCHEMA_VERSION.toLong() }?.toInt() ?: return null
            is Int -> rawSchema
            else -> return null
        }
        if (schemaVersion < 1 || schemaVersion > ExternalRuleParserAndValidator.SUPPORTED_SCHEMA_VERSION) {
            return null
        }
        val bundleName = (root["bundleName"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val bundleVersion = (root["bundleVersion"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val importedAtMs = when (val rawTs = root["importedAtMs"]) {
            is Long -> rawTs
            is Int -> rawTs.toLong()
            else -> return null
        }
        if (schemaVersion == 2) {
            return ExternalRuleParserAndValidator.parseAndValidate(
                rawJson = raw,
                builtinConfig = builtinConfig ?: EMPTY_BASE_CONFIG,
                nowMs = importedAtMs
            ).candidateBundle
        }
        if (root.keys.any { it !in setOf("schemaVersion", "bundleName", "bundleVersion", "importedAtMs", "appRules") }) return null
        val rawRules = root["appRules"] as? List<*> ?: return null
        if (rawRules.isEmpty() || rawRules.size > ExternalRuleParserAndValidator.MAX_RULES) {
            return null
        }

        val excludedPhrasesLower = builtinConfig?.excludedSkipPhrases
            .orEmpty()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()

        val rules = ArrayList<AppSkipRule>(rawRules.size)
        val seen = HashSet<String>()
        for (item in rawRules) {
            @Suppress("UNCHECKED_CAST")
            val obj = item as? Map<String, Any?> ?: continue
            if (obj.keys.any { it !in setOf("packageName", "appName", "viewIds", "keywords", "tapPoint") }) continue
            val pkg = (obj["packageName"] as? String)?.trim().orEmpty()
            if (pkg.isEmpty() ||
                ExternalRuleParserAndValidator.isProtectedPackage(pkg) ||
                !ExternalRuleParserAndValidator.isValidPackageName(pkg) ||
                !seen.add(pkg)
            ) {
                continue
            }
            if (obj.containsKey("tapPoint") && obj["tapPoint"] != null) {
                continue
            }
            val rawViewIds = (obj["viewIds"] as? List<*>) ?: emptyList<Any?>()
            if (rawViewIds.size > ExternalRuleParserAndValidator.MAX_VIEW_IDS_PER_RULE) continue
            val viewIds = rawViewIds.mapNotNull { (it as? String)?.trim() }
                .filter { ExternalRuleParserAndValidator.isValidViewId(it) }
                .toCollection(LinkedHashSet())

            val rawKeywords = (obj["keywords"] as? List<*>) ?: emptyList<Any?>()
            if (rawKeywords.size > ExternalRuleParserAndValidator.MAX_KEYWORDS_PER_RULE) continue
            val keywords = rawKeywords.mapNotNull { (it as? String)?.trim() }
                .filter { ExternalRuleParserAndValidator.validateKeyword(it, excludedPhrasesLower) == null }
                .distinct()

            if (viewIds.isEmpty() && keywords.isEmpty()) continue

            val appName = (obj["appName"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: pkg
            rules.add(
                AppSkipRule(
                    packageName = pkg,
                    appName = appName,
                    viewIds = viewIds,
                    keywords = keywords,
                    tapPoint = null
                )
            )
        }

        if (rules.isEmpty()) return null

        return ExternalRuleBundle(
            schemaVersion = schemaVersion,
            bundleName = bundleName,
            bundleVersion = bundleVersion,
            importedAtMs = importedAtMs,
            rules = rules
        )
    }
}

internal class JsonSyntaxException(message: String) : RuntimeException(message)

/**
 * Pure-Kotlin RFC 8259 JSON parser and serializer so rule parsing/validation and codec
 * round-trips work identically on Android and in pure-JVM unit tests (where Android's
 * stubbed org.json returns default null/0 values).
 */
internal object GovernanceJson {

    private const val MAX_DEPTH = 64

    fun parse(input: String): Any? {
        val reader = Reader(input)
        val value = reader.readValue(0)
        reader.skipWhitespace()
        if (!reader.isAtEnd()) {
            throw JsonSyntaxException("Unexpected trailing character at ${reader.pos}")
        }
        return value
    }

    fun stringify(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> sb.append(value.toString())
            is String -> writeString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Reader(private val src: String) {
        var pos: Int = 0
            private set

        fun isAtEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        fun readValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw JsonSyntaxException("JSON nesting too deep")
            skipWhitespace()
            if (pos >= src.length) throw JsonSyntaxException("Unexpected end of JSON")
            return when (src[pos]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> throw JsonSyntaxException("Unexpected character '${src[pos]}' at $pos")
            }
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (pos >= src.length || src[pos] != '"') {
                    throw JsonSyntaxException("Expected object key string at $pos")
                }
                val key = readString()
                skipWhitespace()
                if (pos >= src.length || src[pos] != ':') {
                    throw JsonSyntaxException("Expected ':' after key at $pos")
                }
                pos++
                val value = readValue(depth)
                if (map.containsKey(key)) throw JsonSyntaxException("Duplicate object key")
                map[key] = value
                skipWhitespace()
                if (pos >= src.length) throw JsonSyntaxException("Unterminated object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw JsonSyntaxException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue(depth))
                skipWhitespace()
                if (pos >= src.length) throw JsonSyntaxException("Unterminated array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw JsonSyntaxException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun readString(): String {
            pos++ // opening '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= src.length) throw JsonSyntaxException("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) {
                                    throw JsonSyntaxException("Incomplete unicode escape")
                                }
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw JsonSyntaxException("Invalid unicode escape: $hex")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw JsonSyntaxException("Invalid escape '\\$esc'")
                        }
                    }
                    ch.code < 0x20 -> throw JsonSyntaxException("Unescaped control char in string")
                    else -> sb.append(ch)
                }
            }
            throw JsonSyntaxException("Unterminated string")
        }

        private fun readLiteral(expected: String, result: Any?): Any? {
            if (!src.startsWith(expected, pos)) {
                throw JsonSyntaxException("Expected '$expected' at $pos")
            }
            pos += expected.length
            return result
        }

        private fun readNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            if (pos >= src.length) throw JsonSyntaxException("Invalid number")
            if (src[pos] == '0') {
                pos++
            } else if (src[pos] in '1'..'9') {
                while (pos < src.length && src[pos] in '0'..'9') pos++
            } else {
                throw JsonSyntaxException("Invalid number at $pos")
            }
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= src.length || src[pos] !in '0'..'9') {
                    throw JsonSyntaxException("Invalid fraction at $pos")
                }
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                if (pos >= src.length || src[pos] !in '0'..'9') {
                    throw JsonSyntaxException("Invalid exponent at $pos")
                }
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw JsonSyntaxException("Invalid double: $token")
            } else {
                token.toLongOrNull()
                    ?: token.toDoubleOrNull()
                    ?: throw JsonSyntaxException("Invalid number: $token")
            }
        }
    }
}
