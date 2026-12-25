package com.qingping.app.engine

import com.qingping.app.model.RuleSource
import org.json.JSONArray
import org.json.JSONObject

data class NormalizedTapPoint(
    val xRatio: Float,
    val yRatio: Float,
    val activityHint: String
)

data class ScopedSplash(
    val activityName: String? = null,
    val versionName: String? = null,
    val evidenceViewId: String? = null
) {
    val hasAnyConstraint: Boolean
        get() = activityName != null || versionName != null || evidenceViewId != null
}

data class AppSkipRule(
    val packageName: String,
    val appName: String,
    val viewIds: Set<String> = emptySet(),
    val keywords: List<String> = emptyList(),
    val tapPoint: NormalizedTapPoint? = null,
    val scopedSplash: ScopedSplash? = null,
    val source: RuleSource = RuleSource.BUILTIN
)

data class SkipRuleConfig(
    val version: Int = 2,
    val globalSkipKeywords: List<String>,
    val excludedSkipPhrases: List<String>,
    val jumpDialogHints: List<String>,
    val jumpDialogSafeTargetHints: List<String>,
    val jumpDialogCancelLabels: List<String>,
    val defaultSafeBridgePackages: Set<String>,
    val appRulesByPackage: Map<String, AppSkipRule>
) {
    val splashRuleCount: Int
        get() = appRulesByPackage.size + globalSkipKeywords.size

    companion object {
        fun fromJson(rawJson: String): SkipRuleConfig {
            val root = JSONObject(rawJson)
            val appRulesMap = LinkedHashMap<String, AppSkipRule>()
            val rulesArr = root.optJSONArray("appRules") ?: JSONArray()
            for (i in 0 until rulesArr.length()) {
                val obj = rulesArr.optJSONObject(i) ?: continue
                val pkg = obj.optString("packageName").trim()
                if (pkg.isEmpty()) continue
                val tapObj = obj.optJSONObject("tapPoint")
                val tapPoint = if (tapObj != null) {
                    NormalizedTapPoint(
                        xRatio = tapObj.optDouble("xRatio", -1.0).toFloat(),
                        yRatio = tapObj.optDouble("yRatio", -1.0).toFloat(),
                        activityHint = tapObj.optString("activityHint", "")
                    ).takeIf { it.xRatio in 0f..1f && it.yRatio in 0f..1f }
                } else {
                    null
                }
                appRulesMap[pkg] = AppSkipRule(
                    packageName = pkg,
                    appName = obj.optString("appName", pkg),
                    viewIds = obj.optJSONArray("viewIds").toStringList().toSet(),
                    keywords = obj.optJSONArray("keywords").toStringList(),
                    tapPoint = tapPoint
                )
            }
            return SkipRuleConfig(
                version = root.optInt("version", 2),
                globalSkipKeywords = root.optJSONArray("globalSkipKeywords").toStringList(),
                excludedSkipPhrases = root.optJSONArray("excludedSkipPhrases").toStringList(),
                jumpDialogHints = root.optJSONArray("jumpDialogHints").toStringList(),
                jumpDialogSafeTargetHints = root.optJSONArray("jumpDialogSafeTargetHints").toStringList(),
                jumpDialogCancelLabels = root.optJSONArray("jumpDialogCancelLabels").toStringList(),
                defaultSafeBridgePackages = root.optJSONArray("defaultSafeBridgePackages")
                    .toStringList()
                    .toSet(),
                appRulesByPackage = appRulesMap
            )
        }

        private fun JSONArray?.toStringList(): List<String> {
            if (this == null) return emptyList()
            val out = ArrayList<String>(length())
            for (i in 0 until length()) {
                val value = optString(i).trim()
                if (value.isNotEmpty()) out.add(value)
            }
            return out
        }
    }
}
