package ru.transitcard.aichat.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenEstimatorTest {
    @Test
    fun `image token estimate grows with data url length and is capped`() {
        assertEquals(TokenEstimator.IMAGE_TOKENS, TokenEstimator.estimateImage(null))
        assertEquals(TokenEstimator.IMAGE_TOKENS, TokenEstimator.estimateImage("data:image/png;base64,AAAA"))

        val medium = "data:image/jpeg;base64," + "A".repeat(20_000)
        assertEquals(TokenEstimator.tokensForChars(medium.length), TokenEstimator.estimateImage(medium))

        val huge = "data:image/jpeg;base64," + "A".repeat(14_000_000)
        assertEquals(TokenEstimator.MAX_IMAGE_TOKENS, TokenEstimator.estimateImage(huge))
    }

    @Test
    fun `legacy context text is not double counted when attachments exist`() {
        val withAttachment = ChatMessageRecord(
            id = "m1",
            role = "user",
            content = "hello",
            contextText = "x".repeat(4000),
            attachments = listOf(ChatAttachment(id = "a1", kind = "file", content = "abc")),
        )
        val expected = TokenEstimator.estimateText("hello") + TokenEstimator.estimateText("abc")
        assertEquals(expected, TokenEstimator.estimateMessages(listOf(withAttachment)))

        val legacy = ChatMessageRecord(
            id = "m2",
            role = "user",
            content = "hello",
            contextText = "x".repeat(4000),
        )
        assertTrue(TokenEstimator.estimateMessages(listOf(legacy)) > TokenEstimator.estimateText("hello"))
    }
}
