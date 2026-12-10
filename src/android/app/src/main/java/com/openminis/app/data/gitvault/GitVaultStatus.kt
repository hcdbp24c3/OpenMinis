package com.openminis.app.data.gitvault

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * [T-coding-m13-vault] The last test result of a vault entry, shown in the list
 * ("tested 5 min ago · octocat · expires in 9 days").
 *
 * Kept in its own plain prefs file, NOT in the entry list and not in the
 * encrypted store: the entry format stays exactly what older builds wrote, and a
 * status is not a secret (account name, scope names, a fingerprint, a message
 * that has been through [GitVaultTokenCheck.scrub]). Losing this file only makes
 * entries read "not tested yet".
 *
 * A status is tied to the host it was taken for: [GitVaultStatusStore.get]
 * callers compare [host] with the entry, so editing the host silently retires
 * the old result.
 */
data class GitVaultStatus(
    val ok: Boolean,
    val atMillis: Long,
    val host: String,
    /** [GitVaultForge.name] for a token, "" for an SSH key. */
    val forge: String = "",
    val account: String = "",
    val scopesReported: Boolean = false,
    val scopes: List<String> = emptyList(),
    /** Token expiry, or null when none was reported. */
    val expiresAtMillis: Long? = null,
    /** SSH key summary pieces. */
    val keyType: String = "",
    val fingerprint: String = "",
    val encrypted: Boolean = false,
    val message: String = "",
) {
    fun toJson(): String {
        val o = JSONObject()
        o.put("ok", ok)
        o.put("at", atMillis)
        o.put("host", host)
        o.put("forge", forge)
        o.put("account", account)
        o.put("scopesReported", scopesReported)
        val arr = JSONArray()
        for (s in scopes) arr.put(s)
        o.put("scopes", arr)
        if (expiresAtMillis != null) o.put("expiresAt", expiresAtMillis)
        o.put("keyType", keyType)
        o.put("fingerprint", fingerprint)
        o.put("encrypted", encrypted)
        o.put("message", message)
        return o.toString()
    }

    /** One line for the entry list. [nowMillis] makes the relative parts testable. */
    fun line(nowMillis: Long): String {
        val parts = mutableListOf<String>()
        parts += (if (ok) "OK" else "failed") + " " + GitVaultTokenCheck.agoLabel(atMillis, nowMillis)
        if (ok) {
            if (account.isNotEmpty()) parts += account
            if (keyType.isNotEmpty()) parts += if (encrypted) "$keyType, passphrase-protected" else keyType
            val expiry = GitVaultTokenCheck.expiryLabel(expiresAtMillis, nowMillis)
            if (expiry.isNotEmpty()) parts += expiry
        } else if (message.isNotEmpty()) {
            parts += message
        }
        return parts.joinToString(" · ")
    }

    /** True when the list should draw attention to this entry. */
    fun needsAttention(nowMillis: Long): Boolean {
        if (!ok) return true
        val state = GitVaultTokenCheck.expiryState(expiresAtMillis, nowMillis)
        return state == GitVaultTokenCheck.ExpiryState.SOON || state == GitVaultTokenCheck.ExpiryState.EXPIRED
    }

    companion object {
        fun fromJson(raw: String?): GitVaultStatus? {
            if (raw.isNullOrBlank()) return null
            return try {
                val o = JSONObject(raw)
                if (!o.has("at") || !o.has("host")) return null
                val scopes = mutableListOf<String>()
                val arr = o.optJSONArray("scopes")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i, "")
                        if (s.isNotEmpty()) scopes += s
                    }
                }
                GitVaultStatus(
                    ok = o.optBoolean("ok", false),
                    atMillis = o.optLong("at", 0L),
                    host = o.optString("host", ""),
                    forge = o.optString("forge", ""),
                    account = o.optString("account", ""),
                    scopesReported = o.optBoolean("scopesReported", false),
                    scopes = scopes,
                    expiresAtMillis = if (o.has("expiresAt") && !o.isNull("expiresAt")) o.optLong("expiresAt") else null,
                    keyType = o.optString("keyType", ""),
                    fingerprint = o.optString("fingerprint", ""),
                    encrypted = o.optBoolean("encrypted", false),
                    message = o.optString("message", ""),
                )
            } catch (_: Exception) {
                null
            }
        }

        fun ofToken(result: GitVaultTokenCheckResult, host: String, nowMillis: Long) = GitVaultStatus(
            ok = result.ok,
            atMillis = nowMillis,
            host = GitVault.normalizePattern(host),
            forge = result.forge.name,
            account = result.account,
            scopesReported = result.scopesReported,
            scopes = result.scopes,
            expiresAtMillis = result.expiresAtMillis,
            message = if (result.ok) "" else result.message.take(300),
        )

        fun ofKey(info: GitVaultSshKeyInfo, host: String, nowMillis: Long) = GitVaultStatus(
            ok = info.ok,
            atMillis = nowMillis,
            host = GitVault.normalizePattern(host),
            keyType = info.type,
            fingerprint = info.fingerprint,
            encrypted = info.encrypted,
            message = if (info.ok) "" else info.problem.take(300),
        )
    }
}

object GitVaultStatusStore {

    /** Own prefs file: no secrets, safe to lose. */
    const val PREFS = "git_vault_status"

    private fun key(id: String) = "status_$id"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(context: Context?, id: String): GitVaultStatus? {
        if (context == null) return null
        return GitVaultStatus.fromJson(prefs(context).getString(key(id), null))
    }

    /** The stored status if it still describes [entry] (same host), else null. */
    fun currentFor(context: Context?, entry: GitVaultEntry): GitVaultStatus? {
        val status = get(context, entry.id) ?: return null
        return if (status.host == entry.host) status else null
    }

    fun put(context: Context, id: String, status: GitVaultStatus) {
        prefs(context).edit().putString(key(id), status.toJson()).apply()
    }

    fun clear(context: Context, id: String) {
        prefs(context).edit().remove(key(id)).apply()
    }
}
