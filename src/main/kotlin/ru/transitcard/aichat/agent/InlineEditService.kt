package ru.transitcard.aichat.agent

import ru.transitcard.aichat.llm.ChatCompletionRequest
import ru.transitcard.aichat.llm.ChatStreamListener
import ru.transitcard.aichat.llm.GatewayMessage
import ru.transitcard.aichat.llm.ModelCapabilities
import ru.transitcard.aichat.llm.OpenAiGatewayClient
import ru.transitcard.aichat.llm.StreamOptions

/** Запрос на изменение фрагмента кода через «Edit with AI». */
data class InlineEditRequest(
    val filePath: String,
    val language: String,
    val selection: String,
    val documentText: String,
    val hasSelection: Boolean,
    val caretOffset: Int,
    val instruction: String,
)

data class ReplacementRange(val start: Int, val end: Int)

/**
 * Логика inline-редактирования: промпты, выбор модели, очистка ответа и правка текста.
 * Вынесена из UI-действия, чтобы её можно было покрыть тестами без IntelliJ-платформы.
 */
object InlineEditService {
    const val AUTO_MODEL = "auto"
    const val MAX_FILE_CONTEXT_CHARS = 12_000

    private val fullFenceRegex = Regex("""^```[^\r\n]*\r?\n([\s\S]*?)\r?\n```$""")
    private val fencedBlockRegex = Regex("""```[^\r\n]*\r?\n([\s\S]*?)\r?\n?```""")

    fun buildSystemPrompt(): String =
        "You are an inline code editor inside a JetBrains IDE. " +
            "Apply the user's instruction to the provided code and return ONLY the resulting code " +
            "without explanations, comments about your work, or Markdown code fences."

    fun buildUserPrompt(request: InlineEditRequest): String = buildString {
        append("File: ").append(request.filePath).append('\n')
        if (request.language.isNotBlank()) {
            append("Language: ").append(request.language).append('\n')
        }
        append("Instruction: ").append(request.instruction.trim()).append("\n\n")
        val fenceLang = request.language.lowercase().takeIf { it.isNotBlank() } ?: ""
        if (request.hasSelection) {
            append("Replace the selected fragment with the result. ")
            append("Return only the replacement for the selected fragment.\n\n")
            append("Selected fragment:\n```").append(fenceLang).append('\n')
            append(request.selection).append("\n```\n\n")
            val context = clipDocument(request.documentText, request.caretOffset)
            if (context.isNotBlank()) {
                append("File context (do not return it, use it only for consistency):\n```")
                append(fenceLang).append('\n').append(context).append("\n```\n")
            }
        } else {
            append("Generate a fragment to insert at the cursor position. ")
            append("Return only the code to insert.\n\n")
            val marker = "⟦CURSOR⟧"
            append("Current file (cursor position is marked with ").append(marker).append("):\n```")
            append(fenceLang).append('\n')
            append(clipDocumentWithCaret(request.documentText, request.caretOffset, marker))
            append("\n```\n")
        }
    }

    /** Убирает обёртку Markdown-кода, если модель вернула ответ в fences. */
    fun cleanResponse(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val full = fullFenceRegex.matchEntire(trimmed)
        if (full != null) return full.groupValues[1].trim('\n')
        val blocks = fencedBlockRegex.findAll(trimmed).toList()
        if (blocks.size == 1) {
            val block = blocks.single()
            val outside = trimmed.removeRange(block.range).trim()
            if (outside.isEmpty() || !outside.contains('\n')) {
                return block.groupValues[1].trim('\n')
            }
        }
        return trimmed
    }

    /**
     * Выбирает модель для inline-правки: defaultModel, если он включён и является чат-моделью,
     * иначе первую доступную чат-модель. Auto и embedding/rerank-модели не используются.
     */
    fun pickModel(models: List<String>, disabled: Set<String>, defaultModel: String): String? {
        val candidates = models
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .filter { it != AUTO_MODEL && it !in disabled && ModelCapabilities.isChatModel(it) }
        if (candidates.isEmpty()) return null
        val preferred = defaultModel.trim()
        return if (preferred.isNotEmpty() && preferred != AUTO_MODEL && preferred in candidates) {
            preferred
        } else {
            candidates.first()
        }
    }

