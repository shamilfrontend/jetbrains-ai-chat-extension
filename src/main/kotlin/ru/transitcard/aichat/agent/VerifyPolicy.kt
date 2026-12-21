package ru.transitcard.aichat.agent

import ru.transitcard.aichat.mcp.ApprovalPolicy
import ru.transitcard.aichat.mcp.McpTool
import ru.transitcard.aichat.mcp.ToolPermissionCategory

data class VerifyRoundState(
    val sawVerification: Boolean = false,
    val fixRounds: Int = 0,
)

/**
 * Ритуал verify-until-green по мотивам Sapphire verifyUntilGreen.ts:
 * после уже сделанной проверки агент может сделать ограниченное число правок.
 * Следующая правка после лимита не выполняется — модель подводит итог.
 */
object VerifyPolicy {
    const val DEFAULT_MAX_FIX_ROUNDS = 5

    private val verificationToolNames = setOf(
        "get_file_problems",
        "lint_files",
        "build_project",
        "execute_terminal_command",
        "execute_run_configuration",
        "run_command",
    )

    private val slashVerifyRegex = Regex("""(?:^|[\s(\[{])/verify\b""", RegexOption.IGNORE_CASE)

    fun isVerificationTool(tool: McpTool): Boolean = tool.name.lowercase() in verificationToolNames

    fun isFixTool(tool: McpTool): Boolean {
        val category = ApprovalPolicy.category(tool) ?: return false
        return category == ToolPermissionCategory.EDIT_FILES ||
            category == ToolPermissionCategory.REFACTORINGS
    }

    /** Правка после проверки увеличивает счётчик. Первые правки до проверки не считаются. */
    fun advance(state: VerifyRoundState, tools: List<McpTool>): VerifyRoundState {
        val hasVerification = tools.any(::isVerificationTool)
        val hasFix = tools.any(::isFixTool)
        return VerifyRoundState(
            sawVerification = state.sawVerification || hasVerification,
            fixRounds = if (hasFix && state.sawVerification) state.fixRounds + 1 else state.fixRounds,
        )
    }

    /** Следующая правка вышла бы за лимит. Проверки после лимита ещё можно вызывать. */
    fun wouldExceed(state: VerifyRoundState, tool: McpTool, maxRounds: Int = DEFAULT_MAX_FIX_ROUNDS): Boolean {
        if (!state.sawVerification) return false
        if (!isFixTool(tool)) return false
        return state.fixRounds + 1 > maxRounds.coerceAtLeast(0)
    }

    fun userRequestedVerify(userText: String): Boolean = slashVerifyRegex.containsMatchIn(userText)

    fun prompt(maxRounds: Int = DEFAULT_MAX_FIX_ROUNDS): String =
        """VERIFY-UNTIL-GREEN ritual (active for this turn):
After you edit code, do not end the turn until checks are green or you hit the round limit.
1. Call get_file_problems (or lint_files for one known file) on the files you changed.
2. When the changed files are part of a compilable project, run build_project to catch type and compile errors the IDE build reports.
3. If the project has an obvious test/typecheck/lint command the user already uses, run it with execute_terminal_command (or execute_run_configuration for an existing run configuration) when that is the fastest way to prove the change.
4. Fix every error you introduced. Prefer the smallest correct fix.
5. Re-run diagnostics, build_project and the same test command if you used one.
6. Repeat until clean. After ${maxRounds.coerceAtLeast(0)} fix rounds the IDE rejects the next edit — then stop, summarize remaining failures, and ask the user.
Do not claim success while diagnostics or the chosen test command still fail. Do not loop forever."""

    fun limitMessage(maxRounds: Int = DEFAULT_MAX_FIX_ROUNDS): String =
        "Правка не выполнена: лимит «довести до зелёного» — ${maxRounds.coerceAtLeast(0)} правок после проверки. " +
            "Кратко перечисли оставшиеся ошибки и что сделать дальше."

    fun limitNudge(maxRounds: Int = DEFAULT_MAX_FIX_ROUNDS): String =
        "Лимит VERIFY-UNTIL-GREEN исчерпан (${maxRounds.coerceAtLeast(0)} циклов правок после проверки). " +
            "Не вызывай инструменты. Кратко перечисли оставшиеся ошибки и что сделать дальше."
}
