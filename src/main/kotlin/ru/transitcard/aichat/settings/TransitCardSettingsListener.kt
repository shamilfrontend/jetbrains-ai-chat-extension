package ru.transitcard.aichat.settings

import com.intellij.util.messages.Topic

fun interface TransitCardSettingsListener {
    fun settingsChanged()

    fun mcpRefreshRequested() {}

    companion object {
        @Topic.AppLevel
        val TOPIC: Topic<TransitCardSettingsListener> =
            Topic.create("AI Chat settings changed", TransitCardSettingsListener::class.java)
    }
}
