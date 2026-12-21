package ru.transitcard.ai.settings

import kotlinx.coroutines.runBlocking
import ru.transitcard.ai.llm.GatewayModel

object ConnectionTester {
    fun test(providerId: String, config: ProviderConfig, apiKey: String): Result<List<GatewayModel>> = runBlocking {
        runCatching {
            ProviderRuntime.readinessProblem(providerId, config, apiKey)?.let { problem ->
                throw IllegalArgumentException(problem)
            }
            val connection = ProviderRuntime.connection(providerId, config, apiKey)
                ?: throw IllegalArgumentException("Не задан Base URL провайдера.")
            val client = connection.createClient(feature = "Settings")
            try {
                client.listModelDetails()
            } finally {
                client.close()
            }
        }
    }
}
