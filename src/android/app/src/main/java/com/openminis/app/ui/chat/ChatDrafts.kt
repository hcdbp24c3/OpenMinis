package com.openminis.app.ui.chat

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * [T-coding-m10-draft] The rules for keeping what the user typed but did not
 * send, one draft per conversation. No Android types, so all of it is
 * unit-tested on the JVM.
 *
 * Why this exists: the composer text lives only in the conversation's
 * ChatViewModel. That view model is cached by [ChatViewModelStore], but the
 * cache protects only the chat that is ON SCREEN. The moment the user opens
 * Files, Settings, the terminal or any other pushed screen, the chat is an
 * ordinary idle cache entry, and a memory-pressure trim (which Android also
 * sends when the app is merely put in the background), the LRU cap, or the
 * "empty session" cleanup can drop it, text and all. Coming back then builds a
 * fresh view model with an empty composer. The draft is therefore kept here,
 * outside the view model, and put back when a view model for the same
 * conversation is built again.
 */
internal object ChatDrafts {
    /** A longer draft is cut to this many characters when it is stored. */
    const val MAX_CHARS = 20_000

    /** How many conversations may hold a draft at once; the oldest goes first. */
    const val MAX_SESSIONS = 20

    /** A never-sent new chat carries this id prefix until its first message. */
    const val NEW_CHAT_PREFIX = "__new__"

    /** A draft of a never-sent new chat is dropped after this long. */
    const val NEW_CHAT_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    data class Entry(val text: String, val updatedAtMs: Long)

    /** What is actually stored for [text]: "" for nothing worth keeping, else at most [MAX_CHARS]. */
    fun storable(text: String?): String {
        if (text == null || text.isBlank()) return ""
        return if (text.length > MAX_CHARS) text.substring(0, MAX_CHARS) else text
    }

    /**
     * [drafts] with the draft of [key] set to [text]. Blank text removes the
     * entry. Over [MAX_SESSIONS] the least recently written drafts are dropped,
     * never the one just written.
     */
    fun put(drafts: Map<String, Entry>, key: String, text: String?, nowMs: Long): Map<String, Entry> {
        if (key.isEmpty()) return drafts
        val kept = storable(text)
        if (kept.isEmpty()) return remove(drafts, key)
        val out = LinkedHashMap(drafts)
        out[key] = Entry(kept, nowMs)
        return capped(out, key)
    }

    fun remove(drafts: Map<String, Entry>, key: String): Map<String, Entry> {
        if (!drafts.containsKey(key)) return drafts
        val out = LinkedHashMap(drafts)
        out.remove(key)
        return out
    }

    /**
     * A new chat got its real id: its draft moves from [from] to [to]. A draft
     * already stored under [to] wins (it cannot be older than the hand-over),
     * and [from] is dropped either way so it cannot come back in another chat.
     */
    fun carryOver(drafts: Map<String, Entry>, from: String, to: String): Map<String, Entry> {
        if (from == to || from.isEmpty() || to.isEmpty()) return drafts
        val moving = drafts[from] ?: return drafts
        val out = LinkedHashMap(drafts)
        out.remove(from)
        if (!out.containsKey(to)) out[to] = moving
        return capped(out, to)
    }

    /** Drops expired new-chat drafts and anything over the cap. Used once, after loading. */
    fun pruned(drafts: Map<String, Entry>, nowMs: Long): Map<String, Entry> {
        val out = LinkedHashMap<String, Entry>()
        for ((key, entry) in drafts) {
            if (key.isEmpty() || entry.text.isBlank()) continue
            val expired = key.startsWith(NEW_CHAT_PREFIX) && nowMs - entry.updatedAtMs > NEW_CHAT_MAX_AGE_MS
            if (!expired) out[key] = entry
        }
        return capped(out, null)
    }

    private fun capped(drafts: LinkedHashMap<String, Entry>, keep: String?): Map<String, Entry> {
        if (drafts.size <= MAX_SESSIONS) return drafts
        val oldestFirst = drafts.entries.filter { it.key != keep }.sortedBy { it.value.updatedAtMs }.map { it.key }
        var over = drafts.size - MAX_SESSIONS
        for (key in oldestFirst) {
            if (over <= 0) break
            drafts.remove(key)
            over--
        }
        return drafts
    }

    /** One stored value: the write time, a newline, then the text exactly as typed. */
    fun encode(entry: Entry): String = entry.updatedAtMs.toString() + "\n" + entry.text

    /** Tolerant on purpose: a damaged value reads as "no draft", never as a crash. */
    fun decode(stored: String?): Entry? {
        if (stored == null) return null
        val cut = stored.indexOf('\n')
        if (cut <= 0) return null
        val at = stored.substring(0, cut).toLongOrNull() ?: return null
        val text = storable(stored.substring(cut + 1))
        if (text.isEmpty()) return null
        return Entry(text, at)
    }

    /** The keys whose stored value differs between [before] and [after]. */
    fun changedKeys(before: Map<String, Entry>, after: Map<String, Entry>): Set<String> {
        val out = LinkedHashSet<String>()
        for (key in before.keys) if (before[key] != after[key]) out.add(key)
        for (key in after.keys) if (before[key] != after[key]) out.add(key)
        return out
    }
}

/**
 * [T-coding-m10-draft] The drafts of this process, mirrored to their own
 * SharedPreferences file so they also survive the app being killed.
 *
 * Memory is the source of truth and is updated at once; the file is written a
 * moment later, off the main thread, one preference per conversation. Nothing
 * here throws: a draft that cannot be saved must never break the composer.
 */
