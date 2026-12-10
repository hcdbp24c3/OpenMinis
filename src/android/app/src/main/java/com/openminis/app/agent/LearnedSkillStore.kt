package com.openminis.app.agent

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [T-coding-m13-learn] File work behind the skills the agent writes itself.
 *
 * Two directories:
 *  - [skillsDir] is the app's global skills directory (`minis-global/skills`,
 *    which the sandbox sees as `/var/minis/skills`). A skill is
 *    `<id>/SKILL.md` there, exactly like an installed one, so everything that
 *    already lists, mounts, exports or reads skills keeps working.
 *  - [metaRoot] is a sibling that is NOT mounted into the sandbox. Per skill it
 *    holds `meta.json` (who wrote it, when, how often it was used, and the hash
 *    of the SKILL.md this store last wrote) and `history/` with earlier
 *    versions. Keeping it outside the mount means a shell command cannot mark a
 *    skill as "written by the agent" or erase the copy a restore relies on.
 *
 * What counts as the agent's own skill: one with `meta.json` of origin "agent"
 * whose SKILL.md still has the recorded hash. A skill the user installed, wrote
 * or edited somewhere else fails that test, and changing it then needs the
 * explicit approval flag (see [patch] and [create]).
 *
 * Every write keeps the version it replaces. Nothing here needs Android.
 */
