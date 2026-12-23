package com.qingping.app.engine

import org.json.JSONArray
import org.json.JSONObject

data class NormalizedTapPoint(
    val xRatio: Float,
    val yRatio: Float,
    val activityHint: String
)

data class AppSkipRule(
    val packageName: String,
    val appName: String,
    val viewIds: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val tapPoint: NormalizedTapPoint? = null
)

data class SkipRuleConfig(
    val version: Int = 1,
    val globalSkipKeywords: List<String>,
    val excludedSkipPhrases: List<String>,
    val jumpDialogHints: List<String>,
    val jumpDialogCancelLabels: List<String>,
    val defaultSafeBridgePackages: Set<String>,
    val appRulesByPackage: Map<String, AppSkipRule>
) {
    val totalRuleCount: Int
        get() = appRulesByPackage.size + globalSkipKeywords.size + jumpDialogHints.size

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
                    viewIds = obj.optJSONArray("viewIds").toStringList(),
                    keywords = obj.optJSONArray("keywords").toStringList(),
                    tapPoint = tapPoint
                )
            }
            return SkipRuleConfig(
                version = root.optInt("version", 1),
                globalSkipKeywords = root.optJSONArray("globalSkipKeywords").toStringList(),
                excludedSkipPhrases = root.optJSONArray("excludedSkipPhrases").toStringList(),
                jumpDialogHints = root.optJSONArray("jumpDialogHints").toStringList(),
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
