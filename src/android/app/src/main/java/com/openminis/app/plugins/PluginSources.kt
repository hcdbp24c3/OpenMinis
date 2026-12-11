package com.openminis.app.plugins

/**
 * [T-coding-m14-plugins] Turns what the user typed into the Install box into
 * archive URLs to try. Nothing here touches the network.
 *
 * A repository is fetched as a zip ARCHIVE over HTTPS, not cloned: it needs
 * no `git` in the sandbox and no chat session, the download is size-capped
 * before anything is unpacked, no git hook or submodule can be involved, and
 * the request follows Settings > Network like the app's other downloads.
 * The cost: public repositories only (no credentials are ever sent).
 *
 * Understood:
 *  - `owner/repo`, `owner/repo@ref`, `owner/repo/sub/folder`
 *  - `https://github.com/owner/repo[.git]`, `…/tree/<ref>[/sub/folder]`
 *  - `https://gitlab.com/group/repo[.git]`, `…/-/tree/<ref>[/sub/folder]`
 *  - `https://<gitea-or-forgejo-host>/owner/repo[.git]` (Codeberg and friends)
 *  - any `https://…/something.zip`
 * An optional `#sub/folder` at the end names the folder inside the archive.
 */
object PluginSources {
    const val KIND_ZIP = "zip"
    const val KIND_FOLDER = "folder"
    const val KIND_URL = "url"

    /** [T-coding-m15-plugins] An npm package: the label is the package name ([PluginNpm]). */
    const val KIND_NPM = "npm"

    /** [T-coding-m15-plugins] A zip at an https link that need not end in `.zip` (a marketplace `archive` entry). */
    const val KIND_ARCHIVE = "archive"

    class Remote(
        /** What is stored and shown as the source, without any `#sub/folder`. */
        val label: String,
        /** Archive URLs, most likely first. */
        val candidates: List<String>,
        val subdir: String,
        /** Fallback plugin id / name when the bundle does not name itself. */
        val fallbackName: String,
    )

    private val GITHUB_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$")
    private val REF = Regex("^[A-Za-z0-9][A-Za-z0-9._/-]{0,119}$")
    private val HOST = Regex("^[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$")

