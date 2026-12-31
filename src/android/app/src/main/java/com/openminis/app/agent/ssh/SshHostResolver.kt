package com.openminis.app.agent.ssh

/**
 * Host-reference resolution, ported from dsh-ssh 0.5.3 (`resolveHostRecord`)
 * and hardened after the 49171 audit (S-T1/S-T2).
 *
 * The agent (and the user, in an import) refers to a configured host however
 * it was mentioned: exact display name, the shortened name without its
 * parenthetical, the parenthetical content alone, the stable id, the
 * address, `user@host`, `host:port`, `user@host:port`, bracketed IPv6
 * forms, a case/whitespace variant, or a unique prefix/substring of at
 * least three characters. Resolution is tiered, strongest first; a tier
 * matching several hosts is an ambiguity error listing the candidates —
 * never a guess. A reference that EXACTLY matches one host in one tier and
 * a different host in another (a name that is another host's shortened
 * name, id or address) is ambiguous too, not a silent win for the stronger
 * tier. A wrong user or port never resolves: user names are case-sensitive,
 * an address-like input that fails the exact endpoint tiers errors instead
 * of fragment-matching, and fragments never match inside an address.
 *
 * The model never sees an address: candidate labels, the alias list and
 * [displayName] redact IP/hostname material out of the user-chosen name
 * (a name like "US 6-8 (107.175.127.199)" is shown as "US 6-8"). The
 * resolver still ACCEPTS address forms as input, for a reference the user
 * themselves typed into the conversation.
 *
 * Pure: no Android, no regex with literal braces (Android's ICU regex
 * engine rejects a bare `}` — the 49158 crash), unit-tested.
 */
object SshHostResolver {

    /** Trim, collapse whitespace, lowercase — the comparison form of a reference. */
    fun normalizeRef(value: String): String =
        value.trim().replace(WHITESPACE, " ").lowercase()

    private val WHITESPACE = Regex("\\s+")
    private val IPV4 = Regex("\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\b")
    private val PARTIAL_IPV4 = Regex("^[0-9]{1,3}(\\.[0-9]{0,3}){1,3}$")

    /** "US 6-8 (107.175.127.199)" -> "US 6-8" (trailing groups stripped). */
    fun stripParenSuffix(name: String): String {
        var out = name.trim()
        while (true) {
            if (!out.endsWith(")")) return out
            val open = out.lastIndexOf('(')
            if (open < 0) return out
            // Only a balanced trailing group with no nested parens.
            val inner = out.substring(open + 1, out.length - 1)
            if (inner.contains('(') || inner.contains(')')) return out
            val next = out.substring(0, open).trim()
            if (next.isEmpty()) return out
            out = next
        }
    }

