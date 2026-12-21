package ru.transitcard.aichat.agent

import kotlinx.serialization.Serializable

@Serializable
data class ReviewComment(
    val path: String,
    val line: Int? = null,
    val text: String,
)

/**
 * Структурированные замечания из блока ```review``` ответа модели.
 * По каждой строке: path:line: текст (номер строки опционален).
 */
object ReviewComments {
    private const val MAX_TEXT_CHARS = 1_200
    private const val MAX_COMMENTS = 100
    private const val FENCE = "```"
    private val blockPattern = Regex("""```review[ \t]*\r?\n([\s\S]*?)```""", RegexOption.IGNORE_CASE)
    private val linePattern = Regex("""^(.+?):(\d+):\s*(.+)$""")
    private val noLinePattern = Regex("""^([^\s:]+(?::[\\/][^\s:]+)*):\s*(.+)$""")

    /** Все блоки review из текста ассистента; пустые и дубликаты отбрасываются. */
    fun parse(assistantText: String): List<ReviewComment> {
        val result = mutableListOf<ReviewComment>()
        val seen = HashSet<String>()
        blockPattern.findAll(assistantText).forEach { match ->
            val body = match.groupValues[1]
            body.lineSequence().forEach { rawLine ->
                if (result.size >= MAX_COMMENTS) return@forEach
                parseLine(rawLine)?.let { comment ->
                    val key = "${comment.path.lowercase()}:${comment.line ?: 0}:${comment.text.lowercase()}"
                    if (seen.add(key)) result.add(comment)
                }
            }
        }
        return result
    }

    fun parseLine(rawLine: String): ReviewComment? {
        val line = rawLine.trim().trimStart('-', '*').trim()
        if (line.isEmpty()) return null
        if (line.startsWith(FENCE) || line.startsWith("```")) return null
        val withNumber = linePattern.matchEntire(line)
        if (withNumber != null) {
            val path = normalizePath(withNumber.groupValues[1])
            val lineNumber = withNumber.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
            val text = withNumber.groupValues[3].trim().take(MAX_TEXT_CHARS)
            if (path.isNotEmpty() && text.isNotEmpty()) {
                return ReviewComment(path = path, line = lineNumber, text = text)
            }
        }
        val withoutNumber = noLinePattern.matchEntire(line)
        if (withoutNumber != null) {
            val path = normalizePath(withoutNumber.groupValues[1])
            val text = withoutNumber.groupValues[2].trim().take(MAX_TEXT_CHARS)
            if (path.isNotEmpty() && text.isNotEmpty() && looksLikePath(path)) {
                return ReviewComment(path = path, line = null, text = text)
            }
        }
        return null
    }

    private fun normalizePath(raw: String): String {
        var value = raw.trim().trim('`', '"', '\'').replace('\\', '/')
        value = value.removePrefix("./")
        return value.trimStart('/')
    }

    private fun looksLikePath(path: String): Boolean =
        path.contains('/') || Regex("""\.[A-Za-z0-9]{1,12}$""").containsMatchIn(path)

    /**
     * Разделить замечания на применимые (путь внутри проекта и не секретный) и отклонённые.
     * Если проект не открыт — все замечания считаются применимыми, кроме секретных путей.
     */
    fun filterApplicable(
        comments: List<ReviewComment>,
        projectBasePath: String?,
    ): Pair<List<ReviewComment>, List<ReviewComment>> {
        val applicable = mutableListOf<ReviewComment>()
        val rejected = mutableListOf<ReviewComment>()
        for (comment in comments) {
            val path = comment.path
            val outside = !projectBasePath.isNullOrBlank() &&
                WorkspacePathGuard.isOutsideWorkspace(path, "path", projectBasePath)
            val secret = SecretPaths.isSecretPath(path) || SecretPaths.referencesHomeSecret(path)
            if (outside || secret) {
                rejected.add(comment)
            } else {
                applicable.add(comment)
            }
        }
        return applicable to rejected
    }

    fun renderLine(comment: ReviewComment): String {
        val location = if (comment.line != null) "${comment.path}:${comment.line}" else comment.path
        return "$location: ${comment.text}"
    }

    fun buildApplyPrompt(
        selected: List<ReviewComment>,
        rejected: List<ReviewComment> = emptyList(),
    ): String = buildString {
        appendLine("Исправь замечания code review из списка ниже.")
        appendLine("Работай в режиме Agent: сначала прочитай актуальный код вокруг указанных строк, затем внеси минимальные правки через apply_patch.")
        appendLine("Не меняй ничего, кроме необходимого для этих замечаний. Не переписывай файлы целиком без нужды.")
        appendLine("Если замечание устарело или неверно — пропусти его и объясни почему, не выдумывай правку.")
        appendLine("После правок проверь изменённые файлы через get_file_problems (если доступно).")
        appendLine("В конце дай краткий итог по каждому замечанию: исправлено / пропущено и почему. Отвечай по-русски.")
        if (rejected.isNotEmpty()) {
            appendLine()
            appendLine("Отклонены до запуска (путь вне проекта или секретный) и не должны правиться:")
            rejected.forEach { appendLine("- ${renderLine(it)}") }
        }
        appendLine()
        appendLine("Замечания (${selected.size}):")
        selected.forEachIndexed { index, comment ->
            appendLine("${index + 1}. ${renderLine(comment)}")
        }
    }
}
