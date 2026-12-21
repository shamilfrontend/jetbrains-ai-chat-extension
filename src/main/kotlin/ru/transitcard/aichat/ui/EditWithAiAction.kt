package ru.transitcard.aichat.ui

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ru.transitcard.aichat.agent.InlineEditRequest
import ru.transitcard.aichat.agent.InlineEditService
import ru.transitcard.aichat.agent.ReplacementRange
import ru.transitcard.aichat.llm.ProviderRegistry
import ru.transitcard.aichat.settings.ApiKeyStore
import ru.transitcard.aichat.settings.ModelDisabledModels
import ru.transitcard.aichat.settings.ModelKeys
import ru.transitcard.aichat.settings.ProviderConfigStore
import ru.transitcard.aichat.settings.ProviderRuntime
import ru.transitcard.aichat.settings.SettingsState
import java.io.File

/**
 * Inline-редактирование выделения (или вставка в позицию курсора) через LLM-шлюз.
 * Результат показывается нативным diff-диалогом и применяется одной undo-единицей.
 */
class EditWithAiAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: FileEditorManager.getInstance(project).selectedTextEditor
        if (editor == null) {
            notify("Нет открытого редактора.")
            return
        }
        val document = editor.document
        val virtualFile = FileDocumentManager.getInstance().getFile(document)
        if (virtualFile == null) {
            notify("Не удалось определить файл редактора.")
            return
        }
        if (!document.isWritable) {
            notify("Файл доступен только для чтения.")
            return
        }
        val selectionModel = editor.selectionModel
        val hasSelection = selectionModel.hasSelection()
        val fileText = document.text
        val caretOffset = editor.caretModel.offset.coerceIn(0, fileText.length)
        val selectedText = if (hasSelection) selectionModel.selectedText.orEmpty() else ""
        val range = InlineEditService.targetRange(
            hasSelection = hasSelection,
            selectionStart = selectionModel.selectionStart,
            selectionEnd = selectionModel.selectionEnd,
            caretOffset = caretOffset,
            documentLength = fileText.length,
        )
        if (hasSelection && selectedText.isBlank()) {
            notify("Выделение пустое.")
            return
        }
        val fileLabel = relativePath(project, virtualFile)
        val dialog = InlineEditDialog(project, fileLabel, hasSelection, selectedText)
        if (!dialog.showAndGet()) return
        val instruction = dialog.instruction()
        if (instruction.isBlank()) {
            notify("Введите инструкцию для изменения кода.")
            return
        }

        val state = SettingsState.getInstance().state
        val apiKeys = runCatching { ApiKeyStore.getAll() }.getOrDefault(emptyMap())
        val configs = ProviderRuntime.effectiveConfigs(ProviderConfigStore.parse(state.providerConfigs), apiKeys)
        val ready = ProviderRuntime.readyProviders(configs, apiKeys)
        if (ready.isEmpty()) {
            notify("Нет настроенного провайдера. Откройте Settings | Tools | AI Chat и добавьте провайдера с ключом или Base URL.")
            return
        }
        val providerId = state.activeProvider.takeIf { it in ready } ?: ready.first()
        val providerConfig = configs[providerId]
        val connection = ProviderRuntime.connection(providerId, providerConfig, apiKeys[providerId].orEmpty())
        if (connection == null) {
            notify("Не удалось собрать подключение провайдера ${ProviderRegistry.titleOf(providerId)}.")
            return
        }
        val providerTitle = ProviderRegistry.titleOf(providerId)
        val modelDefault = providerConfig?.defaultModel.orEmpty().trim()
        val disabled = ModelDisabledModels.parse(state.disabledModels)
            .filter { ModelKeys.providerIdOf(it) == providerId }
            .mapTo(LinkedHashSet()) { ModelKeys.modelOf(it) }
        val maxTokens = state.maxOutputTokens.takeIf { it > 0 }
        val request = InlineEditRequest(
            filePath = fileLabel,
            language = InlineEditService.languageFor(virtualFile.name),
            selection = selectedText,
            documentText = fileText,
            hasSelection = hasSelection,
            caretOffset = caretOffset,
            instruction = instruction,
        )

        val task = object : Task.Backgroundable(project, "AI Chat: Edit with AI", true) {
            private var outcome: Result<ReplacementResult>? = null

            override fun run(indicator: ProgressIndicator) {
                outcome = runCatching {
                    val client = connection.createClient(feature = "InlineEdit")
                    try {
                        runBlocking {
                            val work = async(Dispatchers.IO) {
                                withTimeout(GENERATION_TIMEOUT_MS) {
                                    InlineEditService.generate(
                                        client = client,
                                        request = request,
                                        disabledModels = disabled,
                                        defaultModel = modelDefault,
                                        maxTokens = maxTokens,
                                    )
                                }
                            }
                            val watcher = launch(Dispatchers.Default) {
                                while (isActive) {
                                    if (indicator.isCanceled) {
                                        work.cancel()
                                        break
                                    }
                                    delay(CANCEL_POLL_MS)
                                }
                            }
                            try {
                                val replacement = work.await()
                                if (indicator.isCanceled) throw ProcessCanceledException()
                                ReplacementResult(replacement)
                            } finally {
                                watcher.cancel()
                            }
                        }
                    } finally {
                        client.close()
                    }
                }
                if (indicator.isCanceled) throw ProcessCanceledException()
            }

            override fun onSuccess() {
                val result = outcome ?: return
                result.fold(
                    onSuccess = { replacement ->
                        handleReplacement(project, virtualFile, document, fileText, range, replacement.replacement, fileLabel)
                    },
                    onFailure = { error ->
                        if (error !is ProcessCanceledException) {
                            notify("Не удалось выполнить Edit with AI ($providerTitle): ${error.message ?: error.javaClass.simpleName}")
                        }
                    },
                )
            }

            override fun onCancel() {
                notify("Генерация Edit with AI отменена.")
            }

            override fun onThrowable(error: Throwable) {
                if (error !is ProcessCanceledException) {
                    notify("Не удалось выполнить Edit with AI: ${error.message ?: error.javaClass.simpleName}")
                }
            }
        }
        ProgressManager.getInstance().run(task)
    }

    private data class ReplacementResult(val replacement: String)

    override fun update(e: AnActionEvent) {
        val project = e.project
        val editor = e.getData(CommonDataKeys.EDITOR)
            ?: project?.let { FileEditorManager.getInstance(it).selectedTextEditor }
        e.presentation.isEnabledAndVisible = project != null && editor != null
        e.presentation.text = "Edit with AI"
        e.presentation.description = "Изменить выделение или вставить код в позицию курсора через AI Chat"
    }

    private fun handleReplacement(
        project: Project,
        virtualFile: VirtualFile,
        document: Document,
        fileText: String,
        range: ReplacementRange,
        replacement: String,
        fileLabel: String,
    ) {
        if (replacement.isBlank()) {
            notify("Модель вернула пустой ответ.")
            return
        }
        if (document.text != fileText) {
            notify("Документ изменился во время генерации. Повторите Edit with AI.")
            return
        }
        val afterText = runCatching {
            InlineEditService.applyReplacement(fileText, range, replacement)
        }.getOrElse {
            notify("Не удалось применить результат: ${it.message ?: it.javaClass.simpleName}")
            return
        }
        if (afterText == fileText) {
            notify("Модель не предложила изменений.")
            return
        }
        val preview = InlineEditPreviewDialog(project, fileLabel, virtualFile, fileText, afterText)
        if (!preview.showAndGet()) return
        ApplicationManager.getApplication().invokeLater({
            if (document.text != fileText) {
                notify("Документ изменился во время предпросмотра. Изменения не применены.")
                return@invokeLater
            }
            runCatching {
                val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(document)
                WriteCommandAction.runWriteCommandAction(
                    project,
                    "AI Chat: Edit with AI",
                    null,
                    {
                        document.replaceString(range.start, range.end, replacement)
                        if (psiFile != null) {
                            PsiDocumentManager.getInstance(project).commitDocument(document)
                        }
                    },
                )
                FileDocumentManager.getInstance().saveDocument(document)
            }.fold(
                onSuccess = { notify("Изменения применены: $fileLabel") },
                onFailure = { notify("Не удалось применить изменения: ${it.message ?: it.javaClass.simpleName}") },
            )
        })
    }

    private fun relativePath(project: Project, virtualFile: VirtualFile): String {
        val base = project.basePath ?: return virtualFile.name
        return runCatching {
            File(base).canonicalFile.toPath()
                .relativize(File(virtualFile.path).toPath())
                .toString()
                .replace('\\', '/')
        }.getOrDefault(virtualFile.name)
    }

    private fun notify(text: String) {
        runCatching {
            val group = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            Notifications.Bus.notify(group.createNotification("AI Chat", text, NotificationType.INFORMATION))
        }
    }

    companion object {
        private const val NOTIFICATION_GROUP = "AI Chat"
        private const val GENERATION_TIMEOUT_MS = 180_000L
        private const val CANCEL_POLL_MS = 150L
    }
}
