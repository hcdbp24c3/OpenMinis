package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.data.gitvault.GitVault
import com.openminis.app.data.gitvault.GitVaultEntry
import com.openminis.app.data.gitvault.GitVaultKind
import com.openminis.app.util.EncryptedPrefsFactory
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [T-coding-m15-ssh] Saved SSH hosts.
 *
 * Profiles (no secrets) are one JSON string in plain prefs `ssh_hosts`.
 * Passwords are in their own encrypted prefs file, created the same way the Git
 * vault creates its secret store ([EncryptedPrefsFactory.safeCreate]). Keys are
 * not copied: a profile points at a Git Vault SSH key entry.
 *
 * Names are unique ([SshProfileRules.nameConflict]): a save that would give
 * two hosts one name stores nothing. Deleting a host cascades to everything
 * that referenced it (dsh-ssh 0.6.4): conversation environment selections and
 * remote directories, detached-job records, the pinned host key (unless
 * another profile uses the same address), the undo journal, the key copy in
 * the sandbox and the saved password. Remote files are never touched, and a
 * job still running on the host is not killed — its record is gone, so the
 * delete dialog says so. A host another host jumps through cannot be deleted
 * until the dependent's jump host is changed.
 */
object SshHostStore {
    private const val PREFS = "ssh_hosts"
    private const val SECRETS = "ssh_hosts_secrets"
    private const val KEY_PROFILES = "profiles"
    private const val KEY_REUSE = "reuse_connections"
    private const val KEY_LAST_TEST = "last_test"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun secrets(context: Context) =
        EncryptedPrefsFactory.safeCreate(context.applicationContext, SECRETS)

    private val _version = MutableStateFlow(0)

    /** Bumped on every change, so the UI can re-read. */
    val version: StateFlow<Int> get() = _version

    private fun bump() {
        _version.value = _version.value + 1
    }

    fun profiles(context: Context): List<SshHostProfile> =
        SshProfileRules.decode(prefs(context).getString(KEY_PROFILES, null))

    fun profile(context: Context, id: String?): SshHostProfile? {
        if (id.isNullOrEmpty()) return null
        return profiles(context).firstOrNull { it.id == id }
    }

    /**
     * Insert or replace by id. Returns false (and stores nothing) when [p] is
     * not valid, when another host already uses its name, or past the cap.
     */
    fun save(context: Context, p: SshHostProfile): Boolean {
        if (!SshProfileRules.isValid(p)) return false
        val current = profiles(context)
        if (SshProfileRules.nameConflict(current, p) != null) return false
        val next = if (current.any { it.id == p.id }) current.map { if (it.id == p.id) p else it } else current + p
        if (next.size > SshProfileRules.MAX_PROFILES) return false
        prefs(context).edit().putString(KEY_PROFILES, SshProfileRules.encode(next)).apply()
        bump()
        return true
    }

    // --------------------------------------------------------------- delete

    /** What deleting [id] would do, decided purely so it is unit-tested. */
    data class Cascade(
        /** Names of hosts that jump through this one; non-empty = refuse. */
        val blockedBy: List<String>,
        /** Another profile uses the same host:port, so the pin stays. */
        val pinStillUsed: Boolean,
    )

    fun cascadePlan(hosts: List<SshHostProfile>, id: String): Cascade {
        val target = hosts.firstOrNull { it.id == id }
        return Cascade(
            blockedBy = SshHostResolver.dependents(hosts, id).map { it.name },
            pinStillUsed = target != null && hosts.any {
                it.id != id && it.host.equals(target.host, ignoreCase = true) && it.port == target.port
            },
        )
    }

    sealed class DeleteResult {
        data class Deleted(val jobRecordsRemoved: Int) : DeleteResult()
        data class Blocked(val dependents: List<String>) : DeleteResult()
        object NotFound : DeleteResult()
    }

    fun delete(context: Context, id: String): DeleteResult {
        val current = profiles(context)
        val target = current.firstOrNull { it.id == id } ?: return DeleteResult.NotFound
        val plan = cascadePlan(current, id)
        if (plan.blockedBy.isNotEmpty()) return DeleteResult.Blocked(plan.blockedBy)
        val next = current.filter { it.id != id }
        prefs(context).edit()
            .putString(KEY_PROFILES, SshProfileRules.encode(next))
            .remove(lastTestKey(id))
            .apply()
        secrets(context).edit().remove(passwordKey(id)).apply()
        // Conversations on this host go back to the local sandbox, and their
        // remembered remote directories for it are dropped.
        SshEnvironment.forgetProfile(context, id)
        val jobsRemoved = SshJobs.removeForHost(context, id)
        if (!plan.pinStillUsed) SshKnownHosts.forget(context, target.host, target.port)
        SshRunner.deleteKeyFile(context, id)
        deleteJournals(context, id)
        bump()
        return DeleteResult.Deleted(jobsRemoved)
    }

    /** Undo journals of every conversation on this host (cacheDir/file_journal_ssh, suffix __id). */
    private fun deleteJournals(context: Context, profileId: String) {
        try {
            val root = File(context.cacheDir, "file_journal_ssh")
            root.listFiles()?.forEach { dir ->
                if (dir.name.endsWith("__" + profileId)) dir.deleteRecursively()
            }
        } catch (_: Exception) {
            // Best effort, like the journal itself.
        }
    }

    private fun passwordKey(id: String) = "password_$id"

    fun setPassword(context: Context, id: String, value: String) {
        val store = secrets(context)
        if (value.isEmpty()) store.edit().remove(passwordKey(id)).apply()
        else store.edit().putString(passwordKey(id), value).apply()
        bump()
    }

    fun hasPassword(context: Context, id: String): Boolean = passwordFor(context, id).isNotEmpty()

    internal fun passwordFor(context: Context, id: String): String =
        secrets(context).getString(passwordKey(id), null).orEmpty()

    /** Git Vault SSH keys that have key material, for the profile editor. */
    fun vaultKeys(context: Context): List<GitVaultEntry> =
        GitVault.entries(context).filter { it.kind == GitVaultKind.SSH_KEY && GitVault.hasSecret(context, it.id) }

    /** Optional ControlMaster reuse. Off by default: see NOTES (unix sockets under PRoot are unverified). */
    fun reuseConnections(context: Context): Boolean = prefs(context).getBoolean(KEY_REUSE, false)

    fun setReuseConnections(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REUSE, enabled).apply()
        bump()
    }

    // ------------------------------------------------------------ last test

    /** The persisted health snapshot of one host (dsh-ssh's host card). */
    data class LastTest(val at: Long, val ok: Boolean, val millis: Long, val system: String)

    private fun lastTestKey(id: String) = KEY_LAST_TEST + "|" + id

    fun recordTest(context: Context, id: String, ok: Boolean, millis: Long, system: String) {
        val value = listOf(
            System.currentTimeMillis().toString(),
            if (ok) "1" else "0",
            millis.toString(),
            system.replace('\n', ' ').take(60),
        ).joinToString("|")
        prefs(context).edit().putString(lastTestKey(id), value).apply()
        bump()
    }

    fun lastTest(context: Context, id: String): LastTest? {
        val raw = prefs(context).getString(lastTestKey(id), null) ?: return null
        val parts = raw.split("|", limit = 4)
        if (parts.size < 3) return null
        return LastTest(
            at = parts[0].toLongOrNull() ?: return null,
            ok = parts[1] == "1",
            millis = parts[2].toLongOrNull() ?: 0L,
            system = parts.getOrElse(3) { "" },
        )
    }
}
