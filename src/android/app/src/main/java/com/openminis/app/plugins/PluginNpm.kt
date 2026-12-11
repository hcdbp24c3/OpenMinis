package com.openminis.app.plugins

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * [T-coding-m15-plugins] Installing a plugin that is published as an npm
 * package, without npm.
 *
 * Only the registry's HTTP API is used: the package document names the
 * versions, the tarball link and its checksum; the tarball is downloaded,
 * checked against that checksum and unpacked by [PluginTar]. Nothing from
 * the package is run: there is no `npm install`, no lifecycle script
 * (`preinstall`, `install`, `postinstall`, `prepare`) and the package's
 * dependencies are NOT fetched.
 *
 * This file holds the rules (what the user may type, which version a tag or
 * range means, how the checksum is checked). It touches no network.
 * Pure JVM: no Android types.
 */
object PluginNpm {
    const val DEFAULT_REGISTRY = "https://registry.npmjs.org"
    const val MAX_NAME_CHARS = 214
    const val MAX_WANTED_CHARS = 64

    /** The registry answers with only what an install needs when asked like this (much smaller). */
    const val METADATA_ACCEPT = "application/vnd.npm.install-v1+json; q=1.0, application/json; q=0.8, */*"
    const val MAX_METADATA_BYTES = 12L * 1024 * 1024

    /** What the user asked for: a package and, optionally, a version, a tag or a range. */
    class Spec(
        /** `name` or `@scope/name`. */
        val name: String,
        /** A version (`1.2.3`), a dist-tag (`beta`), a range (`^1.2`) or "" for `latest`. */
        val wanted: String,
    ) {
        /** `name` or `name@wanted`, as stored and shown. */
        val label: String get() = if (wanted.isEmpty()) name else "$name@$wanted"

        /** Name without the scope: the fallback plugin name. */
        val bareName: String get() = name.substringAfterLast('/')
    }

    private val NAME = Regex("^(@[a-z0-9~-][a-z0-9._~-]*/)?[a-z0-9~-][a-z0-9._~-]*$")
    private val WANTED = Regex("^[A-Za-z0-9.^~<>=|*+ -]+$")

    /**
     * Read `name`, `name@1.2.3`, `name@beta`, `name@^1.2`, `@scope/name[@…]`.
     * A leading `npm:` and an `https://www.npmjs.com/package/…` link are
     * also understood. Throws [PluginException] with what is wrong.
     */
    fun parseSpec(input: String?): Spec {
        var text = (input ?: "").trim()
        if (text.isEmpty()) throw PluginException("Enter an npm package name, for example my-plugin or @scope/my-plugin@1.2.0.")
        if (text.length > 400) throw PluginException("That package name is too long.")
        if (text.startsWith("npm:")) text = text.substring(4).trim()
        val lower = text.lowercase()
        for (site in listOf("https://www.npmjs.com/package/", "https://npmjs.com/package/")) {
            if (lower.startsWith(site)) {
                var rest = text.substring(site.length).substringBefore('?').substringBefore('#').trim('/')
                var version = ""
                val v = rest.indexOf("/v/")
                if (v >= 0) {
                    version = rest.substring(v + 3)
                    rest = rest.substring(0, v)
                }
                text = if (version.isEmpty()) rest else "$rest@$version"
            }
        }
        if (text.contains("://") || text.startsWith("git@") || text.startsWith("file:") || text.startsWith(".") || text.startsWith("/")) {
            throw PluginException("That is not an npm package name. Links to git repositories go under \"Repository or zip link\".")
        }
        val at = if (text.startsWith("@")) text.indexOf('@', 1) else text.indexOf('@')
        val name = (if (at < 0) text else text.substring(0, at)).trim()
        var wanted = (if (at < 0) "" else text.substring(at + 1)).trim()
        if (name.length > MAX_NAME_CHARS || !NAME.matches(name)) {
            throw PluginException(
                "\"${PluginRules.cleanLine(name, 60)}\" is not an npm package name. Names are lower-case, like my-plugin or @scope/my-plugin.",
            )
        }
        if (wanted == "latest") wanted = ""
        if (wanted.isNotEmpty() && (wanted.length > MAX_WANTED_CHARS || !WANTED.matches(wanted))) {
            throw PluginException("\"${PluginRules.cleanLine(wanted, 40)}\" is not a version, a tag or a version range.")
        }
        return Spec(name, wanted)
    }

