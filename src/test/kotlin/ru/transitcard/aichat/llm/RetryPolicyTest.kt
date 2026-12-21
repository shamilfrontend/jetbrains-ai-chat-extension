package ru.transitcard.aichat.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class RetryPolicyTest {
    @Test
    fun `retryable statuses include throttling and transient errors`() {
        assertTrue(RetryPolicy.isRetryableStatus(408))
        assertTrue(RetryPolicy.isRetryableStatus(429))
        assertTrue(RetryPolicy.isRetryableStatus(500))
        assertTrue(RetryPolicy.isRetryableStatus(502))
        assertTrue(RetryPolicy.isRetryableStatus(503))
        assertTrue(RetryPolicy.isRetryableStatus(504))
        assertFalse(RetryPolicy.isRetryableStatus(400))
        assertFalse(RetryPolicy.isRetryableStatus(401))
        assertFalse(RetryPolicy.isRetryableStatus(404))
    }

    @Test
    fun `parses seconds in retry-after and caps delay`() {
        assertEquals(3_000L, RetryPolicy.parseRetryAfter("3", 0L))
        assertEquals(120_000L, RetryPolicy.parseRetryAfter("120", 0L))
        assertEquals(300_000L, RetryPolicy.parseRetryAfter("9999", 0L))
        assertEquals(0L, RetryPolicy.parseRetryAfter("-5", 0L))
        assertNull(RetryPolicy.parseRetryAfter("", 0L))
        assertNull(RetryPolicy.parseRetryAfter(null, 0L))
    }

    @Test
    fun `parses http date retry-after`() {
        val now = Instant.parse("2026-12-17T10:00:00Z").toEpochMilli()
        val header = "Thu, 17 Dec 2026 10:00:05 GMT"
        assertEquals(5_000L, RetryPolicy.parseRetryAfter(header, now))
    }

    @Test
    fun `uses exponential backoff without header`() {
        assertEquals(1_000L, RetryPolicy.delayMillis(0, null))
        assertEquals(2_000L, RetryPolicy.delayMillis(1, null))
        assertEquals(4_000L, RetryPolicy.delayMillis(2, null))
        assertEquals(12_000L, RetryPolicy.delayMillis(2, "12"))
    }
}
