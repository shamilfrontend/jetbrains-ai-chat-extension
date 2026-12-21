package ru.transitcard.aichat.agent

import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import java.io.File
import java.util.UUID

data class AttachedContext(
    val label: String,
    val path: String,
    val text: String,
    val isSelection: Boolean,
)

class ContextCollector(private val project: Project) {

    fun collectActive(): AttachedContext? = runReadAction {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return@runReadAction null
        val document = editor.document
        val virtualFile = FileDocumentManager.getInstance().getFile(document) ?: return@runReadAction null
        val selectionModel = editor.selectionModel
        val selectedText = if (selectionModel.hasSelection()) {
            selectionModel.selectedText?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val relativePath = relativePath(virtualFile)
        val isSelection = selectedText != null
        val text = (selectedText ?: document.text).take(MAX_ATTACH_CHARS)
        AttachedContext(
            label = if (isSelection) "$relativePath (выделение)" else relativePath,
            path = relativePath,
            text = text,
            isSelection = isSelection,
        )
    }

    /** Читает файл или каталог проекта в attachment. Возвращает null, если путь вне проекта или не существует. */
    fun collectPath(path: String, isDirectory: Boolean = false): ChatAttachment? {
        DocumentSync.saveAll()
        val base = project.basePath ?: return null
        val root = runCatching { File(base).canonicalFile }.getOrNull() ?: return null
        val raw = path.trim()
        if (raw.isEmpty()) return null
        val candidate = if (File(raw).isAbsolute) File(raw) else File(root, raw)
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (!canonical.toPath().startsWith(root.toPath())) return null
        val relative = runCatching {
            root.toPath().relativize(canonical.toPath()).toString().replace('\\', '/')
        }.getOrDefault(canonical.name)
        if (!canonical.exists()) return null
        val dir = isDirectory || canonical.isDirectory
        if (IgnoreRules.isIgnored(base, relative, isDir = dir)) return null
        if (dir) {
            val files = mutableListOf<String>()
            var length = 0
            var visited = 0
            val iterator = canonical.walkTopDown()
                .onEnter { dirFile ->
                    if (dirFile == canonical) return@onEnter true
                    if (isSkipped(dirFile.name)) return@onEnter false
                    val relDir = runCatching {
                        root.toPath().relativize(dirFile.toPath()).toString().replace('\\', '/')
                    }.getOrNull() ?: return@onEnter true
                    if (relDir.isEmpty() || IgnoreRules.isIgnored(base, relDir, isDir = true)) {
                        return@onEnter false
                    }
                    true
                }
                .filter { file ->
                    if (file.isDirectory) return@filter true
                    val relFile = runCatching {
                        root.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                    }.getOrNull() ?: return@filter true
                    !IgnoreRules.isIgnored(base, relFile, isDir = false)
                }
                .iterator()
            while (iterator.hasNext() && length < MAX_DIR_CHARS && visited < MAX_DIR_ENTRIES) {
                val file = iterator.next()
                visited++
                val rel = runCatching {
                    canonical.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                }.getOrNull() ?: continue
                val line = if (file.isDirectory) "$rel/" else rel
                length += line.length + 1
                files.add(line)
            }
            val content = files.joinToString("\n").take(MAX_DIR_CHARS)
            return ChatAttachment(
                id = UUID.randomUUID().toString(),
                kind = "folder",
                label = "$relative/",
                path = relative,
                content = content,
                preview = "Папка · ${files.size} элементов",
            )
        }
        if (canonical.length() > MAX_FILE_CHARS * 4 && looksBinary(canonical)) {
            return ChatAttachment(
                id = UUID.randomUUID().toString(),
                kind = "file",
                label = relative,
                path = relative,
                content = "(бинарный файл, ${canonical.length()} байт)",
                preview = "Бинарный файл",
            )
        }
        val bytes = runCatching { readBytesLimited(canonical, MAX_ATTACH_CHARS * 4L) }.getOrNull()
        if (bytes != null && bytes.any { it == 0.toByte() }) {
            return ChatAttachment(
                id = UUID.randomUUID().toString(),
                kind = "file",
                label = relative,
                path = relative,
                content = "(бинарный файл, ${canonical.length()} байт)",
                preview = "Бинарный файл",
            )
        }
        val text = bytes?.let { String(it, Charsets.UTF_8) }
        val content = (text ?: "(не удалось прочитать файл)").take(MAX_ATTACH_CHARS)
        return ChatAttachment(
            id = UUID.randomUUID().toString(),
            kind = "file",
            label = relative,
            path = relative,
            content = content,
            preview = content.lineSequence().firstOrNull()?.take(120).orEmpty(),
        )
    }

    fun systemInfo(): String {
        val root = project.basePath ?: "(unknown)"
        val os = "${System.getProperty("os.name")} ${System.getProperty("os.arch")}"
        val shell = System.getenv("SHELL")
            ?: System.getenv("ComSpec")
            ?: if (os.lowercase().contains("win")) "powershell" else "sh"
        return buildString {
            append("Project root: ").append(root).append('\n')
            append("OS: ").append(os).append('\n')
            append("Shell: ").append(shell)
            val editorInfo = editorContextSummary()
            if (editorInfo.isNotBlank()) {
                append('\n').append(editorInfo)
            }
        }
    }

    /** Открытые вкладки, активный файл, символ под курсором и ошибки/предупреждения активного файла. */
    fun editorContextSummary(): String = runCatching {
        runReadAction {
            if (project.isDisposed) return@runReadAction ""
            val manager = FileEditorManager.getInstance(project)
            val openFiles = manager.openFiles.map { relativePath(it) }.distinct()
            val editor = manager.selectedTextEditor
            val document = editor?.document
            val virtualFile = document?.let { FileDocumentManager.getInstance().getFile(it) }
            var activeLine: Int? = null
            var symbol: String? = null
            val problems = mutableListOf<String>()
            if (editor != null && document != null && virtualFile != null) {
                val caret = editor.caretModel.offset.coerceIn(0, document.textLength)
                activeLine = document.getLineNumber(caret) + 1
                symbol = symbolAt(document, caret)
                problems.addAll(collectProblems(document))
            }
            buildString {
                if (openFiles.isNotEmpty()) {
                    appendLine("Open files in editor:")
                    openFiles.take(MAX_OPEN_FILES).forEach { appendLine("- $it") }
                    if (openFiles.size > MAX_OPEN_FILES) {
                        appendLine("- ... ещё ${openFiles.size - MAX_OPEN_FILES}")
                    }
                }
                if (virtualFile != null) {
                    append("Active file: ").append(relativePath(virtualFile))
                    if (activeLine != null) append(" (line ").append(activeLine).append(')')
                    append('\n')
                }
                if (!symbol.isNullOrBlank()) {
                    append("Active symbol: ").append(symbol).append('\n')
                }
                if (problems.isNotEmpty()) {
                    appendLine("Problems in active file (IDE diagnostics):")
                    problems.take(MAX_PROBLEMS).forEach { appendLine("- $it") }
                    if (problems.size > MAX_PROBLEMS) {
                        appendLine("- ... ещё ${problems.size - MAX_PROBLEMS}")
                    }
                }
            }.trim()
        }
    }.getOrDefault("")

    private fun symbolAt(document: Document, caret: Int): String? = runCatching {
        val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(document) ?: return@runCatching null
        var element = psiFile.findElementAt(caret.coerceIn(0, document.textLength.coerceAtLeast(0)) - if (caret > 0) 1 else 0)
        while (element != null && element !is PsiFile) {
            val named = element as? PsiNamedElement
            val name = named?.name
            if (!name.isNullOrBlank()) return@runCatching name
            element = element.parent
        }
        null
    }.getOrNull()

    private fun collectProblems(document: Document): List<String> = runCatching {
        DaemonCodeAnalyzerImpl.getHighlights(document, HighlightSeverity.WARNING, project)
            .mapNotNull { info ->
                val description = info.description?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val severity = info.severity?.name ?: "WARNING"
                val line = runCatching {
                    document.getLineNumber(info.actualStartOffset.coerceIn(0, document.textLength)) + 1
                }.getOrDefault(1)
                "$severity line $line: ${description.lineSequence().first().take(200)}"
            }
    }.getOrDefault(emptyList())

    private fun relativePath(file: VirtualFile): String {
        val base = project.basePath
        return if (base != null) {
            val path = File(file.path)
            val root = File(base)
            runCatching { root.toPath().relativize(path.toPath()).toString().replace('\\', '/') }.getOrDefault(file.name)
        } else {
            file.name
        }
    }

    private fun isSkipped(name: String): Boolean =
        FileMentionRanker.isSkippedDir(name)

    private fun looksBinary(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext in BINARY_EXTENSIONS
    }

    private fun readBytesLimited(file: File, maxBytes: Long): ByteArray {
        file.inputStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (total < maxBytes) {
                val want = minOf(buffer.size.toLong(), maxBytes - total).toInt()
                val read = input.read(buffer, 0, want)
                if (read < 0) break
                out.write(buffer, 0, read)
                total += read
            }
            return out.toByteArray()
        }
    }

    companion object {
        private const val MAX_OPEN_FILES = 30
        private const val MAX_PROBLEMS = 30
        private const val MAX_ATTACH_CHARS = 40_000
        private const val MAX_DIR_CHARS = 12_000
        private const val MAX_DIR_ENTRIES = 2_000
        private const val MAX_FILE_CHARS = 40_000
        private val BINARY_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "pdf", "zip", "jar", "class",
            "so", "dylib", "dll", "exe", "mp3", "mp4", "webm", "mov", "woff", "woff2", "ttf",
        )
    }
}
