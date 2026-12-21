package ru.transitcard.aichat.agent

import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class AgentSkill(
    val slug: String,
    val name: String,
    val description: String,
    val body: String,
    val source: String,
)

/**
 * Agent Skills open standard по мотивам Sapphire agentSkills.ts:
 * .claude/skills/<name>/SKILL.md и .agents/skills/<name>/SKILL.md.
 * В system prompt идёт каталог (slug + description), тело подгружается по /slug.
 */
object AgentSkills {
    private const val CACHE_TTL_MS = 3_000L
    private const val MAX_SKILLS = 100
    private const val MAX_BODY_CHARS = 20_000
    private val skillRoots = listOf(".claude/skills", ".agents/skills")
    private val frontmatterRegex = Regex("""^---\r?\n([\s\S]*?)\r?\n---\r?\n?([\s\S]*)$""")
    private val slashTokenRegex = Regex("""(?:^|\s)/([A-Za-z0-9][A-Za-z0-9_-]*)""")

    private data class CacheEntry(val at: Long, val skills: List<AgentSkill>)
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun clearCache() {
        cache.clear()
    }

    fun discover(projectBasePath: String?): List<AgentSkill> {
        if (projectBasePath.isNullOrBlank()) return emptyList()
        val root = runCatching { File(projectBasePath).canonicalFile }.getOrNull() ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        val key = root.absolutePath
        val now = System.currentTimeMillis()
        cache[key]?.let { entry ->
            if (now - entry.at < CACHE_TTL_MS) return entry.skills
        }
        val bySlug = LinkedHashMap<String, AgentSkill>()
        for (relativeRoot in skillRoots) {
            val dir = File(root, relativeRoot)
            if (!dir.isDirectory) continue
            visitSkills(dir, relativeRoot, 0, bySlug)
            if (bySlug.size >= MAX_SKILLS) break
        }
        val result = bySlug.values.toList()
        cache[key] = CacheEntry(now, result)
        return result
    }

    private fun visitSkills(
        dir: File,
        relativeDir: String,
        depth: Int,
        out: MutableMap<String, AgentSkill>,
    ) {
        if (depth > 4 || out.size >= MAX_SKILLS) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        val skillFile = children.firstOrNull { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) }
        if (skillFile != null) {
            val fallback = dir.name.ifBlank { skillFile.parentFile?.name ?: "skill" }
            runCatching { skillFile.readText() }.getOrNull()?.let { raw ->
                parseSkillMarkdown(raw, fallback, relativeDir)?.let { skill ->
                    out[skill.slug] = skill
                }
            }
        }
        children.filter { it.isDirectory && it.name != ".git" && it.name != "node_modules" }.forEach { child ->
            if (out.size >= MAX_SKILLS) return@forEach
            visitSkills(child, "$relativeDir/${child.name}", depth + 1, out)
        }
    }

    fun parseSkillMarkdown(raw: String, fallbackSlug: String, source: String = "skill-md"): AgentSkill? {
        val trimmed = raw.removePrefix("\uFEFF")
        if (trimmed.trim().isEmpty()) return null
        var name = fallbackSlug
        var description = ""
        var body = trimmed.trim()
        val match = frontmatterRegex.find(trimmed)
        if (match != null) {
            val yaml = match.groupValues[1]
            body = match.groupValues[2].trim()
            Regex("""^\s*name\s*:\s*(.+)\s*$""", RegexOption.MULTILINE).find(yaml)?.let {
                name = stripYamlScalar(it.groupValues[1])
            }
            Regex("""^\s*description\s*:\s*(.+)\s*$""", RegexOption.MULTILINE).find(yaml)?.let {
                description = stripYamlScalar(it.groupValues[1])
            }
        }
        if (body.isEmpty()) return null
        val slug = slugify(name).ifEmpty { slugify(fallbackSlug) }.ifEmpty { "skill" }
        if (description.isEmpty()) description = firstMeaningfulLine(body)
        return AgentSkill(
            slug = slug,
            name = name.ifBlank { slug },
            description = description.take(240),
            body = body.take(MAX_BODY_CHARS),
            source = source,
        )
    }

    fun slugify(value: String): String = value
        .trim()
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .take(64)

    private fun stripYamlScalar(value: String): String {
        val t = value.trim()
        if ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'"))) {
            return t.substring(1, t.length - 1).trim()
        }
        return t
    }

    private fun firstMeaningfulLine(body: String): String {
        for (line in body.split(Regex("\\r?\\n"))) {
            val t = line.trim().replace(Regex("^#+\\s*"), "")
            if (t.isNotEmpty()) return t.take(240)
        }
        return ""
    }

    fun slashTokens(userText: String): Set<String> =
        slashTokenRegex.findAll(userText).map { it.groupValues[1].lowercase() }.toSet()

    fun formatCatalog(skills: List<AgentSkill>): String {
        if (skills.isEmpty()) return ""
        return buildString {
            appendLine("Available skills (progressive disclosure). To load full instructions, the user or you should mention the slash token in the latest user message:")
            skills.forEach { appendLine("- /${it.slug}: ${it.description}") }
        }.trim()
    }

    fun resolveBodies(skills: List<AgentSkill>, userText: String): List<Pair<AgentSkill, String>> {
        val wanted = slashTokens(userText)
        if (wanted.isEmpty()) return emptyList()
        val result = mutableListOf<Pair<AgentSkill, String>>()
        val used = mutableSetOf<String>()
        for (skill in skills) {
            if (skill.slug !in wanted || !used.add(skill.slug)) continue
            if (skill.body.isNotBlank()) result.add(skill to skill.body)
        }
        return result
    }

    fun collectBlock(projectBasePath: String?, userText: String): String {
        val skills = discover(projectBasePath)
        if (skills.isEmpty()) return ""
        val parts = mutableListOf<String>()
        val catalog = formatCatalog(skills)
        if (catalog.isNotEmpty()) parts.add(catalog)
        resolveBodies(skills, userText).forEach { (skill, body) ->
            parts.add("## Skill /${skill.slug}\n$body")
        }
        return parts.joinToString("\n\n")
    }
}
