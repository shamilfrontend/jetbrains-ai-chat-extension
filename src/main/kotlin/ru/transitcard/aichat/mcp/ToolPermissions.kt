package ru.transitcard.aichat.mcp

/**
 * Категории изменяющих действий, которые пользователь может разрешить
 * выполнять без подтверждения в настройках плагина.
 */
enum class ToolPermissionCategory(
    val label: String,
    val description: String,
) {
    EDIT_FILES(
        "Изменять файлы",
        "Создание и редактирование файлов: apply_patch, create_new_file, replace_text_in_file и др.",
    ),
    DELETE_FILES(
        "Удалять файлы",
        "Удаление файлов и каталогов: delete_file, delete_directory и др.",
    ),
    TERMINAL_COMMANDS(
        "Выполнять команды в терминале",
        "execute_terminal_command",
    ),
    RUN_CONFIGURATIONS(
        "Запускать конфигурации",
        "execute_run_configuration",
    ),
    REFACTORINGS(
        "Рефакторинги и форматирование",
        "rename_refactoring, reformat_file и другие рефакторинги",
    ),
    GIT_WRITE(
        "Изменять git-состояние",
        "Git-операции кроме чтения (commit, push, checkout, reset и др.): внешние git MCP-серверы и инструменты с префиксом git_",
    ),
    EXECUTE_TOOL(
        "Универсальный вызов IDE-инструмента",
        "execute_tool",
    ),
    EXTERNAL_MCP(
        "Внешние MCP-инструменты",
        "Изменяющие инструменты внешних MCP-серверов (кроме readOnlyHint и читающих инструментов вроде get/list/search)",
    ),
    OTHER_IDE_TOOLS(
        "Прочие изменяющие IDE-инструменты",
        "Любые инструменты JetBrains IDE, не входящие в read-only список и другие категории",
    ),
}
