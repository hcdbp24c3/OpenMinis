package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.agent.PermissionRules
import com.openminis.app.agent.ShellGrants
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
 * Passwords and pasted private keys (with passphrases) are in their own
 * encrypted prefs file, created the same way the Git vault creates its
 * secret store ([EncryptedPrefsFactory.safeCreate]), excluded from backup.
 * A Git Vault key is not copied: the profile points at its entry.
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
    /**
     * Why [save] would refuse [p], in words for the import report
     * (S-N6), or null when it would store. Mirrors [save]'s checks.
     */
    fun saveError(context: Context, p: SshHostProfile): String? {
        SshProfileRules.errors(p).firstOrNull()?.let { return it }
        val current = profiles(context)
        SshProfileRules.nameConflict(current, p)?.let {
            return "another host already uses the name \"${it.name}\""
        }
        if (current.none { it.id == p.id } && current.size >= SshProfileRules.MAX_PROFILES) {
            return "at most ${SshProfileRules.MAX_PROFILES} hosts"
        }
        return null
    }

    fun save(context: Context, p: SshHostProfile): Boolean {
        if (!SshProfileRules.isValid(p)) return false
        val current = profiles(context)
        if (SshProfileRules.nameConflict(current, p) != null) return false
        val prior = current.firstOrNull { it.id == p.id }
        val next = if (prior != null) current.map { if (it.id == p.id) p else it } else current + p
        if (next.size > SshProfileRules.MAX_PROFILES) return false
        prefs(context).edit().putString(KEY_PROFILES, SshProfileRules.encode(next)).apply()
        if (prior != null) {
            val endpointChanged = prior.host != p.host || prior.port != p.port || prior.user != p.user
            val loginChanged = prior.auth != p.auth || prior.vaultKeyId != p.vaultKeyId
            if (endpointChanged || loginChanged || prior.jumpHostId != p.jumpHostId) {
                // Trust and approvals were given for the OLD endpoint/login:
                // they do not carry to the new one (audit S-C3/S-C5). The
                // saved credential itself is kept — the import preview /
                // editor warns that it will be sent to the new endpoint.
                // Hosts that jump THROUGH this one lose theirs too: their
                // chain just changed under the approval.
                val affected = listOf(p) + transitiveDependents(next, p.id)
                for (host in affected) {
                    ShellGrants.clearForKeyPrefix(context, "ssh:" + host.id + ":")
                    PermissionRules.clearSessionGrantsForScopePrefix("ssh:" + host.id + ":")
                    clearLastTest(context, host.id)
                }
                SshRunner.invalidateControlMasters(context, listOf(prior, p) + affected)
                if (endpointChanged && next.none {
                        it.id != p.id && it.host.equals(prior.host, ignoreCase = true) && it.port == prior.port
                    }
                ) {
                    SshKnownHosts.forget(context, prior.host, prior.port)
                }
                SshRunner.purgeLegacySandboxFiles(context)
            }
        }
        bump()
        return true
    }

    /** Every host whose jump chain passes through [id], transitively. */
    internal fun transitiveDependents(hosts: List<SshHostProfile>, id: String): List<SshHostProfile> {
        val out = ArrayList<SshHostProfile>()
        val seen = HashSet<String>()
        var frontier = listOf(id)
        while (frontier.isNotEmpty()) {
            val next = ArrayList<String>()
            for (host in hosts) {
                if (host.jumpHostId in frontier && host.id != id && seen.add(host.id)) {
                    out.add(host)
                    next.add(host.id)
                }
            }
            frontier = next
        }
        return out
    }

    /** Drop the persisted last-test snapshot of one host. */
    fun clearLastTest(context: Context, id: String) {
        prefs(context).edit().remove(lastTestKey(id)).apply()
    }

    /**
     * Forget the pinned key for [profile]'s endpoint. Pins are per
     * host:port, so every profile sharing the endpoint loses trust,
     * grants and its last test; pooled connections are terminated
     * (audit S-C5/S-T8). Returns the affected profile names.
     */
    fun forgetHostKey(context: Context, profile: SshHostProfile): List<String> {
        val affected = profiles(context).filter {
            it.host.equals(profile.host, ignoreCase = true) && it.port == profile.port
        }
        SshKnownHosts.forget(context, profile.host, profile.port)
        // Dependents jumping through a forgotten hop lose their grants and
        // last test too: their chain is untrusted until it is re-approved.
        val all = profiles(context)
        val reset = affected + affected.flatMap { transitiveDependents(all, it.id) }
            .distinctBy { it.id }
        for (p in reset) {
            ShellGrants.clearForKeyPrefix(context, "ssh:" + p.id + ":")
            PermissionRules.clearSessionGrantsForScopePrefix("ssh:" + p.id + ":")
            clearLastTest(context, p.id)
        }
        SshRunner.invalidateControlMasters(context, reset.ifEmpty { listOf(profile) })
        // No persistent known_hosts projection exists any more (each run
        // binds its own copy); purge any pre-S-T10 leftovers instead.
        SshRunner.purgeLegacySandboxFiles(context)
        bump()
        return affected.map { it.name }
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
        data class Deleted(
            val jobRecordsRemoved: Int,
            /** Job ids whose records were removed (remote dirs may remain). */
            val jobIds: List<String> = emptyList(),
            /** Approval-grant keys removed for this host. */
            val grantKeysRemoved: Int = 0,
        ) : DeleteResult()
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
        secrets(context).edit().remove(passwordKey(id)).remove(privateKeyKey(id)).remove(keyPassphraseKey(id)).apply()
        // Conversations on this host go back to the local sandbox, and their
        // remembered remote directories for it are dropped.
        SshEnvironment.forgetProfile(context, id)
        val jobIds = SshJobs.forHost(context, id).map { it.id }
        val jobsRemoved = SshJobs.removeForHost(context, id)
        if (!plan.pinStillUsed) SshKnownHosts.forget(context, target.host, target.port)
        // Grants, session remembers, pooled connections and the sandbox
        // known_hosts projection go too (audit S-T5/S-C5). Remote job
        // directories are the caller's best-effort step before delete;
        // whatever remains is reported from [jobIds], never hidden.
        val grantsRemoved = ShellGrants.clearForKeyPrefix(context, "ssh:$id:")
        PermissionRules.clearSessionGrantsForScopePrefix("ssh:$id:")
        SshRunner.invalidateControlMasters(context, listOf(target))
        SshRunner.deleteKeyFile(context, id)
        SshRunner.purgeLegacySandboxFiles(context)
        deleteJournals(context, id)
        bump()
        return DeleteResult.Deleted(jobsRemoved, jobIds, grantsRemoved)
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
        // A pooled connection authenticated with the old password must not
        // be reused - for this host or any host jumping through it. (The
        // chain-keyed socket name also changes with the credential; this
        // closes the old master instead of leaving it unreachable.)
        val hosts = profiles(context)
        val affected = hosts.filter { it.id == id } + transitiveDependents(hosts, id)
        if (affected.isNotEmpty()) SshRunner.invalidateControlMasters(context, affected)
        bump()
    }

    fun hasPassword(context: Context, id: String): Boolean = passwordFor(context, id).isNotEmpty()

    // ------------------------------------------------------- pasted key

    private fun privateKeyKey(id: String) = "privatekey_$id"
    private fun keyPassphraseKey(id: String) = "keypass_$id"

    /**
     * Store (or with an empty [key], remove) the private key pasted for
     * this host, with its [passphrase] (empty = none, or unchanged key
     * with a new passphrase when [key] is null). Encrypted at rest like
     * the password; never exported, never shown back in the editor.
     * A pooled connection authenticated with the old key must not be
     * reused, here or through a jump chain.
     */
    fun setPastedKey(context: Context, id: String, key: String?, passphrase: String?) {
        val store = secrets(context)
        val edit = store.edit()
        if (key != null) {
            if (key.isEmpty()) edit.remove(privateKeyKey(id)) else edit.putString(privateKeyKey(id), key)
        }
        if (passphrase != null) {
            if (passphrase.isEmpty()) edit.remove(keyPassphraseKey(id))
            else edit.putString(keyPassphraseKey(id), passphrase)
        }
        edit.apply()
        val hosts = profiles(context)
        val affected = hosts.filter { it.id == id } + transitiveDependents(hosts, id)
        if (affected.isNotEmpty()) SshRunner.invalidateControlMasters(context, affected)
        bump()
    }

    fun hasPastedKey(context: Context, id: String): Boolean = pastedKeyFor(context, id).isNotEmpty()

    internal fun pastedKeyFor(context: Context, id: String): String =
        secrets(context).getString(privateKeyKey(id), null).orEmpty()

    internal fun pastedPassphraseFor(context: Context, id: String): String =
        secrets(context).getString(keyPassphraseKey(id), null).orEmpty()

    internal fun passwordFor(context: Context, id: String): String =
        secrets(context).getString(passwordKey(id), null).orEmpty()

    /** Git Vault SSH keys that have key material, for the profile editor. */
    fun vaultKeys(context: Context): List<GitVaultEntry> =
        GitVault.entries(context).filter { it.kind == GitVaultKind.SSH_KEY && GitVault.hasSecret(context, it.id) }

    /** Optional ControlMaster reuse. Off by default: see NOTES (unix sockets under PRoot are unverified). */
    fun reuseConnections(context: Context): Boolean = prefs(context).getBoolean(KEY_REUSE, false)

    fun setReuseConnections(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REUSE, enabled).apply()
        if (!enabled) {
            // Turning reuse off ends the pooled connections it created.
            SshRunner.invalidateControlMasters(context, profiles(context))
        }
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
