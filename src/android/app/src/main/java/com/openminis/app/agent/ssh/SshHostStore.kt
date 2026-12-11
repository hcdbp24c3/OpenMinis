package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.data.gitvault.GitVault
import com.openminis.app.data.gitvault.GitVaultEntry
import com.openminis.app.data.gitvault.GitVaultKind
import com.openminis.app.util.EncryptedPrefsFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [T-coding-m15-ssh] Saved SSH hosts.
 *
 * Profiles (no secrets) are one JSON string in plain prefs `ssh_hosts`.
 * Passwords are in their own encrypted prefs file, created the same way the Git
 * vault creates its secret store ([EncryptedPrefsFactory.safeCreate]). Keys are
 * not copied: a profile points at a Git Vault SSH key entry.
 */
object SshHostStore {
    private const val PREFS = "ssh_hosts"
    private const val SECRETS = "ssh_hosts_secrets"
    private const val KEY_PROFILES = "profiles"
    private const val KEY_REUSE = "reuse_connections"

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

    /** Insert or replace by id. Returns false (and stores nothing) when [p] is not valid. */
    fun save(context: Context, p: SshHostProfile): Boolean {
        if (!SshProfileRules.isValid(p)) return false
        val current = profiles(context)
        val next = if (current.any { it.id == p.id }) current.map { if (it.id == p.id) p else it } else current + p
        if (next.size > SshProfileRules.MAX_PROFILES) return false
        prefs(context).edit().putString(KEY_PROFILES, SshProfileRules.encode(next)).apply()
        bump()
        return true
    }

    fun delete(context: Context, id: String) {
        val next = profiles(context).filter { it.id != id }
        prefs(context).edit().putString(KEY_PROFILES, SshProfileRules.encode(next)).apply()
        secrets(context).edit().remove(passwordKey(id)).apply()
        bump()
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
}
