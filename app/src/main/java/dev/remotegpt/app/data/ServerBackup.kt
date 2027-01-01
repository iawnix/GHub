package dev.remotegpt.app.data

import dev.remotegpt.app.HostProfilePolicy
import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.Credential
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.SshEndpoint
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Only newly allocated credential IDs may be touched until all host rows are committed in Room. */
internal class RestorePlan(
    val hosts: List<HostProfile>, val secrets: Map<String, Credential>,
    val retiredIds: Set<String>, val replacements: Set<String>, val skipped: Int,
) {
    // The caller keeps this short commit non-cancellable. No picker or password prompt runs here.
    suspend fun commit(save: (String, Credential) -> Unit, remove: (String) -> Unit, writeHosts: suspend () -> Unit): Boolean {
        val staged = mutableListOf<String>()
        try {
            for ((id, value) in secrets) {
                staged += id // A storage provider can report failure even after writing.
                save(id, value)
            }
            writeHosts()
        } catch (e: Exception) {
            staged.forEach { runCatching { remove(it) } }
            throw e
        }
        // Never roll back committed host rows if deletion of an unreferenced encrypted record fails.
        var clean = true
        for (id in retiredIds) {
            try { remove(id) } catch (_: Exception) { clean = false }
        }
        return clean
    }
}

// Keep credentials out of HostProfile, Room, Intent extras and saved state.
@Serializable private class PortableSecret(val key: String, val password: String, val passphrase: String) {
    fun forEndpoint(endpoint: SshEndpoint) =
        HostProfilePolicy.scrubCredential(endpoint.auth, Credential(key, password, passphrase))
}

@Serializable private class Payload(val settings: String, val credentials: List<List<PortableSecret>>)

internal class ServerBackup private constructor(
    private val settings: HostProfileBackup, private val credentials: List<List<PortableSecret>>?,
) {
    private fun HostProfile.route() = name to (jumps + endpoint).map { it.copy(credentialId = "") }

    fun plan(existing: List<HostProfile>, overwrite: Boolean): RestorePlan {
        val entries = settings.indexedProfiles(if (overwrite) emptyList() else existing)
        val byRoute = if (overwrite) existing.groupBy { it.route() } else emptyMap()
        val replacements = mutableSetOf<String>()
        val writes = mutableMapOf<String, Credential>()
        val hosts = entries.map { (index, incoming) ->
            val matches = byRoute[incoming.route()].orEmpty()
            val exact = matches.filter { it.codexPath == incoming.codexPath &&
                it.socketPath == incoming.socketPath && it.defaultCwd == incoming.defaultCwd }
            val candidates = exact.ifEmpty { matches }
            if (candidates.size > 1) throw AmbiguousRestore()
            val old = candidates.singleOrNull()
            if (old != null && !replacements.add(old.id)) throw AmbiguousRestore()
            val prior = old?.let { it.jumps + it.endpoint }
            val endpoints = (incoming.jumps + incoming.endpoint).mapIndexed { i, endpoint ->
                val secret = credentials?.get(index)?.get(i)?.forEndpoint(endpoint)
                if (endpoint.auth == AuthKind.INTERACTIVE) endpoint
                else if (secret == null || HostProfilePolicy.shouldRemoveSecret(endpoint.auth, secret) ||
                    endpoint.auth == AuthKind.PRIVATE_KEY && secret.privateKey.isBlank()) {
                    prior?.get(i) ?: endpoint
                } else endpoint.also { writes[it.credentialId] = secret }
            }
            incoming.copy(id = old?.id ?: incoming.id, endpoint = endpoints.last(), jumps = endpoints.dropLast(1))
        }
        fun ids(list: List<HostProfile>) = list.flatMap { it.jumps + it.endpoint }.mapTo(mutableSetOf()) { it.credentialId }
        val retired = ids(existing) - ids(existing.filterNot { it.id in replacements } + hosts)
        return RestorePlan(hosts, writes, retired, replacements, settings.profileCount - hosts.size)
    }

    class AmbiguousRestore : IllegalArgumentException()

    companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
        // V1 fixes the KDF, work factor and field lengths. No parameters are trusted from storage.
        private val magic = "GHUBSSH".encodeToByteArray()
        private val header = magic + 1.toByte()
        private const val SALT = 16
        private const val NONCE = 12
        private val random = SecureRandom()

        fun encrypted(file: ByteArray) = file.size >= magic.size && magic.indices.all { file[it] == magic[it] }

        private fun cipher(mode: Int, password: CharArray, salt: ByteArray, iv: ByteArray): Cipher {
            require(password.size in 10..512 && password.any { !it.isWhitespace() })
            val spec = PBEKeySpec(password, salt, 600_000, 256)
            val bytes = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
                finally { spec.clearPassword() }
            return try {
                Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(mode, SecretKeySpec(bytes, "AES"), GCMParameterSpec(128, iv))
                    updateAAD(header)
                }
            } finally { bytes.fill(0) }
        }

        fun encrypt(profiles: List<HostProfile>, password: CharArray, read: (String) -> Credential): ByteArray {
            val salt = ByteArray(SALT).also(random::nextBytes)
            val iv = ByteArray(NONCE).also(random::nextBytes)
            var budget = MAX_BYTES
            val payload = Payload(HostProfileBackup.encode(profiles).decodeToString(), profiles.map { host ->
                (host.jumps + host.endpoint).map { endpoint ->
                    val secret = if (endpoint.auth == AuthKind.INTERACTIVE) Credential()
                        else HostProfilePolicy.scrubCredential(endpoint.auth, read(endpoint.credentialId))
                    // Bound the materialized credentials even when many profiles share a large key.
                    budget -= secret.privateKey.length + secret.password.length + secret.passphrase.length
                    require(budget >= 0)
                    PortableSecret(secret.privateKey, secret.password, secret.passphrase)
                }
            })
            val plain = Json.encodeToString(payload).encodeToByteArray()
            return try {
                require(plain.size + header.size + SALT + NONCE + 16 <= MAX_BYTES)
                header + salt + iv + cipher(Cipher.ENCRYPT_MODE, password, salt, iv).doFinal(plain)
            } finally { plain.fill(0) }
        }

        fun decode(file: ByteArray, password: CharArray?): ServerBackup {
            require(file.size <= MAX_BYTES)
            if (!encrypted(file)) {
                require(password == null)
                return ServerBackup(HostProfileBackup.decode(file.inputStream()), null)
            }
            val nonceStart = header.size + SALT
            val start = nonceStart + NONCE
            require(file.size >= start + 16 && file.copyOfRange(0, header.size).contentEquals(header))
            val plain = cipher(Cipher.DECRYPT_MODE, requireNotNull(password),
                file.copyOfRange(header.size, nonceStart), file.copyOfRange(nonceStart, start))
                .doFinal(file, start, file.size - start)
            try {
                val payload = Json.decodeFromString<Payload>(plain.decodeToString(throwOnInvalidSequence = true))
                val settings = HostProfileBackup.decode(payload.settings.byteInputStream())
                settings.validateCredentialCounts(payload.credentials.map { it.size })
                return ServerBackup(settings, payload.credentials)
            } finally { plain.fill(0) }
        }
    }
}
