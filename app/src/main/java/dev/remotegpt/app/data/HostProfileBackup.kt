package dev.remotegpt.app.data

import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.SshEndpoint
import dev.remotegpt.client.readLimited
import java.io.InputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal class HostProfileBackup private constructor(
    private val format: String,
    private val version: Int,
    private val profiles: List<Profile>,
) {
    fun newProfiles(existing: List<HostProfile>) = indexedProfiles(existing).map { it.value }

    // Encrypted backups store credentials in a separate list at the original profile index.
    internal fun indexedProfiles(existing: List<HostProfile>): List<IndexedValue<HostProfile>> = buildList {
        // Identical settings can belong to separate connections and credentials.
        val matches = existing.groupingBy(::backupProfile).eachCount().toMutableMap()
        for ((index, profile) in profiles.withIndex()) {
            val count = matches[profile] ?: 0
            if (count > 0) matches[profile] = count - 1
            else add(IndexedValue(index, profile.toHostProfile()))
        }
    }

    internal val profileCount get() = profiles.size

    internal fun validateCredentialCounts(counts: List<Int>) {
        require(profiles.size == counts.size && profiles.indices.all { counts[it] == profiles[it].jumps.size + 1 })
    }

    // Keep the backup schema independent of device-specific profile and credential IDs.
    @Serializable
    private data class Profile(
        val name: String,
        val endpoint: Endpoint,
        val jumps: List<Endpoint>,
        val codexPath: String,
        val socketPath: String,
        val defaultCwd: String,
    ) {
        fun toHostProfile() = HostProfile(
            name = name, endpoint = endpoint.toSshEndpoint(), jumps = jumps.map { it.toSshEndpoint() },
            codexPath = codexPath, socketPath = socketPath, defaultCwd = defaultCwd,
        )

        fun validate() {
            require(name.isNotBlank())
            require(codexPath.isNotBlank())
            require(listOf(name, codexPath, socketPath, defaultCwd).all { value -> value.none(Char::isISOControl) })
            require(jumps.size <= 32 && (jumps + endpoint).all {
                it.host.isNotBlank() && it.username.isNotBlank() && it.port in 1..65535 &&
                    it.host.none(Char::isISOControl) && it.username.none(Char::isISOControl)
            })
        }
    }

    @Serializable
    private data class Endpoint(val host: String, val port: Int, val username: String, val auth: AuthKind) {
        fun toSshEndpoint() = SshEndpoint(host = host, port = port, username = username, auth = auth)
    }

    companion object {
        private const val FORMAT = "ghub-ssh-profiles"
        private const val VERSION = 1
        private const val MAX_BYTES = 1024 * 1024
        private val json = Json { prettyPrint = true }

        fun encode(profiles: List<HostProfile>): ByteArray {
            val entries = profiles.map { backupProfile(it).also(Profile::validate) }
            return json.encodeToString(HostProfileBackup(FORMAT, VERSION, entries))
                .encodeToByteArray().also { require(it.size <= MAX_BYTES) }
        }

        fun decode(input: InputStream): HostProfileBackup {
            val backup = json.decodeFromString<HostProfileBackup>(
                readLimited(input, MAX_BYTES).decodeToString(throwOnInvalidSequence = true),
            )
            require(backup.format == FORMAT && backup.version == VERSION)
            backup.profiles.forEach { it.validate() }
            return backup
        }

        private fun backupProfile(profile: HostProfile) = Profile(
            name = profile.name, endpoint = backupEndpoint(profile.endpoint), jumps = profile.jumps.map(::backupEndpoint),
            codexPath = profile.codexPath, socketPath = profile.socketPath, defaultCwd = profile.defaultCwd,
        )

        private fun backupEndpoint(endpoint: SshEndpoint) = Endpoint(endpoint.host, endpoint.port, endpoint.username, endpoint.auth)
    }
}
