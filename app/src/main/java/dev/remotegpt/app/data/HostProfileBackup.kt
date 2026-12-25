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
    fun newProfiles(existing: List<HostProfile>): List<HostProfile> {
        val known = existing.mapTo(mutableSetOf(), ::backupProfile)
        return profiles.filter(known::add).map { it.toHostProfile() }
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
            require(codexPath.isNotBlank() && '\n' !in codexPath)
            require((jumps + endpoint).all { it.host.isNotBlank() && it.username.isNotBlank() && it.port in 1..65535 })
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

        fun encode(profiles: List<HostProfile>): ByteArray =
            json.encodeToString(HostProfileBackup(FORMAT, VERSION, profiles.map(::backupProfile)))
                .encodeToByteArray().also { require(it.size <= MAX_BYTES) }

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
