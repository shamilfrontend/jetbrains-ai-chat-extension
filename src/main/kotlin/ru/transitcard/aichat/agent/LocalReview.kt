package ru.transitcard.aichat.agent

data class ReviewPacket(
    val kind: String,
    val branch: String,
    val base: String?,
    val stat: String,
    val diff: String,
    val truncated: Boolean,
)

/**
 * Локальный review diff без правок файлов (по мотивам Sapphire localReview.ts).
 */
object LocalReview {
    const val MAX_DIFF_CHARS = 60_000

    fun clip(text: String, maxChars: Int = MAX_DIFF_CHARS): Pair<String, Boolean> {
        if (text.length <= maxChars) return text to false
        return (text.take(maxChars) + "\n…[truncated]") to true
    }

    fun buildPrompt(packet: ReviewPacket): String {
        val scope = if (packet.kind == "working-tree") {
            "незакоммиченные изменения (staged + unstaged относительно HEAD)"
        } else {
            "коммиты ветки, которых нет в ${packet.base ?: "base"} (локальный аналог PR-diff до push)"
        }
        val truncation = if (packet.truncated) {
            "\nDiff обрезан по размеру. Разбери видимую часть и явно напиши, чего не хватило."
        } else {
            ""
        }
        return """Проверь локальные изменения git. Не правь файлы и не вызывай инструменты: это review, не реализация.
Область: $scope
Ветка: ${packet.branch.ifBlank { "(detached)" }}
База: ${packet.base ?: "(нет)"}

Опирайся на GUIDELINES. Если в каталоге есть подходящий /slug, назови его, но не выдумывай тело скилла.

## stat
${packet.stat.ifBlank { "(пусто)" }}

## diff
${packet.diff.ifBlank { "(пусто)" }}
$truncation

Ответ по-русски, коротко. Затем обязательный блок, по одной строке на замечание, без диапазонов строк:

```review
path/to/file.ts:12: что не так и почему
```

Если замечаний нет, оставь блок пустым и скажи, что diff выглядит безопасным."""
    }
}
