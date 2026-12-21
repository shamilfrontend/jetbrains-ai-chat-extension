package ru.transitcard.aichat.agent

import com.intellij.openapi.application.PathManager
import ru.transitcard.aichat.PluginPaths
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Хранение памяти агента вне репозитория:
 * PathManager.getSystemPath()/ai-chat/memory/{user.json, workspace/<sha>.json}.
 */
class MemoryRepository(private val projectBasePath: String?) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }
    private val lock = Any()

    private val root: File get() = File(PathManager.getSystemPath(), PluginPaths.MEMORY_DIR)
    private val userFile: File get() = File(root, "user.json")
    private val workspaceFile: File
        get() {
            val hash = sha1(projectBasePath ?: "default").take(24)
            return File(File(root, "workspace"), "$hash.json")
        }

    fun loadUser(): MemoryState = synchronized(lock) { read(userFile) }

    fun loadWorkspace(): MemoryState = synchronized(lock) { read(workspaceFile) }

    fun saveUser(state: MemoryState) = synchronized(lock) { write(userFile, state) }

    fun saveWorkspace(state: MemoryState) = synchronized(lock) { write(workspaceFile, state) }

    fun clearUser() = saveUser(MemoryState())

    fun clearWorkspace() = saveWorkspace(MemoryState())

    private fun read(file: File): MemoryState {
        if (!file.isFile) return MemoryState()
        return runCatching { json.decodeFromString(MemoryState.serializer(), file.readText()) }
            .getOrDefault(MemoryState())
    }

    private fun write(file: File, state: MemoryState) {
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            val encoded = json.encodeToString(MemoryState.serializer(), state)
            temp.writeText(encoded)
            if (!temp.renameTo(file)) {
                file.writeText(encoded)
                temp.delete()
            }
        }
    }

    private fun sha1(value: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
