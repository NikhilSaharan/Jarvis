package com.jarvis.assistant.brain

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

/**
 * Tracks HTTP 429 rate-limit cooldowns per model (M7) so subsequent requests immediately
 * skip rate-limited models instead of wasting latency and quota retrying them.
 */
class ModelCooldownTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val defaultCooldownMs: Long = 30_000L,
    private val minCooldownMs: Long = 1_000L,
    private val maxCooldownMs: Long = 300_000L
) {
    private val cooldownUntilByModel = ConcurrentHashMap<String, Long>()

    fun parseRetryAfterMs(headerValue: String?): Long {
        val raw = headerValue?.trim().orEmpty()
        if (raw.isEmpty()) return defaultCooldownMs
        val seconds = raw.toDoubleOrNull() ?: return defaultCooldownMs
        val ms = (seconds * 1000.0).roundToLong()
        return ms.coerceIn(minCooldownMs, maxCooldownMs)
    }

    fun markRateLimited(modelId: String, retryAfterHeader: String?): Long {
        val durationMs = parseRetryAfterMs(retryAfterHeader)
        cooldownUntilByModel[modelId] = clockMs() + durationMs
        return durationMs
    }

    fun isCoolingDown(modelId: String): Boolean = remainingCooldownMs(modelId) > 0L

    fun remainingCooldownMs(modelId: String): Long {
        val until = cooldownUntilByModel[modelId] ?: return 0L
        val remaining = until - clockMs()
        if (remaining <= 0L) {
            cooldownUntilByModel.remove(modelId)
            return 0L
        }
        return remaining
    }

    /**
     * Returns ONLY models that are not currently cooling down (empty if all are rate-limited).
     */
    fun availableOnly(models: List<String>): List<String> {
        if (models.isEmpty()) return emptyList()
        return models.filter { !isCoolingDown(it) }
    }

    /**
     * Returns models that are currently ready in preferred order.
     * If all models are cooling down, returns the single model whose cooldown expires soonest.
     */
    fun orderedAvailable(models: List<String>): List<String> {
        if (models.isEmpty()) return emptyList()
        val ready = models.filter { !isCoolingDown(it) }
        if (ready.isNotEmpty()) return ready
        val soonest = models.minByOrNull { remainingCooldownMs(it) }
        return if (soonest != null) listOf(soonest) else emptyList()
    }

    fun clear() {
        cooldownUntilByModel.clear()
    }
}