class LearnedSkillStore(
    private val skillsDir: File,
    private val metaRoot: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    data class Meta(
        val origin: String,
        val createdAt: Long,
        val updatedAt: Long,
        val revisions: Int,
        val useCount: Int,
        val lastUsedAt: Long,
        val contentHash: String,
        val source: String,
    )

    data class Entry(
        val id: String,
        val name: String,
        val description: String,
        val meta: Meta?,
        /** True when this is a skill the agent wrote and nobody changed it elsewhere since. */
        val learned: Boolean,
        /** True when the SKILL.md no longer matches what this store last wrote. */
        val changedElsewhere: Boolean,
        val historyCount: Int,
    )

    data class Outcome(val ok: Boolean, val message: String, val id: String? = null, val content: String? = null)

    // ------------------------------------------------------------ confinement

    /**
     * The directory of skill [id] inside [skillsDir], or null when [id] is not a
     * plain directory name, resolves outside the skills directory, or is a
     * symbolic link. This is the only way a path is built in this class.
     */
    fun confinedDir(id: String): File? {
        if (LearnedSkillRules.existingIdError(id) != null) return null
        return try {
            val root = skillsDir.canonicalFile
            val dir = File(skillsDir, id)
            if (isSymlink(dir)) return null
            val canon = dir.canonicalFile
            val parent: File? = canon.parentFile
            if (parent == null || parent != root || canon.name != id) null else dir
        } catch (_: Exception) {
            null
        }
    }

    /** `SKILL.md` of a confined skill directory, or null when it is a link or not a regular file. */
    private fun skillFile(dir: File): File? {
        val file = File(dir, SKILL_FILE)
        if (isSymlink(file)) return null
        if (file.exists() && !file.isFile) return null
        return file
    }

    private fun isSymlink(file: File): Boolean = try {
        Files.isSymbolicLink(file.toPath())
    } catch (_: Exception) {
        true
    }

    private fun metaDir(id: String): File = File(metaRoot, id)
    private fun metaFile(id: String): File = File(metaDir(id), "meta.json")
    private fun historyDir(id: String): File = File(metaDir(id), "history")

    // ------------------------------------------------------------------ read

    fun exists(id: String): Boolean {
        val dir = confinedDir(id) ?: return false
        val file = skillFile(dir) ?: return false
        return file.isFile
    }

    /** The SKILL.md of [id], or null when there is none (or it cannot be read safely). */
    fun read(id: String): String? {
        val dir = confinedDir(id) ?: return null
        val file = skillFile(dir) ?: return null
        if (!file.isFile || file.length() > MAX_READ_BYTES) return null
        return try {
            file.readText()
        } catch (_: Exception) {
            null
        }
    }

    fun meta(id: String): Meta? {
        if (LearnedSkillRules.existingIdError(id) != null) return null
        val file = metaFile(id)
        if (!file.isFile) return null
        return try {
            val o = JSONObject(file.readText())
            Meta(
                origin = o.optString("origin", LearnedSkillRules.ORIGIN_USER),
                createdAt = o.optLong("createdAt", 0L),
                updatedAt = o.optLong("updatedAt", 0L),
                revisions = o.optInt("revisions", 0),
                useCount = o.optInt("useCount", 0),
                lastUsedAt = o.optLong("lastUsedAt", 0L),
                contentHash = o.optString("contentHash", ""),
                source = o.optString("source", ""),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun writeMeta(id: String, meta: Meta) {
        val o = JSONObject()
        o.put("origin", meta.origin)
        o.put("createdAt", meta.createdAt)
        o.put("updatedAt", meta.updatedAt)
        o.put("revisions", meta.revisions)
        o.put("useCount", meta.useCount)
        o.put("lastUsedAt", meta.lastUsedAt)
        o.put("contentHash", meta.contentHash)
        o.put("source", meta.source)
        writeAtomic(metaFile(id), o.toString())
    }

    /** True when [id] is a skill the agent wrote and its SKILL.md is still what this store wrote. */
    fun isLearned(id: String): Boolean {
        val m = meta(id) ?: return false
        if (m.origin != LearnedSkillRules.ORIGIN_AGENT) return false
        val text = read(id) ?: return false
        return m.contentHash == hash(text)
    }

    /** Every skill directory with a SKILL.md, sorted by id. */
    fun list(): List<Entry> {
        val dirs = skillsDir.listFiles() ?: return emptyList()
        val out = ArrayList<Entry>()
        for (d in dirs.sortedBy { it.name }) {
            if (!d.isDirectory) continue
            val entry = entry(d.name) ?: continue
            out.add(entry)
        }
        return out
    }

    fun entry(id: String): Entry? {
        val text = read(id) ?: return null
        val split = LearnedSkillRules.split(text)
        val name = split?.let { LearnedSkillRules.frontValue(it.front, "name") }?.takeIf { it.isNotBlank() } ?: id
        val description = split?.let { LearnedSkillRules.frontValue(it.front, "description") } ?: ""
        val m = meta(id)
        val same = m != null && m.contentHash == hash(text)
        return Entry(
            id = id,
            name = name,
            description = description,
            meta = m,
            learned = m != null && m.origin == LearnedSkillRules.ORIGIN_AGENT && same,
            changedElsewhere = m != null && !same,
            historyCount = historyFiles(id).size,
        )
    }

    /** Skills that have a record here: written by the agent, or changed by it with approval. */
    fun tracked(): List<Entry> = list().filter { it.meta != null }

    fun learnedCount(): Int = list().count { it.meta?.origin == LearnedSkillRules.ORIGIN_AGENT }

    // ----------------------------------------------------------------- write

    /**
     * Writes a new skill. An existing skill of that name is replaced only when
     * [approvedOverwrite] is set (the caller's promise that the user agreed);
     * the replaced version is kept.
     */
    fun create(
        name: String?,
        description: String?,
        body: String?,
        source: String,
        approvedOverwrite: Boolean,
    ): Outcome {
        LearnedSkillRules.nameError(name)?.let { return Outcome(false, it) }
        LearnedSkillRules.descriptionError(description)?.let { return Outcome(false, it) }
        LearnedSkillRules.bodyError(body)?.let { return Outcome(false, it) }
        val id = name ?: ""
        val desc = (description ?: "").trim()
        val text = (body ?: "").trim()
        secretError(desc + "\n" + text)?.let { return Outcome(false, it) }
        val dir = confinedDir(id) ?: return Outcome(false, "Error: '$id' cannot be used as a skill directory.")
        val file = skillFile(dir) ?: return Outcome(false, "Error: the SKILL.md of '$id' is not a regular file; refusing to write through it.")

        val existing = if (file.isFile) read(id) else null
        if (file.isFile && existing == null) {
            return Outcome(false, "Error: the existing SKILL.md of '$id' cannot be read; refusing to replace it.")
        }
        if (existing != null && !approvedOverwrite) {
            val mine = isLearned(id)
            return Outcome(
                false,
                if (mine) {
                    "Refused: skill '$id' already exists and you wrote it. Use action \"patch\" to refine it. " +
                        "To replace it entirely, ask the user first and then pass user_approved_overwrite=true."
                } else {
                    "Refused: a skill named '$id' already exists and was not written by you (or was changed since). " +
                        "Pick another name, or ask the user whether to replace it and only then pass user_approved_overwrite=true."
                },
            )
        }
        if (existing == null && learnedCount() >= LearnedSkillRules.MAX_LEARNED_SKILLS) {
            return Outcome(
                false,
                "Refused: there are already ${LearnedSkillRules.MAX_LEARNED_SKILLS} learned skills. " +
                    "Patch an existing one that covers this, or ask the user to remove unused ones in Settings > Tools > Self-learning.",
            )
        }

        val now = clock()
        val old = meta(id)
        val day = day(now)
        val content = LearnedSkillRules.compose(
            name = id,
            description = desc,
            body = text,
            version = "1.0.0",
            createdDay = day,
            updatedDay = day,
        )
        return try {
            // A record left behind by a skill of this name that was deleted must
            // not lend its history to the new one.
            if (existing != null) keepVersion(id, existing) else forget(id)
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                return Outcome(false, "Error: the skill directory could not be created.")
            }
            writeAtomic(file, content)
            writeMeta(
                id,
                Meta(
                    origin = LearnedSkillRules.ORIGIN_AGENT,
                    createdAt = now,
                    updatedAt = now,
                    revisions = if (existing != null) (old?.revisions ?: 0) + 1 else 0,
                    useCount = 0,
                    lastUsedAt = 0L,
                    contentHash = hash(content),
                    source = source.take(SOURCE_MAX),
                ),
            )
            Outcome(
                true,
                if (existing != null) {
                    "Replaced skill '$id' (the previous version is kept and the user can restore it)."
                } else {
                    "Saved skill '$id' at /var/minis/skills/$id/SKILL.md. It is listed to you in later conversations."
                },
                id,
                content,
            )
        } catch (e: Exception) {
            Outcome(false, "Error: the skill could not be written (${e.javaClass.simpleName}).")
        }
    }

    /**
     * Changes an existing skill: a targeted [oldString] → [newString] edit of
     * the body, or a whole new [newBody], and optionally a new one-line
     * [newDescription]. The frontmatter is otherwise left as it was. A skill
     * that is not the agent's own needs [approvedOverwrite].
     */
    fun patch(
        id: String?,
        oldString: String?,
        newString: String?,
        newBody: String?,
        newDescription: String?,
        replaceAll: Boolean,
        approvedOverwrite: Boolean,
    ): Outcome {
        LearnedSkillRules.existingIdError(id)?.let { return Outcome(false, it) }
        val skillId = id ?: ""
        val dir = confinedDir(skillId) ?: return Outcome(false, "Error: '$skillId' is not a skill directory.")
        val file = skillFile(dir) ?: return Outcome(false, "Error: the SKILL.md of '$skillId' is not a regular file; refusing to write through it.")
        val current = read(skillId) ?: return Outcome(false, "Error: there is no skill named '$skillId'. Use action \"list\" to see the names.")
        val mine = isLearned(skillId)
        if (!mine && !approvedOverwrite) {
            return Outcome(
                false,
                "Refused: skill '$skillId' was not written by you (the user wrote or installed it, or changed it since). " +
                    "Tell the user what you would change and why; pass user_approved_overwrite=true only after they agree.",
            )
        }
        val split = LearnedSkillRules.split(current)
            ?: return Outcome(false, "Error: the SKILL.md of '$skillId' has no frontmatter block; fix it with file_edit instead.")

        val hasEdit = !oldString.isNullOrEmpty()
        val hasBody = !newBody.isNullOrBlank()
        val hasDescription = !newDescription.isNullOrBlank()
        if (hasEdit && hasBody) {
            return Outcome(false, "Error: pass either old_string/new_string (targeted edit) or content (full rewrite), not both.")
        }
        if (!hasEdit && !hasBody && !hasDescription) {
            return Outcome(false, "Error: nothing to change. Pass old_string and new_string, or content, or description.")
        }

        var body = split.body
        if (hasEdit) {
            val replaced = LearnedSkillRules.replaceIn(body, oldString ?: "", newString ?: "", replaceAll)
            val text = replaced.text ?: return Outcome(false, replaced.error ?: "Error: the edit could not be applied.")
            body = text
        } else if (hasBody) {
            body = (newBody ?: "").trim()
        }
        if (hasEdit || hasBody) {
            LearnedSkillRules.bodyError(body)?.let { return Outcome(false, it) }
        }
        var front = split.front
        var description = ""
        if (hasDescription) {
            LearnedSkillRules.descriptionError(newDescription)?.let { return Outcome(false, it) }
            description = (newDescription ?: "").trim()
            front = LearnedSkillRules.setFrontValue(front, "description", description)
        }
        secretError(description + "\n" + body)?.let { return Outcome(false, it) }

        val now = clock()
        val version = LearnedSkillRules.frontValue(front, "version")
        if (version != null) front = LearnedSkillRules.setFrontValue(front, "version", LearnedSkillRules.bumpVersion(version))
        front = LearnedSkillRules.setFrontValue(front, "updated", day(now))
        val content = LearnedSkillRules.join(front, body)
        if (content == current) return Outcome(false, "Error: the change leaves the skill identical.")

        val old = meta(skillId)
        return try {
            keepVersion(skillId, current)
            writeAtomic(file, content)
            writeMeta(
                skillId,
                Meta(
                    origin = old?.origin ?: LearnedSkillRules.ORIGIN_USER,
                    createdAt = old?.createdAt ?: now,
                    updatedAt = now,
                    revisions = (old?.revisions ?: 0) + 1,
                    useCount = old?.useCount ?: 0,
                    lastUsedAt = old?.lastUsedAt ?: 0L,
                    contentHash = hash(content),
                    source = old?.source ?: "",
                ),
            )
            Outcome(true, "Patched skill '$skillId'. The previous version is kept and the user can restore it.", skillId, content)
        } catch (e: Exception) {
            Outcome(false, "Error: the skill could not be written (${e.javaClass.simpleName}).")
        }
    }

    /**
     * The user's own edit of a tracked skill, from the Learned skills screen:
     * the whole SKILL.md is replaced by [content]. The previous version is kept
     * and the skill stays the agent's to patch.
     */
    fun saveUserEdit(id: String, content: String): Outcome {
        val dir = confinedDir(id) ?: return Outcome(false, "This skill cannot be edited here.")
        val file = skillFile(dir) ?: return Outcome(false, "This skill cannot be edited here.")
        val current = read(id) ?: return Outcome(false, "The skill no longer exists.")
        val split = LearnedSkillRules.split(content) ?: return Outcome(false, "The text must start with a --- frontmatter block.")
        if (LearnedSkillRules.frontValue(split.front, "name").isNullOrBlank()) {
            return Outcome(false, "The frontmatter needs a name: line.")
        }
        if (content.length > LearnedSkillRules.BODY_MAX + 2_000) return Outcome(false, "The skill is too long.")
        if (content == current) return Outcome(true, "Nothing changed.", id, content)
        val now = clock()
        val old = meta(id)
        return try {
            keepVersion(id, current)
            writeAtomic(file, content)
            writeMeta(
                id,
                Meta(
                    origin = old?.origin ?: LearnedSkillRules.ORIGIN_USER,
                    createdAt = old?.createdAt ?: now,
                    updatedAt = now,
                    revisions = (old?.revisions ?: 0) + 1,
                    useCount = old?.useCount ?: 0,
                    lastUsedAt = old?.lastUsedAt ?: 0L,
                    contentHash = hash(content),
                    source = old?.source ?: "",
                ),
            )
            Outcome(true, "Saved.", id, content)
        } catch (_: Exception) {
            Outcome(false, "The skill could not be written.")
        }
    }

    // --------------------------------------------------------------- history

    private fun historyFiles(id: String): List<File> {
        if (LearnedSkillRules.existingIdError(id) != null) return emptyList()
        val files = historyDir(id).listFiles() ?: return emptyList()
        return files.filter { it.isFile && it.name.endsWith(".md") }.sortedBy { it.name }
    }

    fun historyCount(id: String): Int = historyFiles(id).size

    /** The newest kept version of [id], or null when there is none. */
    fun previousVersion(id: String): String? {
        val newest = historyFiles(id).lastOrNull() ?: return null
        return try {
            newest.readText()
        } catch (_: Exception) {
            null
        }
    }

    private fun keepVersion(id: String, content: String) {
        val dir = historyDir(id)
        dir.mkdirs()
        val files = historyFiles(id)
        val last = files.lastOrNull()?.name?.removeSuffix(".md")?.toLongOrNull() ?: 0L
        val next = String.format(Locale.US, "%08d", last + 1)
        writeAtomic(File(dir, "$next.md"), content)
        val all = historyFiles(id)
        val extra = all.size - LearnedSkillRules.HISTORY_KEEP
        if (extra > 0) for (f in all.take(extra)) f.delete()
    }

    /**
     * Swaps the skill with its newest kept version: the previous text becomes
     * the skill and the current text takes its place in the history, so doing
     * it twice returns to where it started.
     */
    fun restorePrevious(id: String): Outcome {
        val dir = confinedDir(id) ?: return Outcome(false, "This skill cannot be restored.")
        val file = skillFile(dir) ?: return Outcome(false, "This skill cannot be restored.")
        val newest = historyFiles(id).lastOrNull() ?: return Outcome(false, "There is no earlier version of this skill.")
        val current = read(id) ?: return Outcome(false, "The skill no longer exists.")
        return try {
            val previous = newest.readText()
            writeAtomic(file, previous)
            writeAtomic(newest, current)
            val old = meta(id)
            val now = clock()
            writeMeta(
                id,
                Meta(
                    origin = old?.origin ?: LearnedSkillRules.ORIGIN_USER,
                    createdAt = old?.createdAt ?: now,
                    updatedAt = now,
                    revisions = old?.revisions ?: 0,
                    useCount = old?.useCount ?: 0,
                    lastUsedAt = old?.lastUsedAt ?: 0L,
                    contentHash = hash(previous),
                    source = old?.source ?: "",
                ),
            )
            Outcome(true, "Restored the previous version.", id, previous)
        } catch (_: Exception) {
            Outcome(false, "The previous version could not be restored.")
        }
    }

    // ----------------------------------------------------------------- usage

    /** Counts one use of a tracked skill. Untracked skills are ignored. */
    fun recordUse(id: String) {
        val m = meta(id) ?: return
        try {
            writeMeta(id, m.copy(useCount = m.useCount + 1, lastUsedAt = clock()))
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- remove

    /** Removes this store's record and history of [id]. The skill directory is not touched. */
    fun forget(id: String) {
        if (LearnedSkillRules.existingIdError(id) != null) return
        try {
            metaDir(id).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    /** Deletes a skill's directory and its record. Returns false when [id] is not a confined skill. */
    fun delete(id: String): Boolean {
        val dir = confinedDir(id) ?: return false
        return try {
            if (dir.exists()) dir.deleteRecursively()
            forget(id)
            !dir.exists()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Drops records whose skill is gone (deleted from the Skills screen or with
     * `rm -rf`). Does nothing when the skills directory itself is missing, so an
     * unmounted or half-restored storage cannot wipe the history.
     */
    fun pruneOrphans(): Int {
        if (!skillsDir.isDirectory) return 0
        val dirs = metaRoot.listFiles() ?: return 0
        var removed = 0
        for (d in dirs) {
            if (!d.isDirectory) continue
            if (!exists(d.name)) {
                d.deleteRecursively()
                removed++
            }
        }
        return removed
    }

    // --------------------------------------------------------------- helpers

    private fun secretError(text: String): String? {
        val kind = LearnedSkillRules.secretFinding(text) ?: return null
        return "Refused: the text appears to contain $kind. Skills are shared with every conversation; " +
            "refer to the environment variable that holds the secret instead and try again."
    }

    private fun writeAtomic(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val tmp = File(parent, "." + target.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(target)) {
            target.writeText(content)
            tmp.delete()
        }
    }

    companion object {
        const val SKILL_FILE = "SKILL.md"

        /** A SKILL.md larger than this is not read by this store. */
        const val MAX_READ_BYTES = 512L * 1024

        const val SOURCE_MAX = 400

        fun hash(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
            return sb.toString()
        }

        fun day(millis: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(millis))
    }
}
