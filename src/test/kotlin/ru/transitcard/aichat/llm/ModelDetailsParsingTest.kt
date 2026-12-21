package ru.transitcard.aichat.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelDetailsParsingTest {
    private val client = OpenAiGatewayClient("http://localhost:1", "test")

    @Test
    fun `parses model ids and context windows from top-level and nested fields`() {
        val body = """
            {
              "data": [
                {"id": "gpt-oss-120b-high-reasoning", "context_length": 131072},
                {"id": "claude", "context_window": 200000},
                {"id": "qwen", "meta": {"max_model_len": 65536}},
                {"id": "nested-meta", "metadata": {"context_length": "32768"}},
                {"id": "no-limit"},
                {"id": "bad-limit", "context_length": 0},
                {"id": "embeddinggemma-2", "context_length": 8192},
                {"id": "jina-embeddings-v3"},
                {"id": "rerank-v1"},
                {"context_length": 1000}
              ]
            }
        """.trimIndent()

        val models = client.parseModelDetails(body)

        assertEquals(
            listOf("gpt-oss-120b-high-reasoning", "claude", "qwen", "nested-meta", "no-limit", "bad-limit"),
            models.map { it.id },
        )
        assertEquals(131072, models[0].contextWindow)
        assertEquals(200000, models[1].contextWindow)
        assertEquals(65536, models[2].contextWindow)
        assertEquals(32768, models[3].contextWindow)
        assertNull(models[4].contextWindow)
        assertNull(models[5].contextWindow)
    }

    @Test
    fun `filters out embedding and rerank models`() {
        val body = """
            {
              "data": [
                {"id": "deepseek-v4-pro"},
                {"id": "embeddinggemma-2"},
                {"id": "pplx-embed-v2-large-0.6b"},
                {"id": "qwen3-embedding-0.6b"},
                {"id": "jina-embeddings-v3"},
                {"id": "bge-reranker-v2"}
              ]
            }
        """.trimIndent()

        val models = client.parseModelDetails(body)

        assertEquals(listOf("deepseek-v4-pro"), models.map { it.id })
    }

    @Test
    fun `returns empty list for malformed body`() {
        assertEquals(emptyList<GatewayModel>(), client.parseModelDetails("not json"))
        assertEquals(emptyList<GatewayModel>(), client.parseModelDetails("""{"object":"list"}"""))
    }
}
