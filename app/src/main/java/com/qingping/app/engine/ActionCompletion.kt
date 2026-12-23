package com.qingping.app.engine

/** Submission isn't execution. A cancelled or duplicate completion must not increase statistics. */
internal class ActionCompletion(private val onDone: () -> Unit) {
    private var finished = false
    fun finish(completed: Boolean) {
        if (finished) return
        finished = true
        if (completed) onDone()
    }
}

/** Pay-adjacent controls must never turn a stale/rejected semantic click into a screen tap. */
internal fun MatchDecision.ClickNode.executeClick(
    verifiedSemanticClick: () -> Boolean,
    legacyClick: () -> Boolean,
    onSemanticSuccess: () -> Unit
): Boolean {
    if (!semanticOnly) return legacyClick()
    if (!verifiedSemanticClick()) return false
    onSemanticSuccess()
    return true
}