    /** Contents of every (...) group in a display name, in order. */
    fun parenContents(name: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < name.length) {
            val open = name.indexOf('(', i)
            if (open < 0) break
            val close = name.indexOf(')', open + 1)
            if (close < 0) break
            val inner = name.substring(open + 1, close).trim()
            if (inner.isNotEmpty() && !inner.contains('(')) out.add(inner)
            i = close + 1
        }
        return out
    }

    /** True when [text] is, or contains, address material (IP or this host). */
    internal fun looksLikeAddress(text: String, profile: SshHostProfile? = null): Boolean {
        val t = text.trim()
        if (IPV4.containsMatchIn(t)) return true
        if (profile != null && profile.host.isNotEmpty() &&
            t.contains(profile.host, ignoreCase = true)
        ) {
            return true
        }
        // A bare hostname-shaped token (labels and dots, no spaces) inside
        // a name is address material, not a label: "box (eu.example.com)".
        if (t.none { it.isWhitespace() } && t.contains('.') &&
            t.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' } &&
            t.any { it.isLetter() }
        ) {
            return true
        }
        if (t.contains('@') && t.none { it.isWhitespace() }) return true
        if (SshProfileRules.isIpv6Literal(t.trim('[', ']'))) return true
        return false
    }

    /**
     * The name as the model may see it: control/bidi characters removed,
     * parenthetical groups and bare tokens that carry an address dropped,
     * the profile's own host replaced wherever it appears. Falls back to a
     * neutral label when nothing name-like is left.
     */
    fun displayName(p: SshHostProfile): String {
        var name = SshProfileRules.cleanDisplayText(p.name)
        // Drop "(...)" groups whose content is address material.
        for (inner in parenContents(name)) {
            if (looksLikeAddress(inner, p)) {
                name = name.replace("($inner)", " ")
            }
        }
        if (p.host.isNotEmpty()) {
            name = name.replace(p.host, "[address]", ignoreCase = true)
        }
        name = IPV4.replace(name, "[address]")
        // Bare address tokens (user@host, a hostname, an IP).
        name = name.split(' ').joinToString(" ") { token ->
            if ((token.contains('@') || token.contains('.')) && looksLikeAddress(token, p)) {
                "[address]"
            } else {
                token
            }
        }
        name = SshProfileRules.cleanDisplayText(name)
            .trim(' ', '-', '·', '(', ')')
        if (name.isEmpty() || name == "[address]") return "SSH host"
        return name
    }

    /**
     * The name-like aliases shown to the model by `ssh_hosts`: the redacted
     * display name, the stable id, the name without its parenthetical
     * suffix (when that is not address material), and each parenthetical's
     * content that is not address material. Never an address (S-T2).
     */
    fun aliases(p: SshHostProfile): List<String> {
        val out = LinkedHashSet<String>()
        out.add(displayName(p))
        out.add(p.id)
        val stripped = stripParenSuffix(p.name)
        if (stripped.isNotEmpty() && !looksLikeAddress(stripped, p)) {
            out.add(SshProfileRules.cleanDisplayText(stripped))
        }
        for (inner in parenContents(p.name)) {
            if (!looksLikeAddress(inner, p)) out.add(SshProfileRules.cleanDisplayText(inner))
        }
        return out.filter { it.isNotEmpty() }
    }

    /** Endpoint forms a reference may take. Input-only: never listed to the model. */
    internal fun endpointForms(p: SshHostProfile, bracketed: Boolean = false): List<String> {
        val forms = if (bracketed) {
            listOf(
                "[${p.host}]", "[${p.host}]:${p.port}",
                "${p.user}@[${p.host}]", "${p.user}@[${p.host}]:${p.port}",
            )
        } else {
            listOf(p.host, "${p.user}@${p.host}", "${p.host}:${p.port}", "${p.user}@${p.host}:${p.port}")
        }
        return forms.filter { it.isNotEmpty() }.distinct()
    }

    /**
     * True when [raw] names [p]'s endpoint exactly. The host part may differ
     * in case (host names are case-insensitive); the user part may not —
     * `ROOT@host` is a different account from `root@host` (S-T1).
     */
    internal fun endpointMatches(p: SshHostProfile, raw: String): Boolean {
        for (form in endpointForms(p) + endpointForms(p, bracketed = true)) {
            if (form == raw) return true
            // Split user@rest; only the rest (host[:port]) folds case.
            val formAt = form.indexOf('@')
            val rawAt = raw.indexOf('@')
            if (formAt >= 0 || rawAt >= 0) {
                if (formAt < 0 || rawAt < 0) continue
                if (form.substring(0, formAt) != raw.substring(0, rawAt)) continue
                if (form.substring(formAt + 1).equals(raw.substring(rawAt + 1), ignoreCase = true)) {
                    return true
                }
            } else if (form.equals(raw, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    /** `"name" (id)` — how a candidate is named in an error. No address. */
    fun candidateLabel(p: SshHostProfile): String = "\"${displayName(p)}\" (${p.id})"

    fun unknownMessage(input: String, hosts: List<SshHostProfile>): String {
        val known = if (hosts.isEmpty()) "(none configured)" else hosts.joinToString(", ") { candidateLabel(it) }
        return "unknown SSH host \"$input\". Configured: $known. " +
            "Use a name or id from ssh_hosts, or add hosts in Settings > Agent Tools > SSH hosts."
    }

    fun ambiguousMessage(input: String, matches: List<SshHostProfile>): String =
        "ambiguous SSH host \"$input\": matches ${matches.joinToString(", ") { candidateLabel(it) }}. " +
            "Use the exact name or id from ssh_hosts."

    sealed class Result {
        data class Found(val profile: SshHostProfile) : Result()
        data class Ambiguous(val matches: List<SshHostProfile>) : Result()
        object Unknown : Result()
    }

    /**
     * True for a full or partial IPv4, a user@host, a host:port, or a
     * dotted hostname fragment — see the class note. Such input never
     * fragment-matches a name.
     */
    internal fun isAddressLike(raw: String): Boolean {
        if (PARTIAL_IPV4.matches(raw)) return true
        if (raw.any { it.isWhitespace() }) return false
        if (raw.contains('@')) return true
        if (raw.startsWith("[")) return true
        val colon = raw.lastIndexOf(':')
        if (colon > 0) {
            val tail = raw.substring(colon + 1)
            if (tail.isNotEmpty() && tail.length <= 5 && tail.all { it.isDigit() }) return true
            if (SshProfileRules.isIpv6Literal(raw)) return true
        }
        // A dotted token with no spaces reads as a hostname (fragment).
        if (raw.contains('.') && raw.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return true
        return false
    }

    /** Name-like fields a reference may match (input side, unredacted). */
    private fun fields(p: SshHostProfile): List<String> =
        (listOf(p.name, stripParenSuffix(p.name), p.id) + parenContents(p.name))
            .filter { it.isNotEmpty() }

    /** Fields a fragment may match: never address material (S-T1). */
    private fun fragmentFields(p: SshHostProfile): List<String> =
        fields(p).filter { !looksLikeAddress(it, p) }

    /**
     * Exact tiers only (id, name, endpoint, stripped/paren, normalized
     * alias): the matches of each tier, strongest first. Used by [resolve]
     * and by jump-host resolution, which must never guess from a fragment.
     */
    private fun exactTierMatches(hosts: List<SshHostProfile>, raw: String): List<List<SshHostProfile>> {
        val norm = normalizeRef(raw)
        val tiers: List<(SshHostProfile) -> Boolean> = listOf(
            { it.id == raw },
            { it.name == raw },
            { endpointMatches(it, raw) },
            { stripParenSuffix(it.name) == raw || raw in parenContents(it.name) },
            { p -> fields(p).any { normalizeRef(it) == norm } },
        )
        return tiers.map { tier -> hosts.filter(tier) }
    }

    /**
     * Resolve [input] against [hosts]. Exact tiers first: if the input
     * exactly matches different hosts in different exact tiers (or several
     * hosts in one), it is ambiguous. Otherwise a unique prefix, then a
     * unique substring, of at least three characters over name-like fields
     * that carry no address.
     */
    fun resolve(hosts: List<SshHostProfile>, input: String): Result {
        val raw = input.trim()
        if (raw.isEmpty()) return Result.Unknown
        val exact = exactTierMatches(hosts, raw)
        val exactHosts = exact.flatten().distinctBy { it.id }
        if (exactHosts.size == 1) return Result.Found(exactHosts[0])
        if (exactHosts.size > 1) return Result.Ambiguous(exactHosts)
        if (isAddressLike(raw)) return Result.Unknown
        val norm = normalizeRef(raw)
        if (norm.length < 3) return Result.Unknown
        val prefix = hosts.filter { p ->
            fragmentFields(p).any { normalizeRef(it).startsWith(norm) }
        }
        if (prefix.size == 1) return Result.Found(prefix[0])
        if (prefix.size > 1) return Result.Ambiguous(prefix)
        val substring = hosts.filter { p ->
            fragmentFields(p).any { normalizeRef(it).contains(norm) }
        }
        if (substring.size == 1) return Result.Found(substring[0])
        if (substring.size > 1) return Result.Ambiguous(substring)
        return Result.Unknown
    }

    /**
     * Exact-only resolution for a ProxyJump reference (audit S-T7): id,
     * name, endpoint or normalized name — never a prefix/substring guess.
     */
    fun resolveExact(hosts: List<SshHostProfile>, input: String): Result {
        val raw = input.trim()
        if (raw.isEmpty()) return Result.Unknown
        val exactHosts = exactTierMatches(hosts, raw).flatten().distinctBy { it.id }
        return when {
            exactHosts.size == 1 -> Result.Found(exactHosts[0])
            exactHosts.size > 1 -> Result.Ambiguous(exactHosts)
            else -> Result.Unknown
        }
    }

    /** The jump chain of [p] in traversal order [outermost hop, ..., p], or an error. */
    sealed class Chain {
        data class Ok(val hops: List<SshHostProfile>) : Chain()
        data class Bad(val message: String) : Chain()
    }

    const val MAX_JUMP_HOPS = 5

    /**
     * Walk [p]'s jumpHostId links through [hosts]. A missing hop, a cycle, or
     * a chain longer than [MAX_JUMP_HOPS] is a named error, never a silent
     * direct connection.
     */
    fun jumpChain(hosts: List<SshHostProfile>, p: SshHostProfile): Chain {
        val byId = hosts.associateBy { it.id }
        val seen = HashSet<String>()
        val chain = ArrayList<SshHostProfile>()
        var current: SshHostProfile? = p
        while (current != null) {
            if (!seen.add(current.id)) {
                return Chain.Bad("the jump-host chain of \"${displayName(p)}\" loops back to \"${displayName(current)}\". Fix it in Settings > Agent Tools > SSH hosts.")
            }
            chain.add(current)
            val jumpId = current.jumpHostId
            if (jumpId.isEmpty()) break
            val next = byId[jumpId]
                ?: return Chain.Bad("the jump host of \"${displayName(current)}\" no longer exists. Fix it in Settings > Agent Tools > SSH hosts.")
            current = next
        }
        if (chain.size - 1 > MAX_JUMP_HOPS) {
            return Chain.Bad("the jump-host chain of \"${displayName(p)}\" is longer than $MAX_JUMP_HOPS hops.")
        }
        return Chain.Ok(chain.reversed())
    }

    /** Hosts that jump through [id]; deleting [id] is refused while any exist. */
    fun dependents(hosts: List<SshHostProfile>, id: String): List<SshHostProfile> =
        hosts.filter { it.jumpHostId == id && it.id != id }
}
