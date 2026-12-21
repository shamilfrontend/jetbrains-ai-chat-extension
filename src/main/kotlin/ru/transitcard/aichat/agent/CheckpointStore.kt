package ru.transitcard.aichat.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

@Serializable
data class CheckpointEntry(
    val relativePath: String,
    val kind: String,
    val blob: String? = null,
    val size: Long = 0,
    val hashBefore: String,
    val hashAfter: String? = null,
)

@Serializable
data class CheckpointManifest(
    val checkpointId: String,
    val sessionId: String,
    val createdAt: Long = System.currentTimeMillis(),
    val entries: List<CheckpointEntry> = emptyList(),
)

data class ChangedFile(
    val relativePath: String,
    val status: String, // added | modified | deleted
    val conflicted: Boolean = false,
)

/** Снимок файла «до» изменений агента: [existed] == false для файлов, созданных агентом. */
data class BeforeSnapshot(
    val existed: Boolean,
    val bytes: ByteArray? = null,
)

data class RestoreFile(
    val relativePath: String,
    val action: String, // restore | delete | conflict | missing
    val kind: String = "absent",
    val blob: String? = null,
)

data class RestorePlan(
    val messageCheckpointId: String,
    val files: List<RestoreFile>,
    val conflicts: List<String>,
    val noRollbackNote: String,
)

data class RestoreOutcome(
    val restored: List<String>,
    val deleted: List<String>,
    val conflicts: List<String>,
    val failed: List<String>,
)

/**
 * Снимки файлов перед изменяющими tool-вызовами хода.
 * Структура: <root>/<sessionId>/<checkpointId>/manifest.json и blobs/<sha1(relativePath)>.
 */
