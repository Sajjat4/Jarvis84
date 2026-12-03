package com.jarvis.assistant.automation.accessibility

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Atomic single-click execution lock & short-window debounce guard for Send / Submit controls.
 * Guarantees at most ONE clean click is dispatched even under concurrent calls or rapid double triggers.
 */
object SendClickGuard {

    const val DEFAULT_COOLDOWN_MS = 1_200L

    private val isClicking = AtomicBoolean(false)
    private val stateLock = Any()

    @Volatile
    private var lastSucceededKey: String? = null

    @Volatile
    private var lastSucceededAtMs: Long = 0L

    fun isClickInFlight(): Boolean = isClicking.get()

    fun tryAcquire(
        targetKey: String = "send_submit",
        nowMs: Long = System.currentTimeMillis(),
        cooldownMs: Long = DEFAULT_COOLDOWN_MS
    ): Boolean {
        if (!isClicking.compareAndSet(false, true)) {
            return false
        }
        val normKey = normalizeKey(targetKey)
        val blockedByCooldown = synchronized(stateLock) {
            lastSucceededAtMs > 0L &&
                nowMs >= lastSucceededAtMs &&
                (nowMs - lastSucceededAtMs) < cooldownMs &&
                lastSucceededKey == normKey
        }
        if (blockedByCooldown) {
            isClicking.set(false)
            return false
        }
        return true
    }

    fun release(
        targetKey: String = "send_submit",
        succeeded: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (succeeded) {
            val normKey = normalizeKey(targetKey)
            synchronized(stateLock) {
                lastSucceededKey = normKey
                lastSucceededAtMs = nowMs
            }
        }
        isClicking.set(false)
    }

    inline fun withSingleClick(
        targetKey: String = "send_submit",
        nowMs: Long = System.currentTimeMillis(),
        cooldownMs: Long = DEFAULT_COOLDOWN_MS,
        block: () -> Boolean
    ): Boolean {
        if (!tryAcquire(targetKey = targetKey, nowMs = nowMs, cooldownMs = cooldownMs)) {
            return false
        }
        var succeeded = false
        return try {
            succeeded = block()
            succeeded
        } finally {
            release(targetKey = targetKey, succeeded = succeeded, nowMs = nowMs)
        }
    }

    fun resetForTests() {
        synchronized(stateLock) {
            lastSucceededKey = null
            lastSucceededAtMs = 0L
        }
        isClicking.set(false)
    }

    private fun normalizeKey(key: String): String =
        key.trim().lowercase(Locale.ROOT).ifBlank { "send_submit" }
}
