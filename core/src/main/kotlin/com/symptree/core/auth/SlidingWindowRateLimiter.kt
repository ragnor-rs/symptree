package com.symptree.core.auth

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * At most [limit] events per key in any [window] (issue #35). Held in memory: it
 * resets when `core` restarts and is not shared between replicas, which is the
 * size of deployment `core` has today.
 *
 * [tryAcquire] counts an event and answers whether it is within the limit; an
 * event over the limit is not counted, so a caller that keeps knocking is let in
 * again once the window has moved past its earlier events.
 */
class SlidingWindowRateLimiter(
    private val limit: Int,
    private val window: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val events = ConcurrentHashMap<String, ArrayDeque<Instant>>()

    /** `null` when the event is allowed, else how long until the key may try again. */
    fun tryAcquire(key: String): Duration? {
        val now = clock.instant()
        val horizon = now.minus(window)
        val queue = events.computeIfAbsent(key) { ArrayDeque() }
        synchronized(queue) {
            while (queue.isNotEmpty() && !queue.peekFirst().isAfter(horizon)) queue.pollFirst()
            if (queue.size >= limit) {
                return Duration.between(horizon, queue.peekFirst()).coerceAtLeast(Duration.ofSeconds(1))
            }
            queue.addLast(now)
        }
        if (events.size > SWEEP_THRESHOLD) sweep(horizon)
        return null
    }

    /** Drop keys whose every event has left the window, so the map does not grow without bound. */
    private fun sweep(horizon: Instant) {
        events.entries.removeIf { (_, queue) ->
            synchronized(queue) { queue.isEmpty() || !queue.peekLast().isAfter(horizon) }
        }
    }

    private companion object {
        const val SWEEP_THRESHOLD = 10_000
    }
}
