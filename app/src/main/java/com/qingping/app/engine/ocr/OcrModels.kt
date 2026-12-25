package com.qingping.app.engine.ocr

import com.qingping.app.model.RuleSource

import com.qingping.app.engine.rules.CustomOcrRule

data class OcrRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int
        get() = (right - left).coerceAtLeast(0)

    val height: Int
        get() = (bottom - top).coerceAtLeast(0)

    val centerX: Int
        get() = left + width / 2

    val centerY: Int
        get() = top + height / 2

    val isValid: Boolean
        get() = right > left && bottom > top

    fun intersects(other: OcrRect): Boolean {
        return isValid &&
            other.isValid &&
            left < other.right &&
            right > other.left &&
            top < other.bottom &&
            bottom > other.top
    }

    fun containsPoint(x: Int, y: Int): Boolean {
        return isValid && x in left..right && y in top..bottom
    }

    fun expanded(padX: Int, padY: Int, maxW: Int, maxH: Int): OcrRect {
        val clampedMaxW = maxW.coerceAtLeast(0)
        val clampedMaxH = maxH.coerceAtLeast(0)
        val safePadX = padX.coerceAtLeast(0)
        val safePadY = padY.coerceAtLeast(0)
        val newLeft = (left - safePadX).coerceIn(0, clampedMaxW)
        val newTop = (top - safePadY).coerceIn(0, clampedMaxH)
        val newRight = (right + safePadX).coerceIn(newLeft, clampedMaxW)
        val newBottom = (bottom + safePadY).coerceIn(newTop, clampedMaxH)
        return OcrRect(
            left = newLeft,
            top = newTop,
            right = newRight,
            bottom = newBottom
        )
    }

    fun union(other: OcrRect): OcrRect {
        return OcrRect(
            left = minOf(left, other.left),
            top = minOf(top, other.top),
            right = maxOf(right, other.right),
            bottom = maxOf(bottom, other.bottom)
        )
    }
}

data class OcrTextBlock(
    val id: Int,
    val text: String,
    val bounds: OcrRect
)

enum class ButtonShapeKind {
    NONE,
    PILL,
    ROUNDED_RECT,
    CIRCLE
}

data class ButtonShapeEvidence(
    val shapeKind: ButtonShapeKind = ButtonShapeKind.NONE,
    val hasDistinctContainer: Boolean = false,
    val contrastRatio: Float = 0f,
    val interiorUniformity: Float = 0f,
    val edgeContinuity: Float = 0f,
    val containerBounds: OcrRect? = null,
    val hasProgressRing: Boolean = false
) {
    val isStrongButtonShape: Boolean
        get() = hasDistinctContainer &&
            shapeKind != ButtonShapeKind.NONE &&
            contrastRatio >= 1.45f &&
            interiorUniformity >= 0.45f &&
            edgeContinuity >= 0.45f
}

data class OcrScreenContext(
    val packageName: String,
    val activityName: String?,
    val screenWidth: Int,
    val screenHeight: Int,
    val textBlocks: List<OcrTextBlock>,
    val shapeByBlockId: Map<Int, ButtonShapeEvidence> = emptyMap(),
    val hasAccessibilityAdEvidence: Boolean = false,
    val isAdActivity: Boolean = false,
    val hasProtectedAccessibilityNode: Boolean = false,
    val isMiniProgramHost: Boolean = false,
    val customOcrRules: List<CustomOcrRule> = emptyList()
)

sealed interface OcrMatchDecision {
    data class TapTarget(
        val tapX: Int,
        val tapY: Int,
        val matchedBlockId: Int,
        val ruleLabel: String,
        val evidenceTags: Set<String>,
        val ruleSource: RuleSource = RuleSource.BUILTIN
    ) : OcrMatchDecision

    data class NoAction(val reason: String) : OcrMatchDecision
}

data class OcrDiagnosis(
    val decision: OcrMatchDecision,
    val plainReason: String,
    val suggestion: String,
    val hasAdEvidence: Boolean,
    val candidateBlockIds: Set<Int> = emptySet(),
    val matchedAdEvidenceBlockIds: Set<Int> = emptySet()
)
