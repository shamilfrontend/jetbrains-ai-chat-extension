package ru.transitcard.aichat.agent

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope

/**
 * Project-level сервис, отдающий платформенный CoroutineScope проекта.
 * Платформа сама отменяет его при закрытии проекта; корутины агента привязаны к нему.
 */
@Service(Service.Level.PROJECT)
class PluginProjectScope(private val scope: CoroutineScope) {
    val coroutineScope: CoroutineScope get() = scope

    companion object {
        fun get(project: Project): CoroutineScope = project.service<PluginProjectScope>().coroutineScope
    }
}
