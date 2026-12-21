package ru.transitcard.aichat.agent

/**
 * Мягкие подсказки цикла агента (без возврата repeat guard).
 * Повторяющиеся батчи инструментов не останавливают прогон: это осознанное решение.
 */
object AgentLoopPolicy {
    const val MAX_CONSECUTIVE_LENGTH_CONTINUES = 3

    /** Краткий итог после инструментов, без новых вызовов. */
    const val WRAP_UP_NUDGE =
        "Предыдущие действия инструментов завершены. Дай пользователю короткий итог: что изменилось, " +
            "как проверить, если нужно, и опциональные следующие шаги. Не вызывай инструменты, если задача завершена."

    /** В Plan mode текстового плана недостаточно: нужен create_plan. */
    const val DRAFT_PLAN_NUDGE =
        "Предыдущий ход описал план текстом, но не вызвал create_plan. Сейчас вызови create_plan с name, " +
            "overview, plan (Markdown) и todos. Не заканчивай ответ одним текстом — без create_plan карточка плана не появится."

    /** Обрыв ответа по лимиту длины в середине хода с открытым планом или обрезанным tool call. */
    const val LENGTH_CONTINUE_NUDGE =
        "Предыдущий ответ оборвался из-за лимита длины (finish_reason=length). Продолжи с того же места: " +
            "вызови подходящий инструмент (apply_patch, create_new_file, execute_terminal_command и т.п.), " +
            "чтобы дописать работу. Не повторяй уже написанное в чате."

    private val explicitChoicePattern =
        Regex("""скажи|выбери|уточни|если продолжа""", RegexOption.IGNORE_CASE)
    private val bareQuestionPattern = Regex("""[?？]""")
    private val optionLinePattern = Regex("""^\s*(?:[-*]|\d+[.)])\s+\S+""", RegexOption.MULTILINE)
    private val optionChoiceHintPattern = Regex("""вариант|выбер|choose|which option""", RegexOption.IGNORE_CASE)
    private const val SHORT_VISIBLE_QUESTION_MAX_CHARS = 400

    /**
     * true, если текст ждёт выбора пользователя.
     * Явные формулировки учитываются всегда. «?» — только при allowBareQuestion и коротком ответе,
     * чтобы риторический вопрос в длинном рассуждении не останавливал продолжение.
     */
    fun asksUserToChoose(text: String, allowBareQuestion: Boolean = true): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (explicitChoicePattern.containsMatchIn(trimmed)) return true
        val options = optionLinePattern.findAll(trimmed).count()
        if (options >= 2 && optionChoiceHintPattern.containsMatchIn(trimmed)) return true
        if (allowBareQuestion &&
            trimmed.length <= SHORT_VISIBLE_QUESTION_MAX_CHARS &&
            bareQuestionPattern.containsMatchIn(trimmed)
        ) {
            return true
        }
        return false
    }
}