    /** [url] without a trailing slash when it can be a registry, else a [PluginException]. An empty value means the default. */
    fun registryOrDefault(url: String?): String {
        val text = (url ?: "").trim().trimEnd('/')
        if (text.isEmpty()) return DEFAULT_REGISTRY
        val error = PluginSources.httpsUrlError(text)
        if (error != null) throw PluginException("The npm registry address is not usable: $error")
        if (text.contains('?') || text.contains('#')) throw PluginException("The npm registry address may not contain ? or #.")
        return text
    }

    /** Where the registry keeps the package document. A scoped name keeps its `@` and has its `/` escaped. */
    fun metadataUrl(registry: String, name: String): String = registry.trimEnd('/') + "/" + name.replace("/", "%2F")

    // ------------------------------------------------------------- semver

    /** A semantic version. [pre] holds the dot-separated prerelease parts; build metadata is dropped. */
    class Version(val major: Long, val minor: Long, val patch: Long, val pre: List<String>) : Comparable<Version> {
        val isPrerelease: Boolean get() = pre.isNotEmpty()

        fun sameTriple(other: Version): Boolean = major == other.major && minor == other.minor && patch == other.patch

        override fun compareTo(other: Version): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            // A version without a prerelease part is the newer one.
            if (pre.isEmpty() && other.pre.isEmpty()) return 0
            if (pre.isEmpty()) return 1
            if (other.pre.isEmpty()) return -1
            val n = minOf(pre.size, other.pre.size)
            for (i in 0 until n) {
                val a = pre[i]
                val b = other.pre[i]
                val na = if (isDigits(a)) a.toLongOrNull() else null
                val nb = if (isDigits(b)) b.toLongOrNull() else null
                val c = if (na != null && nb != null) na.compareTo(nb) else if (na != null) -1 else if (nb != null) 1 else a.compareTo(b)
                if (c != 0) return if (c < 0) -1 else 1
            }
            return pre.size.compareTo(other.pre.size)
        }

