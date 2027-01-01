package dev.remotegpt.app.data

import dev.remotegpt.app.HostProfilePolicy
import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.Credential
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.SshEndpoint
import java.io.InputStream
import java.util.Locale

/** Keep one wipeable buffer, plus one byte to detect oversize files even on Android 10. */
internal fun readPrivateKey(input: InputStream): String {
    val bytes = ByteArray(65_537)
    try {
        var size = 0
        while (size < bytes.size) {
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) break
            require(count > 0)
            size += count
        }
        require(size in 1 until bytes.size)
        val key = bytes.decodeToString(endIndex = size, throwOnInvalidSequence = true).removePrefix("\uFEFF").trim()
        val header = key.substringBefore('\n').trimEnd()
        require('\u0000' !in key && header.startsWith("-----BEGIN ") && header.endsWith("PRIVATE KEY-----") &&
            key.endsWith(header.replaceFirst("BEGIN", "END")))
        return key.replace("\r\n", "\n") + "\n"
    } finally { bytes.fill(0) }
}

// A wildcard can reuse one pattern for hundreds of aliases and every jump.
// Stop expansion before allocating repeated copies of long host or user names.
private fun String.expand(vararg tokens: Pair<Char, String>): String? {
    if ('%' !in this) return takeIf { it.length <= 1024 }
    val result = StringBuilder()
    var i = 0
    while (i < length) {
        val ch = this[i++]
        if (ch != '%') result.append(ch)
        else {
            val code = getOrNull(i++) ?: return null
            result.append(tokens.firstOrNull { it.first == code }?.second ?: return null)
        }
        if (result.length > 1024) return null
    }
    return result.toString()
}

private const val IDENTITY_DIRECTORY = "~/.ssh/"

// Only a literal directory in the config may opt a filename into folder matching.
private fun introducesIdentityDirectory(pattern: String, expanded: String): Boolean =
    !pattern.replace('\\', '/').startsWith(IDENTITY_DIRECTORY) &&
        expanded.replace('\\', '/').startsWith(IDENTITY_DIRECTORY)

/** Only exact names directly under ~/.ssh can be linked from a user-selected directory. */
internal fun identityFileName(path: String): String? {
    val normalized = path.replace('\\', '/')
    if (!normalized.startsWith(IDENTITY_DIRECTORY)) return null
    val name = normalized.removePrefix(IDENTITY_DIRECTORY)
    if (name.isBlank() || name.length > 255 || name.startsWith('.') ||
        name.any { it in "/%$" || it.isISOControl() }) return null
    val stem = name.lowercase(Locale.ROOT).substringBefore('.')
    if (stem in setOf("config", "authorized_keys", "known_hosts", "known_hosts2", "environment", "rc") ||
        name.endsWith(".pub", ignoreCase = true)) return null
    return name
}

private fun SshEndpoint.effectiveUser(defaultUser: String) = username.ifBlank { defaultUser.trim() }

