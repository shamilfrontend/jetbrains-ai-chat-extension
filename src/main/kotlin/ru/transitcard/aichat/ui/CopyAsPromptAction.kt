package ru.transitcard.aichat.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import ru.transitcard.aichat.agent.DocumentSync
import ru.transitcard.aichat.agent.SecretPaths
import java.awt.datatransfer.StringSelection
import java.io.File

/**
 * Копирует содержимое выбранных файлов или папок в буфер как prompt для чата.
 * По мотивам действия Sapphire «Copy Prompt» из Explorer.
 */
class CopyAsPromptAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY) ?: return
        if (files.isEmpty()) return
        val prompt = buildPrompt(project, files)
        if (prompt.isBlank()) {
            notify("Нечего копировать: выбранные файлы пусты, бинарные или секретные.")
            return
        }
        CopyPasteManager.getInstance().setContents(StringSelection(prompt))
        notify("Скопировано как prompt: ${prompt.length} символов.")
    }

    override fun update(e: AnActionEvent) {
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
        e.presentation.isEnabledAndVisible = !files.isNullOrEmpty()
        e.presentation.text = "Copy as Prompt"
        e.presentation.description = "Скопировать содержимое файлов или папки как prompt для AI Chat"
    }

    private fun notify(text: String) {
        runCatching {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            Notifications.Bus.notify(group.createNotification("AI Chat", text, NotificationType.INFORMATION))
        }
    }

    companion object {
        const val NOTIFICATION_GROUP = "AI Chat"
        const val MAX_TOTAL_CHARS = 200_000
        const val MAX_FILE_CHARS = 40_000
        const val MAX_FILE_BYTES = 1_000_000L
        private const val MAX_FILES_PER_DIR = 300

        private val skipDirNames = setOf(
            ".git", "node_modules", "build", "out", "dist", ".idea", ".gradle", ".kotlin",
            ".next", "coverage", "vendor", ".svelte-kit", "target",
        )

        private val binaryExtensions = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "pdf", "zip", "jar", "class",
            "so", "dylib", "dll", "exe", "mp3", "mp4", "webm", "mov", "woff", "woff2", "ttf",
            "lock", "sqlite", "db", "bin", "otf", "eot",
        )

        fun buildPrompt(project: Project, files: Array<VirtualFile>): String {
            DocumentSync.saveAll()
            val base = project.basePath
            val sections = mutableListOf<String>()
            var used = 0
            val collected = mutableListOf<Pair<String, String>>()

            fun addPath(file: File) {
                if (used >= MAX_TOTAL_CHARS || !file.isFile) return
                val relative = relativePath(base, file)
                if (SecretPaths.isSecretPath(relative) || SecretPaths.referencesHomeSecret(relative)) return
                val extension = file.extension.lowercase()
                if (extension in binaryExtensions) return
                if (file.length() > MAX_FILE_BYTES) return
                val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return
                if (text.contains('\u0000')) return
                val clipped = if (text.length > MAX_FILE_CHARS) {
                    text.take(MAX_FILE_CHARS) + "\n…(обрезано)"
                } else {
                    text
                }
                val remaining = MAX_TOTAL_CHARS - used
                if (remaining <= 0) return
                val finalText = if (clipped.length > remaining) clipped.take(remaining) + "\n…(обрезано)" else clipped
                collected.add(relative to finalText)
                used += finalText.length
            }

            files.forEach { root ->
                val rootFile = File(root.path)
                if (rootFile.isDirectory) {
                    rootFile.walkTopDown()
                        .onEnter { dir -> dir == rootFile || dir.name !in skipDirNames }
                        .filter { it.isFile }
                        .take(MAX_FILES_PER_DIR)
                        .forEach { addPath(it) }
                } else {
                    addPath(rootFile)
                }
            }

            for ((path, content) in collected) {
                val language = languageFor(path)
                sections.add("## $path\n```$language\n$content\n```")
            }
            if (used >= MAX_TOTAL_CHARS) {
                sections.add("(Содержимое обрезано по лимиту $MAX_TOTAL_CHARS символов.)")
            }
            return sections.joinToString("\n\n")
        }

        private fun relativePath(basePath: String?, file: File): String {
            val base = basePath ?: return file.name
            return runCatching {
                File(base).canonicalFile.toPath().relativize(file.canonicalFile.toPath())
                    .toString().replace('\\', '/')
            }.getOrDefault(file.name)
        }

        private fun languageFor(path: String): String {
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
                else -> ""
            }
        }
    }
}
