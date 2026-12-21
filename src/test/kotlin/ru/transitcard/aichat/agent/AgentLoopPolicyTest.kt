package ru.transitcard.aichat.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopPolicyTest {
    @Test
    fun `detects question and explicit user choice requests`() {
        assertTrue(AgentLoopPolicy.asksUserToChoose("Какой вариант выбрать: A или B?"))
        assertTrue(AgentLoopPolicy.asksUserToChoose("Выбери один из вариантов, если продолжаем"))
        assertTrue(AgentLoopPolicy.asksUserToChoose("Сделать так?"))
        assertFalse(AgentLoopPolicy.asksUserToChoose("Готово, изменения внесены."))
        assertFalse(AgentLoopPolicy.asksUserToChoose(""))
    }

    @Test
    fun `long text with question mark is not treated as asking to choose`() {
        val long = "Подробный разбор. ".repeat(40) + "Остались ли вопросы?"
        assertFalse(AgentLoopPolicy.asksUserToChoose(long))
        assertTrue(AgentLoopPolicy.asksUserToChoose(long, allowBareQuestion = false) == false)
    }

    @Test
    fun `explicit phrasing works even when bare question disabled`() {
        assertTrue(AgentLoopPolicy.asksUserToChoose("скажи, если продолжаем", allowBareQuestion = false))
    }

    @Test
    fun `nudges are non empty and use real tool names`() {
        assertTrue(AgentLoopPolicy.WRAP_UP_NUDGE.isNotBlank())
        assertTrue(AgentLoopPolicy.DRAFT_PLAN_NUDGE.contains("create_plan"))
        assertTrue(AgentLoopPolicy.LENGTH_CONTINUE_NUDGE.contains("apply_patch"))
        assertTrue(AgentLoopPolicy.MAX_CONSECUTIVE_LENGTH_CONTINUES == 3)
    }
}