    /** Why [input] cannot be fetched, as a [PluginException]; else the URLs to try. */
    fun parse(input: String?): Remote {
        var text = (input ?: "").trim()
        if (text.isEmpty()) throw PluginException("Enter a repository like owner/repo, a repository link or a link to a .zip file.")
        if (text.length > 500) throw PluginException("That link is too long.")
        for (ch in text) {
            if (ch <= ' ' || ch == '\u007f') throw PluginException("The link may not contain spaces or control characters.")
        }
        var subdir = ""
        val hash = text.indexOf('#')
        if (hash >= 0) {
            subdir = text.substring(hash + 1).trim('/')
            text = text.substring(0, hash)
        }
        val query = text.indexOf('?')
        if (query >= 0) text = text.substring(0, query)

        if (!text.contains("://")) {
            if (text.startsWith("git@")) throw PluginException("SSH links are not supported. Use the https link of a public repository.")
            return shorthand(text, subdir)
        }
        val lower = text.lowercase()
        if (lower.startsWith("http://")) throw PluginException("Only https links are accepted.")
        if (!lower.startsWith("https://")) throw PluginException("Only https links are accepted.")
        val rest = text.substring("https://".length)
        val slash = rest.indexOf('/')
        val authority = if (slash < 0) rest else rest.substring(0, slash)
        var path = if (slash < 0) "" else rest.substring(slash + 1)
        // `…/owner/repo@ref`: the form this object writes as a stored source label.
        var labelRef = ""
        if (!path.lowercase().endsWith(".zip") && path.contains('@')) {
            labelRef = path.substringAfterLast('@')
            path = path.substringBeforeLast('@')
        }
        if (authority.contains('@')) throw PluginException("Links with a user name or token in them are not accepted.")
        val colon = authority.indexOf(':')
        val host = (if (colon < 0) authority else authority.substring(0, colon)).lowercase()
        val port = if (colon < 0) "" else authority.substring(colon + 1)
        if (!HOST.matches(host) || !host.contains('.')) throw PluginException("That link has no usable host name.")
        if (port.isNotEmpty() && (port.toIntOrNull() == null || port.toInt() !in 1..65535)) throw PluginException("That link has a bad port.")
        val origin = "https://" + host + (if (port.isEmpty()) "" else ":$port")
        val segments = path.split('/').filter { it.isNotEmpty() }
        for (s in segments) {
            if (s == "." || s == "..") throw PluginException("That link is not usable.")
        }

        if (path.lowercase().endsWith(".zip")) {
            val file = segments.last()
            val name = file.substring(0, file.length - 4)
            return Remote("$origin/" + segments.joinToString("/"), listOf("$origin/" + segments.joinToString("/")), checkSubdir(subdir), name)
        }
        if (host == "github.com" || host == "www.github.com") {
            if (segments.size < 2) throw PluginException("A GitHub link needs an owner and a repository.")
            val owner = segments[0]
            val repo = segments[1].removeSuffix(".git")
            var ref = labelRef
            var sub = subdir
            if (segments.size >= 4 && (segments[2] == "tree" || segments[2] == "blob")) {
                ref = segments[3]
                if (segments.size > 4 && sub.isEmpty()) sub = segments.subList(4, segments.size).joinToString("/")
            }
            return github(owner, repo, ref, sub)
        }
        if (host == "gitlab.com") {
            val dash = segments.indexOf("-")
            val repoParts = if (dash >= 0) segments.subList(0, dash) else segments
            if (repoParts.size < 2) throw PluginException("A GitLab link needs a group and a project.")
            val repo = repoParts.last().removeSuffix(".git")
            val project = (repoParts.subList(0, repoParts.size - 1) + repo).joinToString("/")
            var ref = labelRef
            var sub = subdir
            if (dash >= 0 && segments.size >= dash + 3 && segments[dash + 1] == "tree") {
                ref = segments[dash + 2]
                if (segments.size > dash + 3 && sub.isEmpty()) sub = segments.subList(dash + 3, segments.size).joinToString("/")
            }
            val refs = if (ref.isEmpty()) listOf("HEAD") else listOf(checkRef(ref))
            val urls = refs.map { "$origin/$project/-/archive/$it/$repo-$it.zip" }
            return Remote("$origin/$project" + refSuffix(ref), urls, checkSubdir(sub), repo)
        }
        // Gitea / Forgejo layout (Codeberg and self-hosted): /owner/repo[/src/branch/<ref>/…]
        if (segments.size < 2) throw PluginException("Give a repository link (https://host/owner/repo) or a link to a .zip file.")
        val owner = segments[0]
        val repo = segments[1].removeSuffix(".git")
        if (!GITHUB_NAME.matches(owner) || !GITHUB_NAME.matches(repo)) throw PluginException("That repository link is not usable.")
        var ref = labelRef
        var sub = subdir
        if (segments.size >= 5 && segments[2] == "src" && (segments[3] == "branch" || segments[3] == "tag" || segments[3] == "commit")) {
            ref = segments[4]
            if (segments.size > 5 && sub.isEmpty()) sub = segments.subList(5, segments.size).joinToString("/")
        }
        val refs = if (ref.isEmpty()) listOf("main", "master") else listOf(checkRef(ref))
        return Remote(
            "$origin/$owner/$repo" + refSuffix(ref),
            refs.map { "$origin/$owner/$repo/archive/$it.zip" },
            checkSubdir(sub),
            repo,
        )
    }

    private fun refSuffix(ref: String): String = if (ref.isEmpty()) "" else "@$ref"

    private fun shorthand(text: String, subdirIn: String): Remote {
        var body = text
        var ref = ""
        val at = body.indexOf('@')
        if (at >= 0) {
            ref = body.substring(at + 1)
            body = body.substring(0, at)
        }
        val parts = body.split('/').filter { it.isNotEmpty() }
        if (parts.size < 2) throw PluginException("Enter a repository like owner/repo, a repository link or a link to a .zip file.")
        var sub = subdirIn
        if (parts.size > 2 && sub.isEmpty()) sub = parts.subList(2, parts.size).joinToString("/")
        return github(parts[0], parts[1].removeSuffix(".git"), ref, sub)
    }

