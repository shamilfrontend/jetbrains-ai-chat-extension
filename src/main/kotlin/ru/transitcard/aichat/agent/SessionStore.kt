package ru.transitcard.aichat.agent

import com.intellij.openapi.application.PathManager
import ru.transitcard.aichat.PluginPaths
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

@Serializable
private data class SessionIndexEntry(
    val id: String,
    val title: String = "",
    val updatedAt: Long = 0,
    val pinned: Boolean = false,
    val folderId: String? = null,
    val hasUserMessage: Boolean = false,
)

class SessionStore(private val projectBasePath: String?) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = false
    }

    private val projectDirectory: File by lazy {
        val key = sha256(projectBasePath ?: "default")
        val root = File(PathManager.getSystemPath(), "${PluginPaths.SESSIONS_DIR}/$key")
        root.mkdirs()
        root
    }

    private val foldersFile: File get() = File(projectDirectory, "folders.json")
    private val indexFile: File get() = File(projectDirectory, INDEX_FILE)
    private var indexCache: MutableMap<String, SessionIndexEntry>? = null

    private fun sessionFiles(): List<File> =
        projectDirectory.listFiles { file ->
            file.isFile && file.name.endsWith(".json") &&
                file.name != "folders.json" && file.name != INDEX_FILE
        }?.toList().orEmpty()

    @Synchronized
    fun list(): List<ChatSession> {
        return sessionFiles().mapNotNull { file ->
            runCatching { json.decodeFromString(ChatSession.serializer(), file.readText()) }.getOrNull()
        }.sortedByDescending { it.updatedAt }
    }

    /** Лёгкий список метаданных: не декодирует сообщения и base64-вложения. */
    @Synchronized
    fun summaries(): List<SessionSummary> =
        indexEntries().values
            .filter { it.hasUserMessage && File(projectDirectory, "${it.id}.json").isFile }
            .sortedByDescending { it.updatedAt }
            .map { SessionSummary(it.id, it.title, it.updatedAt, it.pinned, it.folderId) }

    /** Последняя сохранённая сессия (по индексу), без декодирования всех файлов. */
    @Synchronized
    fun latest(): ChatSession? {
        val top = indexEntries().values
            .filter { File(projectDirectory, "${it.id}.json").isFile }
            .maxByOrNull { it.updatedAt } ?: return null
        return load(top.id)
    }

    @Synchronized
    fun load(id: String): ChatSession? {
        val file = File(projectDirectory, "$id.json")
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(ChatSession.serializer(), file.readText()) }.getOrNull()
    }

    @Synchronized
    fun save(session: ChatSession) {
        val file = File(projectDirectory, "${session.id}.json")
        val temp = File(projectDirectory, "${session.id}.json.tmp")
        val encoded = json.encodeToString(ChatSession.serializer(), session)
        temp.writeText(encoded)
        if (!temp.renameTo(file)) {
            file.writeText(encoded)
            temp.delete()
        }
        indexEntries()[session.id] = indexEntryOf(session)
        saveIndex()
    }

    @Synchronized
    fun delete(id: String) {
        File(projectDirectory, "$id.json").delete()
        val entries = indexEntries()
        if (entries.remove(id) != null) saveIndex()
    }

    @Synchronized
    fun getLastSessionId(): String? {
        val file = File(projectDirectory, "last-session.txt")
        if (!file.isFile) return null
        return file.readText().trim().ifBlank { null }
    }

    @Synchronized
    fun setLastSessionId(id: String?) {
        val file = File(projectDirectory, "last-session.txt")
        if (id.isNullOrBlank()) {
            file.delete()
        } else {
            file.writeText(id)
        }
    }

    @Synchronized
    fun updateSession(id: String, transform: (ChatSession) -> ChatSession): ChatSession? {
        val current = load(id) ?: return null
        val updated = transform(current)
        save(updated)
        return updated
    }

    @Synchronized
    fun folders(): List<ChatFolder> {
        if (!foldersFile.isFile) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(ChatFolder.serializer()), foldersFile.readText())
        }.getOrDefault(emptyList()).sortedWith(compareBy<ChatFolder> { it.order }.thenBy { it.name })
    }

    @Synchronized
    fun saveFolders(folders: List<ChatFolder>) {
        val temp = File(projectDirectory, "folders.json.tmp")
        val encoded = json.encodeToString(ListSerializer(ChatFolder.serializer()), folders)
        temp.writeText(encoded)
        if (!temp.renameTo(foldersFile)) {
            foldersFile.writeText(encoded)
            temp.delete()
        }
    }

    @Synchronized
    fun clearFolderFromSessions(folderId: String) {
        sessionFiles().forEach { file ->
            val session = runCatching { json.decodeFromString(ChatSession.serializer(), file.readText()) }.getOrNull()
                ?: return@forEach
            if (session.folderId == folderId) {
                save(session.copy(folderId = null))
            }
        }
    }

    fun directory(): File = projectDirectory

    private fun indexEntryOf(session: ChatSession): SessionIndexEntry = SessionIndexEntry(
        id = session.id,
        title = session.title,
        updatedAt = session.updatedAt,
        pinned = session.pinned,
        folderId = session.folderId,
        hasUserMessage = session.messages.any { it.role == "user" },
    )

    private fun indexEntries(): MutableMap<String, SessionIndexEntry> {
        indexCache?.let { return it }
        val cache = LinkedHashMap<String, SessionIndexEntry>()
        val fromDisk = runCatching {
            if (indexFile.isFile) {
                json.decodeFromString(ListSerializer(SessionIndexEntry.serializer()), indexFile.readText())
            } else {
                null
            }
        }.getOrNull()
        fromDisk?.forEach { entry ->
            if (File(projectDirectory, "${entry.id}.json").isFile) cache[entry.id] = entry
        }
        val known = cache.keys
        val missing = sessionFiles().filter { it.nameWithoutExtension !in known }
        missing.forEach { file ->
            val session = runCatching {
                json.decodeFromString(ChatSession.serializer(), file.readText())
            }.getOrNull() ?: return@forEach
            cache[session.id] = indexEntryOf(session)
        }
        indexCache = cache
        if (fromDisk == null || missing.isNotEmpty() || cache.size != fromDisk.size) {
            saveIndex()
        }
        return cache
    }

    private fun saveIndex() {
        val entries = indexCache?.values?.toList() ?: return
        val temp = File(projectDirectory, "$INDEX_FILE.tmp")
        val encoded = json.encodeToString(ListSerializer(SessionIndexEntry.serializer()), entries)
        temp.writeText(encoded)
        if (!temp.renameTo(indexFile)) {
            indexFile.writeText(encoded)
            temp.delete()
        }
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    companion object {
        private const val INDEX_FILE = "sessions-index.json"
    }
}
