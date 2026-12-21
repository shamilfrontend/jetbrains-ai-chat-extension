package ru.transitcard.aichat.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.project.Project
import ru.transitcard.aichat.agent.NativeDiffPreview

/** Открывает нативный diff IDE (вкладка сравнения) для подтверждения правки агента. */
object ApprovalDiffPresenter {
    fun show(project: Project, preview: NativeDiffPreview) {
        val factory = DiffContentFactory.getInstance()
        val title = when {
            preview.isNew -> "AI Chat: новый файл ${preview.filePath}"
            preview.isDeleted -> "AI Chat: удаление ${preview.filePath}"
            else -> "AI Chat: ${preview.filePath}"
        }
        val request = SimpleDiffRequest(
            title,
            factory.create(project, preview.before),
            factory.create(project, preview.after),
            if (preview.isNew) "Не существует" else "До",
            if (preview.isDeleted) "Будет удалён" else "После",
        )
        DiffManager.getInstance().showDiff(project, request)
    }
}
