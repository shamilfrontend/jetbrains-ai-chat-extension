package ru.transitcard.ai.settings

import com.intellij.util.messages.Topic

fun interface TransitCardSettingsListener {
    fun settingsChanged()

    fun mcpRefreshRequested() {}

    companion object {
        @Topic.AppLevel
        val TOPIC: Topic<TransitCardSettingsListener> =
            Topic.create("TransitCard AI settings changed", TransitCardSettingsListener::class.java)
    }
}
