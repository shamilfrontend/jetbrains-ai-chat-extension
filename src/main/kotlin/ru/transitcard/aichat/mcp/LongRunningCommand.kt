package ru.transitcard.aichat.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Эвристика для команд, которые не завершаются сами (дев-сервер, watch и т.п.).
 * Для них `execute_terminal_command` нельзя запускать с длинным таймаутом:
 * инструмент IDE возвращает накопленный вывод только по истечении таймаута,
 * поэтому агент узнает адрес/порт с большой задержкой.
 *
 * В WebStorm 262 (2026.2) параметр `timeout` этого инструмента игнорируется:
 * IDE всегда ждёт около 60 секунд. Поэтому для таких команд агент не ждёт
 * результат синхронно, а возвращает управление через [EARLY_RETURN_GRACE_MS].
 */
object LongRunningCommand {
    /** Короткий таймаут для долгоживущих команд: успевает показать старт сервера и его URL. */
    const val LONG_RUNNING_TIMEOUT_MS = 10_000L

    /** Сколько агент ждёт результат, прежде чем вернуть управление и отпустить dev-сервер в фон. */
    const val EARLY_RETURN_GRACE_MS = 12_000L

    fun commandOf(arguments: JsonObject): String =
        (arguments["command"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private val patterns = listOf(
        // npm run dev / pnpm dev / yarn start / bun run serve / watch / preview
        Regex("""\b(?:npm|pnpm|yarn|bun)\s+(?:run\s+)?(?:dev|start|serve|watch|preview)(?=$|[\s;&|)])"""),
        // vite (но не vite build) как вызываемая команда, а не пакет в `npm install vite`
        Regex("""(?:^|[;&|(]\s*|\bnpx\s+|\bexec\s+)vite\b(?!\s+build\b)"""),
        Regex("""\b(?:next|nuxt|astro|remix|react-scripts)\s+dev(?=$|[\s;&|)])"""),
        Regex("""\b(?:ng\s+serve|react-scripts\s+start|webpack-dev-server|webpack\s+serve)(?=$|[\s;&|)])"""),
        Regex("""\b(?:nodemon|watchexec|dotnet\s+watch|cargo\s+watch)\b"""),
        Regex("""\b(?:tsc|jest|vitest|mocha|rollup|esbuild|webpack)\b[^\n]*--watch\b"""),
        Regex("""\bphp\s+artisan\s+serve\b"""),
        Regex("""\b(?:flask\s+run|uvicorn|gunicorn|hypercorn)\b"""),
        Regex("""\bpython3?\s+-m\s+http\.server\b"""),
        Regex("""\bdocker(?:-compose|\s+compose)\s+up\b"""),
        Regex("""(?:^|\s)--watch(?:all)?\b"""),
    )

    fun isLikelyLongRunning(command: String): Boolean {
        val normalized = command.trim().lowercase()
        if (normalized.isEmpty()) return false
        return patterns.any { it.containsMatchIn(normalized) }
    }
}
