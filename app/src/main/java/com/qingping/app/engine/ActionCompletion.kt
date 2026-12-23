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
