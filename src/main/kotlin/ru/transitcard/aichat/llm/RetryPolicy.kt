package ru.transitcard.aichat.llm

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

object RetryPolicy {
    const val MAX_RETRIES = 3
    private const val BASE_DELAY_MS = 1_000L
    private const val MAX_DELAY_MS = 30_000L
    private const val MAX_RETRY_AFTER_MS = 300_000L

    fun isRetryableStatus(status: Int): Boolean =
        status == 408 || status == 429 || status == 500 || status == 502 || status == 503 || status == 504

    fun parseRetryAfter(header: String?, nowMillis: Long = System.currentTimeMillis()): Long? {
        val raw = header?.trim().orEmpty()
        if (raw.isEmpty()) return null
        raw.toLongOrNull()?.let { seconds ->
            return (seconds.coerceAtLeast(0) * 1000L).coerceAtMost(MAX_RETRY_AFTER_MS)
        }
        return runCatching {
            val target = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            (target - nowMillis).coerceIn(0L, MAX_RETRY_AFTER_MS)
        }.getOrNull()
    }

    fun delayMillis(attempt: Int, retryAfterHeader: String?): Long {
        parseRetryAfter(retryAfterHeader)?.let { return it }
        val exponential = BASE_DELAY_MS * (1L shl attempt.coerceIn(0, 5))
        return exponential.coerceAtMost(MAX_DELAY_MS)
    }
}