    fun targetRange(
        hasSelection: Boolean,
        selectionStart: Int,
        selectionEnd: Int,
        caretOffset: Int,
        documentLength: Int,
    ): ReplacementRange {
        val max = documentLength.coerceAtLeast(0)
        if (!hasSelection) {
            val caret = caretOffset.coerceIn(0, max)
            return ReplacementRange(caret, caret)
        }
        val start = minOf(selectionStart, selectionEnd).coerceIn(0, max)
        val end = maxOf(selectionStart, selectionEnd).coerceIn(0, max)
        return ReplacementRange(start, end)
    }

    fun applyReplacement(documentText: String, range: ReplacementRange, replacement: String): String {
        require(range.start in 0..range.end && range.end <= documentText.length) {
            "Диапазон замены выходит за пределы документа"
        }
        return documentText.substring(0, range.start) + replacement + documentText.substring(range.end)
    }

    fun languageFor(path: String): String {
        val extension = path.substringAfterLast('.', "").lowercase()
        return when (extension) {
            "kt", "kts" -> "kotlin"
            "ts", "tsx" -> "typescript"
            "js", "jsx", "mjs", "cjs" -> "javascript"
            "vue" -> "vue"
            "py" -> "python"
            "json" -> "json"
            "xml", "html", "htm" -> "xml"
            "yml", "yaml" -> "yaml"
            "md", "markdown" -> "markdown"
            "sh", "bash", "zsh" -> "bash"
            "css", "scss", "sass", "less" -> "css"
            "sql" -> "sql"
            "java" -> "java"
            "go" -> "go"
            "rs" -> "rust"
            "rb" -> "ruby"
            "php" -> "php"
            else -> ""
        }
    }

    /** Запрос к шлюзу с выбором включённой чат-модели и очисткой ответа. */
    suspend fun generate(
        client: OpenAiGatewayClient,
        request: InlineEditRequest,
        disabledModels: Set<String>,
        defaultModel: String,
        maxTokens: Int?,
    ): String {
        val details = client.listModelDetails()
        val model = pickModel(details.map { it.id }, disabledModels, defaultModel)
            ?: throw IllegalStateException("Нет доступной включённой чат-модели для Edit with AI")
        val content = StringBuilder()
        val listener = object : ChatStreamListener {
            override fun onContentDelta(text: String) {
                content.append(text)
            }
        }
        val completion = ChatCompletionRequest(
            model = model,
            messages = listOf(
                GatewayMessage("system", buildSystemPrompt()),
                GatewayMessage("user", buildUserPrompt(request)),
            ),
            stream = true,
            streamOptions = StreamOptions(includeUsage = true),
            maxTokens = maxTokens,
            reasoningEffort = null,
        )
        client.streamChat(completion, listener)
        return cleanResponse(content.toString())
    }

    private fun clipWindowStart(documentLength: Int, caretOffset: Int): Int {
        if (documentLength <= MAX_FILE_CONTEXT_CHARS) return 0
        val half = MAX_FILE_CONTEXT_CHARS / 2
        return (caretOffset.coerceIn(0, documentLength) - half)
            .coerceIn(0, (documentLength - MAX_FILE_CONTEXT_CHARS).coerceAtLeast(0))
    }

    private fun clipDocument(documentText: String, caretOffset: Int): String {
        if (documentText.length <= MAX_FILE_CONTEXT_CHARS) return documentText
        val start = clipWindowStart(documentText.length, caretOffset)
        val end = (start + MAX_FILE_CONTEXT_CHARS).coerceAtMost(documentText.length)
        val prefix = if (start > 0) "…\n" else ""
        val suffix = if (end < documentText.length) "\n…" else ""
        return prefix + documentText.substring(start, end) + suffix
    }

    private fun clipDocumentWithCaret(documentText: String, caretOffset: Int, marker: String): String {
        if (documentText.length <= MAX_FILE_CONTEXT_CHARS) {
            val caret = caretOffset.coerceIn(0, documentText.length)
            return documentText.substring(0, caret) + marker + documentText.substring(caret)
        }
        val start = clipWindowStart(documentText.length, caretOffset)
        val end = (start + MAX_FILE_CONTEXT_CHARS).coerceAtMost(documentText.length)
        val prefix = if (start > 0) "…\n" else ""
        val suffix = if (end < documentText.length) "\n…" else ""
        val window = documentText.substring(start, end)
        val caret = caretOffset.coerceIn(start, end) - start
        return prefix + window.substring(0, caret) + marker + window.substring(caret) + suffix
    }
}
