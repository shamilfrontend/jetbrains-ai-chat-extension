package ru.transitcard.aichat.settings

object AtlassianTokenStore {
    fun getJiraToken(): String =
        SecretStore.load().jiraToken

    fun setJiraToken(value: String) {
        SecretStore.update(SecretStore.load().copy(jiraToken = value.trim()))
    }

    fun getConfluenceToken(): String =
        SecretStore.load().confluenceToken

    fun setConfluenceToken(value: String) {
        SecretStore.update(SecretStore.load().copy(confluenceToken = value.trim()))
    }
}
