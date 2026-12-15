package com.symptree.core.auth

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Issue #35 — the limit the public sign-in surface is held to. */
class SlidingWindowRateLimiterTest {

    private class MutableClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val clock = MutableClock(Instant.parse("2026-12-15T10:00:00Z"))
    private val limiter = SlidingWindowRateLimiter(limit = 2, window = Duration.ofMinutes(1), clock = clock)

    @Test
    fun `events within the limit pass and the next one is refused with the wait`() {
        assertNull(limiter.tryAcquire("k"))
        clock.now = clock.now.plusSeconds(20)
        assertNull(limiter.tryAcquire("k"))

        val wait = limiter.tryAcquire("k")

        assertEquals(Duration.ofSeconds(40), wait, "the oldest event leaves the window in 40 s")
    }

    @Test
    fun `keys are counted apart`() {
        limiter.tryAcquire("a")
        limiter.tryAcquire("a")

        assertNotNull(limiter.tryAcquire("a"))
        assertNull(limiter.tryAcquire("b"))
    }

    @Test
    fun `a refused event is not counted, so the key gets in once the window moves`() {
        limiter.tryAcquire("k")
        limiter.tryAcquire("k")
        repeat(5) { limiter.tryAcquire("k") }

        clock.now = clock.now.plusSeconds(61)

        assertNull(limiter.tryAcquire("k"))
        assertNull(limiter.tryAcquire("k"))
    }
}
