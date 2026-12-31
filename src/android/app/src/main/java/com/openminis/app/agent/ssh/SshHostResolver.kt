package com.openminis.app.agent.ssh

/**
 * Host-reference resolution, ported from dsh-ssh 0.5.3 (`resolveHostRecord`).
 *
 * The agent (and the user, in an import) refers to a configured host however
 * it was mentioned: exact display name "US 6-8 (107.175.127.199)", the
 * shortened "US 6-8", the parenthetical content alone, the stable id, the
 * address, `user@host`, `host:port`, `user@host:port`, bracketed IPv6 forms,
 * a case/whitespace variant, or a unique prefix/substring. Resolution is
 * tiered, strongest first; a tier matching several hosts is an ambiguity
 * error listing the candidates — never a guess. A wrong user or port never
 * resolves: an address-like input that fails the exact endpoint tiers names
 * a different machine or account, so it errors instead of fragment-matching.
 *
 * One deliberate difference from dsh-ssh: candidate labels and the alias list
 * shown to the model carry name and id only, never the address — this app
 * has never given the model a host's address (see SshEnvironment's prompt
 * fragment and SshCommand.scrub), and `ssh_hosts` does not start now. The
 * resolver still ACCEPTS address forms as input, for a reference the user
 * themselves typed into the conversation.
 *
 * Pure: no Android, no regex with literal braces (Android's ICU regex engine
 * rejects a bare `}` — the 49158 crash), unit-tested.
 */
object SshHostResolver {

    /** Trim, collapse whitespace, lowercase — the comparison form of a reference. */
    fun normalizeRef(value: String): String =
        value.trim().replace(WHITESPACE, " ").lowercase()

    private val WHITESPACE = Regex("\\s+")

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

    /**
     * The name-like aliases shown to the model by `ssh_hosts`: the name, the
     * stable id, the name without its parenthetical suffix, and each
     * parenthetical's content. No address forms (see the class note).
     */
    fun aliases(p: SshHostProfile): List<String> {
        val stripped = stripParenSuffix(p.name)
        val out = LinkedHashSet<String>()
        out.add(p.name)
        out.add(p.id)
        if (stripped.isNotEmpty() && stripped != p.name) out.add(stripped)
        out.addAll(parenContents(p.name))
        return out.filter { it.isNotEmpty() }
    }

    /** Endpoint forms a reference may take. Input-only: never listed to the model. */
    internal fun endpointForms(p: SshHostProfile, bracketed: Boolean = false): List<String> {
        val forms = if (bracketed) {
            listOf("[${p.host}]:${p.port}", "${p.user}@[${p.host}]:${p.port}")
        } else {
            listOf(p.host, "${p.user}@${p.host}", "${p.host}:${p.port}", "${p.user}@${p.host}:${p.port}")
        }
        return forms.filter { it.isNotEmpty() }.distinct()
    }

    /** `"name" (id)` — how a candidate is named in an error. No address. */
    fun candidateLabel(p: SshHostProfile): String = "\"${p.name}\" (${p.id})"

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

    /** True for a full IPv4, a user@host, or a host:port — see the class note. */
    internal fun isAddressLike(raw: String): Boolean {
        val parts = raw.split('.')
        if (parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all { c -> c.isDigit() } }) {
            return true
        }
        if (raw.any { it.isWhitespace() }) return false
        if (raw.contains('@')) return true
        val colon = raw.lastIndexOf(':')
        if (colon > 0) {
            val tail = raw.substring(colon + 1)
            if (tail.isNotEmpty() && tail.length <= 5 && tail.all { it.isDigit() }) return true
        }
        return false
    }

    /**
     * Resolve [input] against [hosts]. Tiers, strongest first:
     * 1 exact id, 2 exact name, 3 exact endpoint (user/port must match),
     * 4 stripped name / parenthetical content, 5 case- and
     * whitespace-normalized alias or endpoint, 6 unique prefix of a name-like
     * field, 7 unique substring. Several matches at one tier = ambiguous.
     */
    fun resolve(hosts: List<SshHostProfile>, input: String): Result {
        val raw = input.trim()
        if (raw.isEmpty()) return Result.Unknown
        val norm = normalizeRef(raw)
        val noSpace = norm.replace(" ", "")
        val addressLike = isAddressLike(raw)
        fun fields(p: SshHostProfile): List<String> =
            (listOf(p.name, stripParenSuffix(p.name), p.id) + parenContents(p.name)).filter { it.isNotEmpty() }
        val tiers: List<(SshHostProfile) -> Boolean> = listOf(
            { it.id == raw },
            { it.name == raw },
            { raw in endpointForms(it) || raw in endpointForms(it, bracketed = true) },
            { stripParenSuffix(it.name) == raw || raw in parenContents(it.name) },
            { p ->
                aliases(p).any { normalizeRef(it) == norm } ||
                    (endpointForms(p) + endpointForms(p, bracketed = true))
                        .any { normalizeRef(it).replace(" ", "") == noSpace }
            },
            { p -> !addressLike && norm.length >= 2 && fields(p).any { normalizeRef(it).startsWith(norm) } },
            { p -> !addressLike && norm.length >= 2 && fields(p).any { normalizeRef(it).contains(norm) } },
        )
        for (tier in tiers) {
            val matches = hosts.filter(tier)
            if (matches.size == 1) return Result.Found(matches[0])
            if (matches.size > 1) return Result.Ambiguous(matches)
        }
        return Result.Unknown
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
                return Chain.Bad("the jump-host chain of \"${p.name}\" loops back to \"${current.name}\". Fix it in Settings > Agent Tools > SSH hosts.")
            }
            chain.add(current)
            val jumpId = current.jumpHostId
            if (jumpId.isEmpty()) break
            val next = byId[jumpId]
                ?: return Chain.Bad("the jump host of \"${current.name}\" no longer exists. Fix it in Settings > Agent Tools > SSH hosts.")
            current = next
        }
        if (chain.size - 1 > MAX_JUMP_HOPS) {
            return Chain.Bad("the jump-host chain of \"${p.name}\" is longer than $MAX_JUMP_HOPS hops.")
        }
        return Chain.Ok(chain.reversed())
    }

    /** Hosts that jump through [id]; deleting [id] is refused while any exist. */
    fun dependents(hosts: List<SshHostProfile>, id: String): List<SshHostProfile> =
        hosts.filter { it.jumpHostId == id && it.id != id }
}
