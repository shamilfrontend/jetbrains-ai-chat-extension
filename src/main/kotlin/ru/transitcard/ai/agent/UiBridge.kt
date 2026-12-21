package ru.transitcard.ai.agent

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

interface UiBridge {
    fun post(event: String, payload: JsonElement)
    fun theme(): JsonObject
}
