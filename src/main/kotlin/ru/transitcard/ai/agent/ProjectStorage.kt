package ru.transitcard.ai.agent

import com.intellij.openapi.project.Project

/**
 * Стабильный идентификатор хранилищ проекта (сессии, чекпоинты, память).
 *
 * Для обычных проектов это ровно [Project.basePath], поэтому хеши каталогов
 * `transitcard-ai/sessions/<sha256>` и т.п. не меняются. Для проектов без
 * `basePath` (untitled/new/особые) используется уникальный ключ вместо общего
 * `"default"`, чтобы такие проекты не делили историю между собой.
 */
object ProjectStorage {
    fun storageId(project: Project): String {
        val base = project.basePath?.takeIf { it.isNotBlank() }
            ?: runCatching { project.baseDir?.toNioPath()?.toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
        return storageId(base, project.locationHash, project.name)
    }

    fun storageId(basePath: String?, locationHash: String, projectName: String): String {
        if (!basePath.isNullOrBlank()) return basePath
        return "location:${locationHash.ifBlank { projectName }}"
    }
}
