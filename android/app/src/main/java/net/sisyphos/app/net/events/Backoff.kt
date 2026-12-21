package net.sisyphos.app.net.events

import kotlin.random.Random

/**
 * Reconnect delays (A9): 1 s, 2 s, 4 s ... capped at 60 s, each with +-20% jitter. The jitter is applied after
 * the cap, so a capped delay lies in 48..72 s. [reset] starts over (called after 30 s of stable connection).
 */
class Backoff(
    private val baseMs: Long = 1_000,
    private val maxMs: Long = 60_000,
    private val jitter: Double = 0.2,
    private val random: () -> Double = { Random.nextDouble() },
) {
    private var attempt = 0

    /** The delay before the next attempt, in milliseconds. */
    fun next(): Long {
        var delay = baseMs
        repeat(attempt) { if (delay < maxMs) delay = minOf(maxMs, delay * 2) }
        if (delay < maxMs) attempt++
        val factor = 1.0 + jitter * (2 * random().coerceIn(0.0, 1.0) - 1)
        return (delay * factor).toLong()
    }

    fun reset() {
        attempt = 0
    }
}