/** IdentityFile values are picker hints. They never become filesystem paths or commands. */
internal class OpenSshConfig private constructor(
    val entries: List<Entry>, val skipped: Int, val partial: Boolean,
) {
    class Entry(val profile: HostProfile, private val identityPatterns: Map<String, String>) {
        val endpoints get() = profile.jumps + profile.endpoint
        val keys get() = keysFor("")

        /** A missing user must never turn an IdentityFile pattern into a different, shorter filename. */
        fun keysFor(defaultUser: String): Map<String, String> = buildMap {
            for (endpoint in endpoints) {
                val pattern = identityPatterns[endpoint.credentialId] ?: continue
                if ("%r" !in pattern) {
                    put(endpoint.credentialId, pattern)
                    continue
                }
                val user = endpoint.effectiveUser(defaultUser)
                // Substitution cannot create a directory, a token or an environment reference.
                if (user.length > 255 || user.isBlank() || user.any { it.isISOControl() || it in "/\\%$" }) continue
                val path = pattern.expand('r' to user) ?: continue
                if (!introducesIdentityDirectory(pattern, path)) put(endpoint.credentialId, path)
            }
        }
    }

    // Each selected endpoint stores its own encrypted copy, even when paths are shared.
    fun fitsCredentialBudget(selected: Set<String>, mapped: Map<String, Credential>, defaultUser: String): Boolean {
        if (mapped.isEmpty()) return true
        var remaining = MAX_KEY_CHARS
        for (entry in entries) {
            if (entry.profile.name !in selected) continue
            for (path in entry.keysFor(defaultUser).values) {
                val value = mapped[path] ?: continue
                remaining -= value.privateKey.length + value.passphrase.length
                if (remaining < 0) return false
            }
        }
        return true
    }

    fun plan(
        selected: Set<String>, mapped: Map<String, Credential>, existing: List<HostProfile>, defaultUser: String,
    ): RestorePlan {
        fun HostProfile.route() = name to (jumps + endpoint).map { it.copy(credentialId = "") }
        require(selected.isNotEmpty() && entries.map { it.profile.name }.containsAll(selected))
        require(fitsCredentialBudget(selected, mapped, defaultUser))
        val known = existing.mapTo(mutableSetOf()) { it.route() }
        val hosts = mutableListOf<HostProfile>()
        val credentials = mutableMapOf<String, Credential>()
        fun resolve(endpoint: SshEndpoint): SshEndpoint {
            val user = endpoint.effectiveUser(defaultUser)
            require(user.isNotBlank() && user.length <= 255 && user.none { it.isWhitespace() || it.isISOControl() })
            return endpoint.copy(username = user)
        }
        for (entry in entries) {
            val source = entry.profile
            if (source.name !in selected) continue
            val profile = source.copy(endpoint = resolve(source.endpoint), jumps = source.jumps.map(::resolve))
            if (!known.add(profile.route())) continue
            hosts += profile
            for ((id, path) in entry.keysFor(defaultUser)) {
                mapped[path]?.takeIf { it.privateKey.isNotBlank() }?.let {
                    credentials[id] = HostProfilePolicy.scrubCredential(AuthKind.PRIVATE_KEY, it)
                }
            }
        }
        return RestorePlan(hosts, credentials, emptySet(), emptySet(), selected.size - hosts.size)
    }

    companion object {
        const val MAX_BYTES = 512 * 1024
        const val MAX_KEY_CHARS = 8 * 1024 * 1024
        fun parse(source: String): OpenSshConfig = Parser().parse(source)
    }

    private class Section(val patterns: List<String>) {
        val fields = mutableMapOf<String, String>()
        fun matches(name: String): Boolean {
            var positive = false
            for (p in patterns) {
                val negative = p.startsWith('!')
                if (!glob(p.removePrefix("!"), name)) continue
                if (negative) return false
                positive = true
            }
            return positive
        }

        // Match only OpenSSH's '*' and '?'. Config text must never become a regular expression.
        private fun glob(pattern: String, name: String): Boolean {
            var i = 0
            var j = 0
            var star = -1
            var restart = 0
            while (j < name.length) {
                when {
                    i < pattern.length && pattern[i] == '*' -> { star = i++; restart = j }
                    i < pattern.length && (pattern[i] == '?' || pattern[i].equals(name[j], true)) -> { i++; j++ }
                    star >= 0 -> { i = star + 1; j = ++restart }
                    else -> return false
                }
            }
            return pattern.substring(i).all { it == '*' }
        }
    }

    private class Parser {
        private val sections = mutableListOf(Section(listOf("*")))
        private val aliases = linkedSetOf<String>()
        private var partial = false
        private val supported = setOf("hostname", "user", "port", "identityfile", "proxyjump", "proxycommand",
            "preferredauthentications", "pubkeyauthentication", "passwordauthentication", "kbdinteractiveauthentication")
        private val cache = mutableMapOf<String, Map<String, String>>()
        private val jumpAddress = Regex("""(?:\[([^\]]+)]|([^:\[\]]+))(?::(\d+))?""")

        fun parse(source: String): OpenSshConfig {
            require(source.length <= MAX_BYTES && '\u0000' !in source && !source.contains("PRIVATE KEY-----"))
            require(source.encodeToByteArray().size <= MAX_BYTES)
            var section: Section? = sections.first()
            for (raw in source.removePrefix("\uFEFF").lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith('#')) continue
                require(line.length <= 8192)
                val name = line.takeWhile { it != '=' && !it.isWhitespace() }.lowercase(Locale.ROOT)
                val rest = line.drop(name.length).trimStart().removePrefix("=").trimStart()
                when (name) {
                    "host" -> {
                        val names = words(rest)
                        require(names.isNotEmpty() && names.all { it.length in 1..255 })
                        require(sections.size <= 512 && names.size <= 64)
                        section = Section(names).also(sections::add)
                        aliases += names.filterNot { it.startsWith('!') || '*' in it || '?' in it }
                        require(aliases.size <= 256)
                    }
                    "match" -> { partial = true; section = null }
                    "identitiesonly" -> Unit // No ssh-agent. GHub only submits the chosen credential.
                    in supported -> {
                        val current = section ?: continue
                        val value = try {
                            words(rest).singleOrNull().orEmpty()
                        } catch (e: IllegalArgumentException) {
                            // An invalid route or identity rejects only aliases using that value.
                            if (name != "identityfile" && name != "proxycommand" && name != "proxyjump") throw e
                            ""
                        }
                        if (name == "proxycommand") {
                            // Both proxy directives compete for the same first matching value.
                            // Only a single "none" token may request a direct connection.
                            current.fields.putIfAbsent("proxyjump", if (value.equals("none", true)) "none" else "")
                        } else if (current.fields.putIfAbsent(name, value) != null && name == "identityfile") {
                            partial = true
                        }
                    }
                    else -> partial = true // Include, ForwardAgent, RemoteCommand etc. are never evaluated.
                }
            }
            val entries = aliases.mapNotNull { alias ->
                try {
                    val endpoints = mutableListOf<SshEndpoint>()
                    val keys = mutableMapOf<String, String>()
                    resolve(alias, null, null, mutableSetOf(), endpoints, keys)
                    Entry(HostProfile(name = alias, endpoint = endpoints.last(), jumps = endpoints.dropLast(1)), keys)
                } catch (_: IllegalArgumentException) { null }
            }
            require(entries.isNotEmpty())
            return OpenSshConfig(entries, aliases.size - entries.size, partial)
        }

        private fun options(alias: String) = cache.getOrPut(alias) {
            require(cache.size < 768)
            val options = mutableMapOf<String, String>()
            for (section in sections) if (section.matches(alias)) {
                for ((key, value) in section.fields) {
                    if (key == "identityfile" && options.containsKey(key)) partial = true
                    options.putIfAbsent(key, value)
                }
            }
            options
        }

        private fun resolve(
            alias: String, userOverride: String?, portOverride: String?, visited: MutableSet<String>,
            endpoints: MutableList<SshEndpoint>, keys: MutableMap<String, String>,
            useConfiguredProxy: Boolean = true,
        ) {
            require(alias.length in 1..255 && visited.add(alias.lowercase(Locale.ROOT)) && visited.size <= 33)
            val opts = options(alias)
            val host = requireNotNull((opts["hostname"] ?: alias).expand('h' to alias)).removeSurrounding("[", "]")
            val user = userOverride ?: opts["user"].orEmpty()
            val port = (portOverride ?: opts["port"] ?: "22").toIntOrNull()
            require(port != null && port in 1..65535 && host.isNotBlank() && host.length <= 255 && user.length <= 255)
            require((alias + user + host).none { it.isWhitespace() || it.isISOControl() || it in "%/$" })
            // For -J a,b the implicit connection to b already has -J a.
            // Only the first hop may inherit its own ProxyJump from config.
            val route = if (useConfiguredProxy) opts["proxyjump"] else null
            if (route != null && !route.equals("none", true)) {
                require(route.isNotEmpty())
                for ((index, jump) in route.split(',').withIndex()) {
                    val value = jump.removePrefix("ssh://")
                    val login = if ('@' in value) value.substringBefore('@').also { require(it.isNotEmpty() && ':' !in it) } else null
                    val address = value.substringAfter('@')
                    require('@' !in address)
                    val match = jumpAddress.matchEntire(address)
                    requireNotNull(match)
                    resolve(match.groupValues[1].ifEmpty { match.groupValues[2] }, login, match.groups[3]?.value,
                        visited, endpoints, keys, useConfiguredProxy = index == 0)
                }
            }
            val identity = opts["identityfile"]?.also {
                require(it.isNotBlank() && it.none(Char::isISOControl))
            }?.takeUnless { it.equals("none", true) }
            val preferences = opts["preferredauthentications"]?.lowercase(Locale.ROOT)?.split(',')
                ?: listOf("publickey", "password", "keyboard-interactive")
            val auth = preferences.firstNotNullOfOrNull {
                when {
                    it == "publickey" && !opts["pubkeyauthentication"].equals("no", true) &&
                        (identity != null || "preferredauthentications" in opts || opts["passwordauthentication"].equals("no", true)) -> AuthKind.PRIVATE_KEY
                    it == "password" && !opts["passwordauthentication"].equals("no", true) -> AuthKind.PASSWORD
                    it == "keyboard-interactive" && !opts["kbdinteractiveauthentication"].equals("no", true) -> AuthKind.INTERACTIVE
                    else -> null
                }
            } ?: throw IllegalArgumentException()
            val endpoint = SshEndpoint(host, port, user, auth = auth)
            if (auth == AuthKind.PRIVATE_KEY && identity != null) {
                val hint = identity.expand('h' to host, 'n' to alias, 'p' to port.toString(), 'r' to "%r")
                if (hint == null || '$' in hint || introducesIdentityDirectory(identity, hint)) {
                    partial = true
                } else keys[endpoint.credentialId] = hint
            }
            endpoints += endpoint
        }

        private fun words(input: String): List<String> {
            val result = mutableListOf<String>()
            val token = StringBuilder()
            var quote: Char? = null
            var quoted = false
            fun flush() {
                // An empty quoted argument still counts when checking the number of values.
                if (quoted || token.isNotEmpty()) result += token.toString()
                token.clear()
                quoted = false
            }
            var i = 0
            while (i < input.length) {
                val ch = input[i++]
                when {
                    ch == '\\' && i < input.length && input[i] in " \"'\\#" -> token.append(input[i++])
                    quote == ch -> quote = null
                    quote != null -> token.append(ch)
                    ch == '"' || ch == '\'' -> { quote = ch; quoted = true }
                    ch == '#' -> break
                    ch.isWhitespace() -> flush()
                    else -> token.append(ch)
                }
            }
            require(quote == null)
            flush()
            return result
        }
    }
}