object ChatDraftStore {
    const val PREFS = "chat_drafts"

    /** Typing rewrites the draft on every key; the file is written this long after the last one. */
    internal const val WRITE_DELAY_MS = 600L

    private val lock = Any()
    private var drafts: Map<String, ChatDrafts.Entry> = emptyMap()
    private var loaded = false
    private val dirty = LinkedHashSet<String>()
    private var flushScheduled = false

    private val writer: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "chat-drafts").apply { isDaemon = true }
        }
    }

    private fun prefs(context: Context?): SharedPreferences? {
        if (context == null) return null
        return try {
            val app: Context? = context.applicationContext
            (app ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
    }

    /** Reads the file once per process. Blocking: call it off the main thread. */
    fun ensureLoaded(context: Context?) {
        synchronized(lock) { if (loaded) return }
        val fromDisk = LinkedHashMap<String, ChatDrafts.Entry>()
        try {
            val all: Map<String, *>? = prefs(context)?.all
            if (all != null) {
                for ((key, value) in all) {
                    val entry = ChatDrafts.decode(value as? String) ?: continue
                    fromDisk[key] = entry
                }
            }
        } catch (_: Throwable) {
            // Unreadable file: start without stored drafts.
        }
        var stale: Set<String> = emptySet()
        synchronized(lock) {
            if (loaded) return
            val pruned = ChatDrafts.pruned(fromDisk, System.currentTimeMillis())
            stale = fromDisk.keys - pruned.keys
            // Anything typed while the file was being read is newer than the file.
            val merged = LinkedHashMap(pruned)
            merged.putAll(drafts)
            drafts = merged
            loaded = true
        }
        if (stale.isNotEmpty()) markDirty(context, stale)
    }

    /** The draft of [key], "" when there is none. Memory only; see [ensureLoaded]. */
    fun get(key: String): String = synchronized(lock) { drafts[key]?.text.orEmpty() }

    /** Sets or (blank [text]) removes the draft of [key]. Cheap; safe on the main thread. */
    fun set(context: Context?, key: String, text: String?) {
        if (key.isEmpty()) return
        update(context) { ChatDrafts.put(it, key, text, System.currentTimeMillis()) }
    }

    /** A new chat got its real id: carry its draft over. */
    fun rename(context: Context?, from: String, to: String) {
        update(context) { ChatDrafts.carryOver(it, from, to) }
    }

    /** The conversation was deleted. */
    fun remove(context: Context?, key: String) {
        if (key.isEmpty()) return
        update(context) { ChatDrafts.remove(it, key) }
        // A delete can run before the file was ever read in this process.
        markDirty(context, setOf(key))
    }

    private fun update(context: Context?, change: (Map<String, ChatDrafts.Entry>) -> Map<String, ChatDrafts.Entry>) {
        val changed: Set<String>
        synchronized(lock) {
            val before = drafts
            val after = try {
                change(before)
            } catch (_: Throwable) {
                before
            }
            if (after === before) return
            changed = ChatDrafts.changedKeys(before, after)
            drafts = after
        }
        if (changed.isNotEmpty()) markDirty(context, changed)
    }

    private fun markDirty(context: Context?, keys: Set<String>) {
        if (context == null) return
        val schedule: Boolean
        synchronized(lock) {
            dirty.addAll(keys)
            schedule = !flushScheduled
            if (schedule) flushScheduled = true
        }
        if (!schedule) return
        try {
            writer.schedule({ flush(context) }, WRITE_DELAY_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            synchronized(lock) { flushScheduled = false }
        }
    }

    private fun flush(context: Context?) {
        val keys: List<String>
        val snapshot: Map<String, ChatDrafts.Entry>
        synchronized(lock) {
            keys = dirty.toList()
            dirty.clear()
            flushScheduled = false
            snapshot = drafts
        }
        if (keys.isEmpty()) return
        try {
            val editor = prefs(context)?.edit() ?: return
            for (key in keys) {
                val entry = snapshot[key]
                if (entry == null) editor.remove(key) else editor.putString(key, ChatDrafts.encode(entry))
            }
            editor.apply()
        } catch (_: Throwable) {
            // The draft is still in memory for this run; only the restart copy is lost.
        }
    }

    /**
     * Ties a view model's composer text to the store: puts a kept draft back
     * (only into an empty composer), then follows every change of [input] -
     * typing, send, /clear, programmatic writes - so no call site has to
     * remember to save. [key] is read on each change because a new chat's id
     * changes when its first message creates the conversation.
     */
    fun bind(context: Context?, scope: CoroutineScope, input: MutableStateFlow<String>, key: () -> String) {
        try {
            scope.launch {
                try {
                    val isLoaded = synchronized(lock) { loaded }
                    if (!isLoaded) withContext(Dispatchers.IO) { ensureLoaded(context) }
                    val kept = get(key())
                    if (kept.isNotEmpty() && input.value.isEmpty()) input.value = kept
                    input.collect { text -> set(context, key(), text) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Never let draft keeping take the composer down.
                }
            }
        } catch (_: Throwable) {
            // No main dispatcher (a plain JVM test building a view model): no drafts.
        }
    }

    /** Test hook: forget everything held in memory. */
    internal fun resetForTest() {
        synchronized(lock) {
            drafts = emptyMap()
            loaded = false
            dirty.clear()
            flushScheduled = false
        }
    }
}
