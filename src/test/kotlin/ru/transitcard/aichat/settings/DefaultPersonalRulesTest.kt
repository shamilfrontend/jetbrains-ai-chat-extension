package ru.transitcard.aichat.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.transitcard.aichat.agent.ProjectRules

class DefaultPersonalRulesTest {
    @Test
    fun `default state contains both rules`() {
        val rules = SettingsState.State().personalRules
        assertTrue(DefaultPersonalRules.JIRA_CONFIRMATION_TITLE in rules)
        assertTrue(DefaultPersonalRules.NO_SENDING_TITLE in rules)
        assertTrue("явного «да»" in rules)
        assertTrue("Никогда и ничего не отправлять" in rules)
        assertFalse("alwaysApply" in rules)
    }

    @Test
    fun `empty rules without seed flag are filled once`() {
        val settings = SettingsState()
        settings.loadState(SettingsState.State(personalRules = "", defaultPersonalRulesSeeded = false))
        assertEquals(DefaultPersonalRules.DEFAULT_PERSONAL_RULES, settings.state.personalRules)
        assertTrue(settings.state.defaultPersonalRulesSeeded)
    }

    @Test
    fun `custom rules without seed flag are kept`() {
        val settings = SettingsState()
        settings.loadState(SettingsState.State(personalRules = "мои правила", defaultPersonalRulesSeeded = false))
        assertEquals("мои правила", settings.state.personalRules)
        assertTrue(settings.state.defaultPersonalRulesSeeded)
    }

    @Test
    fun `cleared rules after seeding stay empty`() {
        val settings = SettingsState()
        settings.loadState(SettingsState.State(personalRules = "", defaultPersonalRulesSeeded = true))
        assertEquals("", settings.state.personalRules)
    }

    @Test
    fun `guidelines block contains both default rules`() {
        val block = ProjectRules.collectBlock(null, "", DefaultPersonalRules.DEFAULT_PERSONAL_RULES)
        assertTrue(DefaultPersonalRules.JIRA_CONFIRMATION_TITLE in block)
        assertTrue(DefaultPersonalRules.NO_SENDING_TITLE in block)
    }
}