class CheckpointStore(
    private val rootDir: File,
    private val projectBasePath: String?,
    /** Вызывается перед чтением файлов с диска (например, сохранить документы редактора). */
    private val beforeDiskRead: () -> Unit = {},
    /** Запись/удаление при откате. Если null - используется обычная запись в файловую систему (тесты). */
    private val restoreWriter: RestoreWriter? = null,
) {
    fun interface RestoreWriter {
        /** [content] == null означает удалить файл или каталог. Возвращает true при успехе. */
        fun write(relativePath: String, content: ByteArray?): Boolean
    }
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    fun sessionDir(sessionId: String): File = File(rootDir, sanitize(sessionId))

    fun checkpointDir(sessionId: String, checkpointId: String): File =
        File(sessionDir(sessionId), sanitize(checkpointId))

    fun hasEntries(sessionId: String, checkpointId: String): Boolean =
        loadManifest(sessionId, checkpointId)?.entries?.isNotEmpty() == true

    fun loadManifest(sessionId: String, checkpointId: String): CheckpointManifest? {
        val file = File(checkpointDir(sessionId, checkpointId), MANIFEST)
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(CheckpointManifest.serializer(), file.readText()) }.getOrNull()
    }

    private fun saveManifest(manifest: CheckpointManifest) {
        val dir = checkpointDir(manifest.sessionId, manifest.checkpointId)
        dir.mkdirs()
        val file = File(dir, MANIFEST)
        val temp = File(dir, "$MANIFEST.tmp")
        temp.writeText(json.encodeToString(CheckpointManifest.serializer(), manifest))
        if (!temp.renameTo(file)) {
            file.writeText(temp.readText())
            temp.delete()
        }
    }

    /** Снимает состояние файлов до первого изменения этого checkpoint. */
    @Synchronized
    fun beforeTool(sessionId: String, checkpointId: String, touched: List<TouchedPath>) {
        val base = projectBasePath ?: return
        beforeDiskRead()
        val root = runCatching { File(base).canonicalFile }.getOrNull() ?: return
        val manifest = loadManifest(sessionId, checkpointId)
            ?: CheckpointManifest(checkpointId = checkpointId, sessionId = sessionId)
        val entries = manifest.entries.toMutableList()
        val existing = entries.map { it.relativePath }.toMutableSet()
        val dir = checkpointDir(sessionId, checkpointId)
        val blobsDir = File(dir, BLOBS_DIR).apply { mkdirs() }

        for (touch in touched) {
            val relative = resolveRelative(root, touch.path) ?: continue
            if (relative.isBlank() || CheckpointPaths.isIgnored(relative)) continue
            val canonical = runCatching { File(root, relative).canonicalFile }.getOrNull() ?: continue
            if (!canonical.toPath().startsWith(root.toPath())) continue
            val targets = if (canonical.isDirectory || touch.expandDirectory) {
                canonical.walkTopDown()
                    .filter { it.isFile }
                    .take(MAX_DIR_FILES)
                    .map { it to relativeOf(root, it) }
                    .toList()
            } else {
                listOf(canonical to relativeOf(root, canonical))
            }
            for ((target, targetRelative) in targets) {
                if (targetRelative.isBlank() || targetRelative in existing) continue
                if (CheckpointPaths.isIgnored(targetRelative)) continue
                existing.add(targetRelative)
                val size = if (target.isFile) target.length() else 0L
                if (size > MAX_FILE_BYTES) continue
                if (target.isFile) {
                    val bytes = runCatching { target.readBytes() }.getOrNull() ?: continue
                    val blobName = blobNameFor(targetRelative)
                    runCatching { File(blobsDir, blobName).writeBytes(bytes) }
                    entries.add(
                        CheckpointEntry(
                            relativePath = targetRelative,
                            kind = kindOf(bytes),
                            blob = blobName,
                            size = size.toLong(),
                            hashBefore = sha1(bytes),
                            hashAfter = sha1(bytes),
                        ),
                    )
                } else {
                    entries.add(
                        CheckpointEntry(
                            relativePath = targetRelative,
                            kind = KIND_ABSENT,
                            blob = null,
                            size = 0,
                            hashBefore = ABSENT_HASH,
                            hashAfter = ABSENT_HASH,
                        ),
                    )
                }
            }
        }
        saveManifest(manifest.copy(entries = entries))
        enforceWorkspaceLimit()
    }

    /** После выполнения tool проставляет hashAfter для затронутых файлов. */
    @Synchronized
    fun afterTool(sessionId: String, checkpointId: String, touched: List<TouchedPath>) {
        val base = projectBasePath ?: return
        beforeDiskRead()
        val root = runCatching { File(base).canonicalFile }.getOrNull() ?: return
        val manifest = loadManifest(sessionId, checkpointId) ?: return
        val affected = LinkedHashSet<String>()
        for (touch in touched) {
            val relative = resolveRelative(root, touch.path) ?: continue
            if (relative.isBlank()) continue
            val canonical = runCatching { File(root, relative).canonicalFile }.getOrNull() ?: continue
            if (!canonical.toPath().startsWith(root.toPath())) continue
            if (canonical.isDirectory) {
                canonical.walkTopDown().filter { it.isFile }.take(MAX_DIR_FILES).forEach {
                    affected.add(relativeOf(root, it))
                }
            } else {
                affected.add(relativeOf(root, canonical))
            }
            affected.add(relative)
        }
        val entries = manifest.entries.map { entry ->
            if (entry.relativePath !in affected) return@map entry
            val target = File(root, entry.relativePath)
            val hashAfter = if (target.isFile) {
                runCatching { sha1(target.readBytes()) }.getOrNull() ?: ABSENT_HASH
            } else {
                ABSENT_HASH
            }
            entry.copy(hashAfter = hashAfter)
        }
        // Файлы, созданные инструментом по пути из touched, но не попавшие в снимок до (их не было в списке), не добавляем:
        // для них kind=absent не нужен, так как откат удаляет только файлы, которые существовали в начале (blob).
        saveManifest(manifest.copy(entries = entries))
    }

    /**
     * Файлы, реально изменённые в [checkpointIds] относительно текущего состояния на диске.
     * Пути с нетто-без-изменений (текущий хеш совпал с исходным) пропускаются; файлы,
     * изменённые вручную после агента, попадают в список с [ChangedFile.conflicted].
     */
    @Synchronized
    fun changedFiles(sessionId: String, checkpointIds: List<String>): List<ChangedFile> {
        val base = projectBasePath ?: return emptyList()
        val ids = checkpointIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return emptyList()
        beforeDiskRead()
        val root = runCatching { File(base).canonicalFile }.getOrNull() ?: return emptyList()
        data class Aggregated(val earliest: CheckpointEntry, var lastAfter: String?)
        val aggregated = LinkedHashMap<String, Aggregated>()
        for (id in ids) {
            val manifest = loadManifest(sessionId, id) ?: continue
            for (entry in manifest.entries) {
                val current = aggregated[entry.relativePath]
                if (current == null) {
                    aggregated[entry.relativePath] = Aggregated(entry, entry.hashAfter)
                } else if (entry.hashAfter != null) {
                    current.lastAfter = entry.hashAfter
                }
            }
        }
        val result = mutableListOf<ChangedFile>()
        for ((path, agg) in aggregated) {
            if (CheckpointPaths.isIgnored(path)) continue
            val entry = agg.earliest
            val target = File(root, path)
            val canonical = runCatching { target.canonicalFile }.getOrNull() ?: continue
            if (!canonical.toPath().startsWith(root.toPath())) continue
            val currentHash = if (canonical.isFile) {
                runCatching { sha1(canonical.readBytes()) }.getOrNull() ?: ABSENT_HASH
            } else {
                ABSENT_HASH
            }
            if (currentHash == entry.hashBefore) continue
            val expectedAfter = agg.lastAfter ?: entry.hashBefore
            val status = when {
                entry.kind == KIND_ABSENT -> STATUS_ADDED
                expectedAfter == ABSENT_HASH -> STATUS_DELETED
                else -> STATUS_MODIFIED
            }
            result.add(ChangedFile(relativePath = path, status = status, conflicted = currentHash != expectedAfter))
        }
        return result
    }

    /**
     * Исходное содержимое файла из самого раннего снимка [checkpointIds], где он встречается.
     * Возвращает null, если записи о файле в снимках нет или blob недоступен.
     */
    @Synchronized
    fun beforeSnapshot(sessionId: String, checkpointIds: List<String>, relativePath: String): BeforeSnapshot? {
        val ids = checkpointIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty() || relativePath.isBlank()) return null
        beforeDiskRead()
        for (id in ids) {
            val manifest = loadManifest(sessionId, id) ?: continue
            val entry = manifest.entries.firstOrNull { it.relativePath == relativePath } ?: continue
            if (entry.kind == KIND_ABSENT) return BeforeSnapshot(existed = false, bytes = null)
            val blob = entry.blob ?: return null
            val file = File(checkpointDir(sessionId, id), "$BLOBS_DIR/$blob")
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
            return BeforeSnapshot(existed = true, bytes = bytes)
        }
        return null
    }

    /** Планирует восстановление к состоянию до сообщения с [targetCheckpointId] и всех ходов после него. */
    @Synchronized
    fun planRestore(sessionId: String, checkpointsInOrder: List<String>, targetCheckpointId: String): RestorePlan {
        beforeDiskRead()
        val base = projectBasePath
        val root = base?.let { runCatching { File(it).canonicalFile }.getOrNull() }
        val ordered = checkpointsInOrder
            .filter { it.isNotBlank() }
            .distinct()
        val manifests = ordered.mapNotNull { id -> loadManifest(sessionId, id) }
        // Для каждого пути: самый ранний снимок (начальное состояние) и последний hashAfter.
        data class Aggregated(val earliest: CheckpointEntry, val earliestCheckpointId: String, val lastAfter: String?)
        val aggregated = LinkedHashMap<String, Aggregated>()
        for (manifest in manifests) {
            for (entry in manifest.entries) {
                // Файл, которого до хода не было (kind=absent), не попадает в earliest как "восстанавливаемый":
                // его удаление выполняет откат более раннего/этого же снимка, если он был создан агентом.
                val current = aggregated[entry.relativePath]
                if (current == null) {
                    aggregated[entry.relativePath] = Aggregated(entry, manifest.checkpointId, entry.hashAfter)
                } else {
                    aggregated[entry.relativePath] = current.copy(lastAfter = entry.hashAfter)
                }
            }
        }
        val files = mutableListOf<RestoreFile>()
        val conflicts = mutableListOf<String>()
        if (root == null) {
            return RestorePlan(targetCheckpointId, emptyList(), emptyList(), NO_ROLLBACK_NOTE)
        }
        for ((path, agg) in aggregated) {
            if (CheckpointPaths.isIgnored(path)) continue
            val entry = agg.earliest
            val target = File(root, path)
            val currentHash = if (target.isFile) {
                runCatching { sha1(target.readBytes()) }.getOrNull() ?: ABSENT_HASH
            } else {
                ABSENT_HASH
            }
            val expectedAfter = agg.lastAfter ?: entry.hashAfter ?: entry.hashBefore
            val conflict = expectedAfter != currentHash
            if (conflict) {
                conflicts.add(path)
                files.add(RestoreFile(relativePath = path, action = "conflict", kind = entry.kind, blob = entry.blob))
                continue
            }
            when (entry.kind) {
                KIND_ABSENT -> files.add(RestoreFile(relativePath = path, action = "delete", kind = entry.kind))
                else -> {
                    if (entry.blob != null && File(checkpointDir(sessionId, agg.earliestCheckpointId), "$BLOBS_DIR/${entry.blob}").isFile) {
                        files.add(RestoreFile(relativePath = path, action = "restore", kind = entry.kind, blob = entry.blob))
                    } else {
                        files.add(RestoreFile(relativePath = path, action = "missing", kind = entry.kind))
                    }
                }
            }
        }
        return RestorePlan(
            messageCheckpointId = targetCheckpointId,
            files = files,
            conflicts = conflicts,
            noRollbackNote = NO_ROLLBACK_NOTE,
        )
    }

    @Synchronized
    fun applyRestore(sessionId: String, checkpointsInOrder: List<String>, targetCheckpointId: String): RestoreOutcome {
        val base = projectBasePath ?: return RestoreOutcome(emptyList(), emptyList(), emptyList(), emptyList())
        val root = runCatching { File(base).canonicalFile }.getOrNull()
            ?: return RestoreOutcome(emptyList(), emptyList(), emptyList(), emptyList())
        val plan = planRestore(sessionId, checkpointsInOrder, targetCheckpointId)
        // Какой снимок содержит blob для каждого пути.
        val blobSource = LinkedHashMap<String, String>()
        for (id in checkpointsInOrder.distinct()) {
            val manifest = loadManifest(sessionId, id) ?: continue
            manifest.entries.forEach { entry ->
                if (!blobSource.containsKey(entry.relativePath)) blobSource[entry.relativePath] = id
            }
        }
        val restored = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (file in plan.files) {
            val target = File(root, file.relativePath)
            val canonicalTarget = runCatching { target.canonicalFile }.getOrNull()
            if (canonicalTarget == null || !canonicalTarget.toPath().startsWith(root.toPath())) {
                failed.add(file.relativePath)
                continue
            }
            when (file.action) {
                "restore" -> {
                    val source = blobSource[file.relativePath] ?: continue
                    val blob = file.blob ?: continue
                    val blobFile = File(checkpointDir(sessionId, source), "$BLOBS_DIR/$blob")
                    if (!blobFile.isFile) {
                        failed.add(file.relativePath)
                        continue
                    }
                    val ok = writeRestored(file.relativePath, blobFile.readBytes())
                    if (ok) restored.add(file.relativePath) else failed.add(file.relativePath)
                }
                "delete" -> {
                    if (!target.exists()) {
                        deleted.add(file.relativePath)
                        continue
                    }
                    val ok = writeRestored(file.relativePath, null)
                    if (ok) deleted.add(file.relativePath) else failed.add(file.relativePath)
                }
                else -> Unit
            }
        }
        return RestoreOutcome(restored, deleted, plan.conflicts, failed)
    }

    private fun writeRestored(relativePath: String, content: ByteArray?): Boolean {
        val writer = restoreWriter
        if (writer != null) {
            return runCatching { writer.write(relativePath, content) }.getOrDefault(false)
        }
        val root = projectBasePath?.let { runCatching { File(it).canonicalFile }.getOrNull() } ?: return false
        val target = File(root, relativePath)
        return runCatching {
            if (content == null) {
                target.deleteRecursively()
            } else {
                target.parentFile?.mkdirs()
                target.writeBytes(content)
                true
            }
        }.getOrDefault(false)
    }

    @Synchronized
    fun deleteCheckpoint(sessionId: String, checkpointId: String) {
        runCatching { checkpointDir(sessionId, checkpointId).deleteRecursively() }
    }

    @Synchronized
    fun deleteSession(sessionId: String) {
        runCatching { sessionDir(sessionId).deleteRecursively() }
    }

    @Synchronized
    fun retainCheckpoints(sessionId: String, keepIds: Collection<String>) {
        val dir = sessionDir(sessionId)
        if (!dir.isDirectory) return
        val keep = keepIds.map { sanitize(it) }.toSet()
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory && child.name !in keep) {
                runCatching { child.deleteRecursively() }
            }
        }
    }

    fun entriesCount(manifest: CheckpointManifest?): Int = manifest?.entries?.size ?: 0

    private fun enforceWorkspaceLimit() {
        if (!rootDir.isDirectory) return
        val dirs = rootDir.walkTopDown()
            .filter { it.isDirectory && File(it, MANIFEST).isFile }
            .toList()
        val sizes = dirs.associateWith { dir -> dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
        var total = sizes.values.sum()
        if (total <= MAX_WORKSPACE_BYTES) return
        val oldestFirst = dirs.sortedBy { dir -> File(dir, MANIFEST).lastModified() }
        for (dir in oldestFirst) {
            if (total <= MAX_WORKSPACE_BYTES) break
            val size = sizes[dir] ?: 0L
            runCatching { dir.deleteRecursively() }
            total -= size
        }
    }

    /** Возвращает путь относительно корня проекта, отклоняя выходы за его пределы (включая абсолютные пути). */
    private fun resolveRelative(root: File, path: String): String? {
        val trimmed = path.trim().replace('\\', '/')
        if (trimmed.isEmpty() || trimmed == "/dev/null") return null
        val candidate = if (File(trimmed).isAbsolute) File(trimmed) else File(root, trimmed)
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (!canonical.toPath().startsWith(root.toPath())) return null
        return relativeOf(root, canonical)
    }

    private fun relativeOf(root: File, file: File): String =
        runCatching { root.toPath().relativize(file.canonicalFile.toPath()).toString().replace('\\', '/') }
            .getOrDefault(file.name)

    private fun kindOf(bytes: ByteArray): String {
        val text = String(bytes, Charsets.UTF_8)
        return if (text.toByteArray(Charsets.UTF_8).contentEquals(bytes) && !text.contains('\u0000')) KIND_TEXT else KIND_BYTES
    }

    private fun blobNameFor(relativePath: String): String = sha1(relativePath.toByteArray())

    private fun sanitize(value: String): String {
        val cleaned = value.map { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') ch else '_' }
        return cleaned.joinToString("").ifBlank { "x" }
    }

    private fun sha1(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MANIFEST = "manifest.json"
        const val BLOBS_DIR = "blobs"
        const val KIND_TEXT = "text"
        const val KIND_BYTES = "bytes"
        const val KIND_ABSENT = "absent"
        const val ABSENT_HASH = "absent"
        const val STATUS_ADDED = "added"
        const val STATUS_MODIFIED = "modified"
        const val STATUS_DELETED = "deleted"
        const val MAX_FILE_BYTES = 10L * 1024 * 1024
        const val MAX_WORKSPACE_BYTES = 200L * 1024 * 1024
        const val MAX_DIR_FILES = 500
        const val NO_ROLLBACK_NOTE = "Команды терминала, рефакторинги и изменения внешних инструментов без путей файлов не откатываются."
    }
}