        override fun toString(): String = "$major.$minor.$patch" + (if (pre.isEmpty()) "" else "-" + pre.joinToString("."))
    }

    private fun isDigits(s: String): Boolean {
        if (s.isEmpty() || s.length > 15) return false
        for (ch in s) if (ch !in '0'..'9') return false
        return true
    }

    private val PRE_PART = Regex("^[0-9A-Za-z-]+$")

    /** A full `1.2.3`, `v1.2.3`, `1.2.3-beta.1`, `1.2.3+build`; null for anything else. */
    fun parseVersion(text: String?): Version? {
        var t = (text ?: "").trim()
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1)
        if (t.startsWith("=")) t = t.substring(1)
        t = t.substringBefore('+')
        val dash = t.indexOf('-')
        val core = if (dash < 0) t else t.substring(0, dash)
        val preText = if (dash < 0) "" else t.substring(dash + 1)
        val parts = core.split('.')
        if (parts.size != 3) return null
        for (p in parts) if (!isDigits(p)) return null
        val pre = ArrayList<String>()
        if (dash >= 0) {
            if (preText.isEmpty()) return null
            for (p in preText.split('.')) {
                if (!PRE_PART.matches(p)) return null
                pre.add(p)
            }
        }
        return Version(parts[0].toLong(), parts[1].toLong(), parts[2].toLong(), pre)
    }

    /** One `>=1.2.3` style condition. [op] is one of `>=`, `>`, `<=`, `<`, `=`. */
    private class Comparator(val op: String, val version: Version) {
        fun test(v: Version): Boolean {
            val c = v.compareTo(version)
            return when (op) {
                ">=" -> c >= 0
                ">" -> c > 0
                "<=" -> c <= 0
                "<" -> c < 0
                else -> c == 0
            }
        }
    }

    /** `1`, `1.2`, `1.2.3`, `1.x`, `*`: the given numbers, or -1 where a part is missing or a wildcard. */
    private class Partial(val major: Long, val minor: Long, val patch: Long, val pre: List<String>)

    private fun parsePartial(text: String): Partial? {
        var t = text.trim()
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1)
        t = t.substringBefore('+')
        if (t.isEmpty() || t == "*" || t == "x" || t == "X") return Partial(-1, -1, -1, emptyList())
        val dash = t.indexOf('-')
        val core = if (dash < 0) t else t.substring(0, dash)
        val pre = ArrayList<String>()
        if (dash >= 0) {
            for (p in t.substring(dash + 1).split('.')) {
                if (!PRE_PART.matches(p)) return null
                pre.add(p)
            }
        }
        val parts = core.split('.')
        if (parts.isEmpty() || parts.size > 3) return null
        val nums = LongArray(3) { -1L }
        var wild = false
        for (i in parts.indices) {
            val p = parts[i]
            if (p == "x" || p == "X" || p == "*") {
                wild = true
                continue
            }
            if (wild || !isDigits(p)) return null
            nums[i] = p.toLong()
        }
        if (pre.isNotEmpty() && nums[2] < 0) return null
        return Partial(nums[0], nums[1], nums[2], pre)
    }

    private fun v(major: Long, minor: Long, patch: Long, pre: List<String> = emptyList()): Version = Version(major, minor, patch, pre)

    /** The conditions one range word (`^1.2`, `~1.2.3`, `>=2`, `1.x`) stands for; null when it cannot be read. */
    private fun comparators(word: String): List<Comparator>? {
        var op = ""
        var rest = word
        for (candidate in listOf(">=", "<=", "^", "~>", "~", ">", "<", "=")) {
            if (word.startsWith(candidate)) {
                op = if (candidate == "~>") "~" else candidate
                rest = word.substring(candidate.length)
                break
            }
        }
        val p = parsePartial(rest) ?: return null
        val any = p.major < 0
        val lo = v(maxOf(p.major, 0), maxOf(p.minor, 0), maxOf(p.patch, 0), p.pre)
        val out = ArrayList<Comparator>()
        when (op) {
            "", "=" -> {
                if (any) {
                    out.add(Comparator(">=", v(0, 0, 0)))
                } else if (p.minor < 0) {
                    out.add(Comparator(">=", lo))
                    out.add(Comparator("<", v(p.major + 1, 0, 0)))
                } else if (p.patch < 0) {
                    out.add(Comparator(">=", lo))
                    out.add(Comparator("<", v(p.major, p.minor + 1, 0)))
                } else {
                    out.add(Comparator("=", lo))
                }
            }
            "^" -> {
                out.add(Comparator(">=", lo))
                if (any) {
                    // ^* : everything
                } else if (p.major > 0 || p.minor < 0) {
                    out.add(Comparator("<", v(p.major + 1, 0, 0)))
                } else if (p.minor > 0 || p.patch < 0) {
                    out.add(Comparator("<", v(0, p.minor + 1, 0)))
                } else {
                    out.add(Comparator("<", v(0, 0, p.patch + 1)))
                }
            }
            "~" -> {
                out.add(Comparator(">=", lo))
                if (any) {
                    // ~* : everything
                } else if (p.minor < 0) {
                    out.add(Comparator("<", v(p.major + 1, 0, 0)))
                } else {
                    out.add(Comparator("<", v(p.major, p.minor + 1, 0)))
                }
            }
            ">" -> {
                if (any) return null
                if (p.minor < 0) out.add(Comparator(">=", v(p.major + 1, 0, 0)))
                else if (p.patch < 0) out.add(Comparator(">=", v(p.major, p.minor + 1, 0)))
                else out.add(Comparator(">", lo))
            }
            ">=" -> out.add(Comparator(">=", lo))
            "<" -> {
                if (any) return null
                out.add(Comparator("<", lo))
            }
            "<=" -> {
                if (any) out.add(Comparator(">=", v(0, 0, 0)))
                else if (p.minor < 0) out.add(Comparator("<", v(p.major + 1, 0, 0)))
                else if (p.patch < 0) out.add(Comparator("<", v(p.major, p.minor + 1, 0)))
                else out.add(Comparator("<=", lo))
            }
            else -> return null
        }
        return out
    }

    private val OP_GAP = Regex("([<>=~^]+)\\s+")
    private val HYPHEN = Regex("^(\\S+)\\s+-\\s+(\\S+)$")

    /** The alternatives of [range] (`a || b`), each a list of conditions that must all hold; null when unreadable. */
    private fun parseRange(range: String): List<List<Comparator>>? {
        val sets = ArrayList<List<Comparator>>()
        for (alternative in range.split("||")) {
            val text = alternative.trim()
            val set = ArrayList<Comparator>()
            val hyphen = HYPHEN.matchEntire(text)
            if (hyphen != null) {
                val low = comparators(">=" + hyphen.groupValues[1]) ?: return null
                val high = comparators("<=" + hyphen.groupValues[2]) ?: return null
                set.addAll(low)
                set.addAll(high)
            } else if (text.isEmpty()) {
                set.add(Comparator(">=", v(0, 0, 0)))
            } else {
                for (word in OP_GAP.replace(text, "$1").split(' ', '\t')) {
                    if (word.isEmpty()) continue
                    set.addAll(comparators(word) ?: return null)
                }
            }
            sets.add(set)
        }
        return sets
    }

    /** True when [range] can be read as a version range. */
    fun isRange(range: String?): Boolean = range != null && parseRange(range) != null

    /**
     * True when [version] is inside [range]. As in npm, a prerelease version
     * only counts when the range itself names a prerelease of the same
     * `major.minor.patch`.
     */
    fun satisfies(version: Version, range: String): Boolean {
        val sets = parseRange(range) ?: return false
        for (set in sets) {
            var ok = true
            for (c in set) {
                if (!c.test(version)) {
                    ok = false
                    break
                }
            }
            if (!ok) continue
            if (version.isPrerelease) {
                var named = false
                for (c in set) {
                    if (c.version.isPrerelease && c.version.sameTriple(version)) named = true
                }
                if (!named) continue
            }
            return true
        }
        return false
    }

    /**
     * The version [wanted] means among [versions]:
     *  - "" → the `latest` tag (or the highest stable version when there is no such tag);
     *  - an exact version that exists;
     *  - a dist-tag;
     *  - a range → `latest` when it is inside the range, else the highest version inside it.
     * Throws [PluginException] when nothing matches.
     */
    fun pickVersion(versions: Collection<String>, distTags: Map<String, String>, wanted: String): String {
        if (versions.isEmpty()) throw PluginException("The registry lists no versions for this package.")
        val want = wanted.trim()
        val latest = distTags["latest"]
        if (want.isEmpty()) {
            if (latest != null && latest in versions) return latest
            return highest(versions, null) ?: throw PluginException("The registry lists no usable version for this package.")
        }
        if (want in versions) return want
        val exact = parseVersion(want)
        if (exact != null) {
            val shown = exact.toString()
            if (shown in versions) return shown
            throw PluginException("Version $want of this package does not exist.")
        }
        val tagged = distTags[want]
        if (tagged != null) {
            if (tagged in versions) return tagged
            throw PluginException("The tag \"$want\" points at a version that does not exist.")
        }
        if (!isRange(want)) throw PluginException("This package has no version or tag \"$want\".")
        if (latest != null && latest in versions) {
            val lv = parseVersion(latest)
            if (lv != null && satisfies(lv, want)) return latest
        }
        return highest(versions, want) ?: throw PluginException("No version of this package matches \"$want\".")
    }

    /** The highest version in [versions] that is inside [range]; with no range, the highest stable one (else the highest). */
    private fun highest(versions: Collection<String>, range: String?): String? {
        var best: Version? = null
        var bestText: String? = null
        var bestAny: Version? = null
        var bestAnyText: String? = null
        for (text in versions) {
            val parsed = parseVersion(text) ?: continue
            if (range != null) {
                if (!satisfies(parsed, range)) continue
            } else {
                val anyNow = bestAny
                if (anyNow == null || parsed > anyNow) {
                    bestAny = parsed
                    bestAnyText = text
                }
                if (parsed.isPrerelease) continue
            }
            val now = best
            if (now == null || parsed > now) {
                best = parsed
                bestText = text
            }
        }
        return bestText ?: bestAnyText
    }

    // ----------------------------------------------------------- metadata

    /** One published version, as the registry describes it. */
    class Resolved(
        val name: String,
        val version: String,
        /** HTTPS link of the `.tgz`. */
        val tarball: String,
        /** `sha512-…` (Subresource Integrity form); may be empty on very old packages. */
        val integrity: String,
        /** SHA-1 in hex; the older checksum every version has. */
        val shasum: String,
        /** The publisher's deprecation notice, or "". */
        val deprecated: String,
    )

    /**
     * Read the registry's package document [json] and pick the version
     * [spec] asks for. Throws [PluginException] when the document is not
     * for this package, lists no such version, or names a download that is
     * not a plain https link.
     */
    fun resolve(json: String?, spec: Spec): Resolved {
        val doc = try {
            JSONObject((json ?: "").trim())
        } catch (_: Exception) {
            throw PluginException("The registry's answer for ${spec.name} is not valid JSON.")
        }
        val docName = doc.optString("name", "")
        if (docName.isNotEmpty() && docName != spec.name) {
            throw PluginException("The registry answered for a different package (\"${PluginRules.cleanLine(docName, 60)}\").")
        }
        val versionsObject = doc.optJSONObject("versions") ?: throw PluginException("The registry lists no versions for ${spec.name}.")
        val versions = ArrayList<String>()
        val keys = versionsObject.keys()
        while (keys.hasNext()) versions.add(keys.next())
        val tags = LinkedHashMap<String, String>()
        val tagsObject = doc.optJSONObject("dist-tags")
        if (tagsObject != null) {
            val tagKeys = tagsObject.keys()
            while (tagKeys.hasNext()) {
                val k = tagKeys.next()
                val value = tagsObject.opt(k)
                if (value is String) tags[k] = value
            }
        }
        val picked = pickVersion(versions, tags, spec.wanted)
        val entry = versionsObject.optJSONObject(picked) ?: throw PluginException("The registry's entry for ${spec.name}@$picked is unreadable.")
        val dist = entry.optJSONObject("dist") ?: throw PluginException("The registry gives no download for ${spec.name}@$picked.")
        val tarball = dist.optString("tarball", "").trim()
        val error = PluginSources.httpsUrlError(tarball)
        if (error != null) throw PluginException("The download link the registry gives for ${spec.name}@$picked is not usable: $error")
        val deprecated = entry.opt("deprecated")
        return Resolved(
            name = spec.name,
            version = picked,
            tarball = tarball,
            integrity = dist.optString("integrity", "").trim(),
            shasum = dist.optString("shasum", "").trim(),
            deprecated = if (deprecated is String) PluginRules.cleanLine(deprecated, 200) else "",
        )
    }

    // ----------------------------------------------------------- checksum

    /** Which digest to compute and the bytes it must equal. */
    class Checksum(
        /** A [MessageDigest] name: `SHA-512`, `SHA-384`, `SHA-256` or `SHA-1`. */
        val algorithm: String,
        /** Every acceptable digest (an integrity value may list several for one algorithm). */
        val expected: List<ByteArray>,
    )

    private val SRI_ALGORITHMS: List<Pair<String, String>> = listOf(
        Pair("sha512", "SHA-512"), Pair("sha384", "SHA-384"), Pair("sha256", "SHA-256"), Pair("sha1", "SHA-1"),
    )

    private fun digestLength(algorithm: String): Int = when (algorithm) {
        "SHA-512" -> 64
        "SHA-384" -> 48
        "SHA-256" -> 32
        else -> 20
    }

    /**
     * What to check a download against: the strongest hash in [integrity]
     * (`sha512-<base64>`), or else [shasum] (SHA-1, hex). Null when the
     * registry gave nothing usable — the caller then refuses the download.
     */
    fun checksum(integrity: String?, shasum: String?): Checksum? {
        val tokens = (integrity ?: "").trim().split(' ', '\t', '\n').filter { it.isNotEmpty() }
        for (pair in SRI_ALGORITHMS) {
            val expected = ArrayList<ByteArray>()
            for (token in tokens) {
                val dash = token.indexOf('-')
                if (dash <= 0) continue
                if (token.substring(0, dash).lowercase() != pair.first) continue
                val encoded = token.substring(dash + 1).substringBefore('?')
                val bytes = try {
                    Base64.getDecoder().decode(encoded)
                } catch (_: Exception) {
                    null
                }
                if (bytes != null && bytes.size == digestLength(pair.second)) expected.add(bytes)
            }
            if (expected.isNotEmpty()) return Checksum(pair.second, expected)
        }
        val hex = (shasum ?: "").trim().lowercase()
        if (hex.length == 40) {
            val bytes = ByteArray(20)
            for (i in 0 until 20) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                bytes[i] = ((hi shl 4) or lo).toByte()
            }
            return Checksum("SHA-1", listOf(bytes))
        }
        return null
    }

    /** True when [digest] is one of the digests [checksum] accepts. */
    fun matches(checksum: Checksum, digest: ByteArray): Boolean {
        for (e in checksum.expected) {
            if (MessageDigest.isEqual(e, digest)) return true
        }
        return false
    }

    /**
     * Check the downloaded [file] against what the registry promised.
     * Returns the name of the hash that was checked (`SHA-512`); throws
     * [PluginException] when there is nothing to check against or it differs.
     */
    fun verify(file: File, integrity: String?, shasum: String?): String {
        val plan = checksum(integrity, shasum)
            ?: throw PluginException("The registry gave no checksum for this package, so the download cannot be verified. Nothing was installed.")
        val digest = MessageDigest.getInstance(plan.algorithm)
        val buffer = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        if (!matches(plan, digest.digest())) {
            throw PluginException(
                "The download does not match the checksum the registry published (${plan.algorithm}). " +
                    "It may be damaged or tampered with. Nothing was installed.",
            )
        }
        return plan.algorithm
    }

    // -------------------------------------------------------- package.json

    /** What a `package.json` says that a plugin can use. */
    class PackageInfo(
        val name: String,
        val version: String,
        val description: String,
        val author: String,
        val homepage: String,
        val dependencies: Int,
        /** Lifecycle scripts the package declares (`postinstall`, …). They are never run. */
        val installScripts: List<String>,
    )

    private val LIFECYCLE: List<String> = listOf("preinstall", "install", "postinstall", "prepare", "prepublish", "preprepare", "postprepare")

    /** Read [text] as a `package.json`; null when it is not a JSON object. */
    fun packageInfo(text: String?): PackageInfo? {
        if (text == null) return null
        val o = try {
            JSONObject(text.removePrefix("\uFEFF").trim())
        } catch (_: Exception) {
            return null
        }
        val authorValue = o.opt("author")
        val author = if (authorValue is String) authorValue.substringBefore('<').substringBefore('(').trim()
        else if (authorValue is JSONObject) authorValue.optString("name", "") else ""
        val scripts = ArrayList<String>()
        val scriptsObject = o.optJSONObject("scripts")
        if (scriptsObject != null) {
            for (name in LIFECYCLE) if (scriptsObject.has(name)) scripts.add(name)
        }
        val name = o.opt("name")
        val version = o.opt("version")
        val description = o.opt("description")
        val homepage = o.opt("homepage")
        return PackageInfo(
            name = if (name is String) name.trim() else "",
            version = if (version is String) version.trim() else "",
            description = if (description is String) description else "",
            author = author,
            homepage = if (homepage is String) homepage else "",
            dependencies = o.optJSONObject("dependencies")?.length() ?: 0,
            installScripts = scripts,
        )
    }
}