    private fun github(owner: String, repo: String, ref: String, subdir: String): Remote {
        if (!GITHUB_NAME.matches(owner) || !GITHUB_NAME.matches(repo)) throw PluginException("That is not a GitHub owner/repository name.")
        val r = if (ref.isEmpty()) "HEAD" else checkRef(ref)
        return Remote(
            "https://github.com/$owner/$repo" + refSuffix(ref),
            listOf("https://codeload.github.com/$owner/$repo/zip/$r"),
            checkSubdir(subdir),
            repo,
        )
    }

    private fun checkRef(ref: String): String {
        if (!REF.matches(ref) || ref.contains("..") || ref.contains("//")) throw PluginException("That branch or tag name is not usable.")
        return ref
    }

    private fun checkSubdir(subdir: String): String {
        val clean = subdir.trim('/')
        if (clean.isEmpty()) return ""
        val error = PluginArchive.entryPathError(clean)
        if (error != null) throw PluginException("The sub-folder is not usable ($error).")
        return clean
    }

    // ---------------------------------------------- [T-coding-m15-plugins]

    /**
     * Why [url] may not be fetched, or null when it may: a plain `https://`
     * link to a named host, with no user name or token in it and no
     * characters that do not belong in a link. Used for everything the
     * marketplace and npm code downloads.
     */
    fun httpsUrlError(url: String?): String? {
        val text = url ?: ""
        if (text.isEmpty()) return "the link is empty"
        if (text.length > 600) return "the link is too long"
        for (ch in text) {
            if (ch <= ' ' || ch == '\u007f' || ch == '\\' || ch == '"' || ch == '<' || ch == '>') return "the link contains a character that is not allowed"
        }
        if (!text.lowercase().startsWith("https://")) return "only https links are accepted"
        val rest = text.substring("https://".length)
        var end = rest.length
        for (stop in charArrayOf('/', '?', '#')) {
            val i = rest.indexOf(stop)
            if (i in 0 until end) end = i
        }
        val authority = rest.substring(0, end)
        if (authority.contains('@')) return "links with a user name or token in them are not accepted"
        val colon = authority.indexOf(':')
        val host = (if (colon < 0) authority else authority.substring(0, colon)).lowercase()
        val port = if (colon < 0) "" else authority.substring(colon + 1)
        if (!HOST.matches(host) || !host.contains('.')) return "the link has no usable host name"
        if (host.endsWith(".local") || host.endsWith(".localhost") || host.endsWith(".internal")) return "the link points at a local host"
        var numeric = true
        for (ch in host) if (ch != '.' && ch !in '0'..'9') numeric = false
        if (numeric) return "the link must use a host name, not a number"
        if (port.isNotEmpty() && (port.toIntOrNull() == null || port.toInt() !in 1..65535)) return "the link has a bad port"
        for (segment in rest.substring(end).substringBefore('?').substringBefore('#').split('/')) {
            if (segment == "..") return "the link contains \"..\""
        }
        return null
    }

    /** `owner/repo` and the branch, tag or commit ("" = default branch) of a GitHub label made by [parse]; null for anything else. */
    fun githubRepoOf(label: String?): Pair<String, String>? {
        val text = label ?: return null
        val prefix = "https://github.com/"
        if (!text.startsWith(prefix)) return null
        val rest = text.substring(prefix.length)
        val at = rest.indexOf('@')
        val repo = if (at < 0) rest else rest.substring(0, at)
        val ref = if (at < 0) "" else rest.substring(at + 1)
        val parts = repo.split('/')
        if (parts.size != 2 || !GITHUB_NAME.matches(parts[0]) || !GITHUB_NAME.matches(parts[1])) return null
        if (ref.isNotEmpty() && (!REF.matches(ref) || ref.contains("..") || ref.contains("//"))) return null
        return Pair(repo, ref)
    }

    /** Where GitHub tells which commit a branch or tag is at right now (answers with the 40-character id as plain text). */
    fun githubCommitUrl(repo: String, ref: String): String =
        "https://api.github.com/repos/$repo/commits/" + (if (ref.isEmpty()) "HEAD" else ref)

    /**
     * Split a stored label back into what [parse] takes, so an update asks
     * for the same thing the install did.
     */
    fun updateInput(label: String, subdir: String): String = if (subdir.isEmpty()) label else "$label#$subdir"
}
