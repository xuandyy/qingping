package com.qingping.app.engine

class CooldownTracker(
    private val defaultCooldownMs: Long = 1_500L
) {
    private val lastActionTimes = HashMap<String, Long>()

    @Synchronized
    fun canTrigger(key: String, nowMs: Long, cooldownMs: Long = defaultCooldownMs): Boolean {
        val previous = lastActionTimes[key] ?: return true
        return (nowMs - previous) >= cooldownMs
    }

    @Synchronized
    fun record(key: String, nowMs: Long) {
        lastActionTimes[key] = nowMs
    }

    @Synchronized
    fun clear() {
        lastActionTimes.clear()
    }
}
