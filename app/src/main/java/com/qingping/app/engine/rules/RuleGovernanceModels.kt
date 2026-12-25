package com.qingping.app.engine.rules

import com.qingping.app.engine.AppSkipRule
import com.qingping.app.engine.ScopedSplash
import com.qingping.app.engine.SkipRuleConfig
import com.qingping.app.model.RuleSource

fun ruleKeyFor(source: RuleSource, packageName: String): String = "${source.name}:$packageName"

data class GovernedAppRule(
    val ruleKey: String,
    val packageName: String,
    val appName: String,
    val source: RuleSource,
    val viewIds: Set<String>,
    val keywords: List<String>,
    val enabled: Boolean,
    val conflictsWithBuiltin: Boolean,
    val overriddenByExternal: Boolean,
    val scopedSplash: ScopedSplash? = null
)

data class ExternalRuleBundle(
    val schemaVersion: Int = 1,
    val bundleName: String,
    val bundleVersion: String,
    val importedAtMs: Long,
    val rules: List<AppSkipRule>
)

data class RejectedRuleEntry(
    val packageName: String,
    val reason: String
)

data class RuleImportPreview(
    val bundleName: String,
    val bundleVersion: String,
    val acceptedCount: Int,
    val rejectedEntries: List<RejectedRuleEntry>,
    val conflictingPackages: List<String>,
    val candidateBundle: ExternalRuleBundle?,
    val fatalError: String? = null
)

data class MergedRuleState(
    val effectiveConfig: SkipRuleConfig,
    val governedRules: List<GovernedAppRule>,
    val builtinCount: Int,
    val externalCount: Int,
    val disabledCount: Int,
    val conflictCount: Int,
    val activeCount: Int,
    val externalBundleName: String? = null,
    val externalBundleVersion: String? = null,
    val externalImportedAtMs: Long? = null
)
