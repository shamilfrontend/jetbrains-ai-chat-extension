package ru.transitcard.aichat.agent

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.TransactionGuard
import com.intellij.openapi.fileEditor.FileDocumentManager

/**
 * Сохраняет несохранённые документы редактора перед чтением файлов с диска
 * (чекпоинты, вложения, git diff, review), чтобы чтение видело актуальное содержимое.
 *
 * Безопасно вызывается из фоновых потоков: сохранение выполняется на EDT синхронно.
 * В юнит-тестах без платформы тихо ничего не делает.
 */
object DocumentSync {
    fun saveAll() {
        runCatching {
            val app = ApplicationManager.getApplication() ?: return@runCatching
            val action = Runnable {
                runCatching { FileDocumentManager.getInstance().saveAllDocuments() }
            }
            if (app.isDispatchThread) {
                if (TransactionGuard.getInstance().isWritingAllowed) {
                    action.run()
                } else {
                    // Write-unsafe контекст на EDT (например, событие с ModalityState.any()):
                    // откладываем сохранение до write-safe события, чтобы не ловить ошибку TransactionGuard.
                    app.invokeLater(action)
                }
            } else {
                runCatching { app.invokeAndWait(action) }
            }
        }
    }
}
