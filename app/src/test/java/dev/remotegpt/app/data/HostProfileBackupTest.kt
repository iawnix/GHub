package dev.remotegpt.app.data

import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.SshEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HostProfileBackupTest {
    private val profile = HostProfile(
        id = "local-profile-id", name = "Example server",
        endpoint = SshEndpoint("2001:db8::1", 2222, "operator", "local-endpoint-id", AuthKind.PRIVATE_KEY),
        jumps = listOf(
            SshEndpoint("first.example", 22, "alice", "local-first-id", AuthKind.PASSWORD),
            SshEndpoint("second.example", 2200, "bob", "local-second-id", AuthKind.INTERACTIVE),
        ),
        codexPath = "/opt/bin/codex", socketPath = "/tmp/codex.sock", defaultCwd = "/home/operator/project",
    )

    @Test fun roundTripPreservesConnectionSettingsWithFreshIds() {
        val bytes = HostProfileBackup.encode(listOf(profile))
        val json = bytes.decodeToString()
        assertFalse(json.contains("local-"))
        assertFalse(json.contains("credentialId"))
        assertFalse(json.contains("privateKey"))
        val restored = HostProfileBackup.decode(bytes.inputStream()).newProfiles(emptyList()).single()

        assertNotEquals(profile.id, restored.id)
        assertNotEquals(profile.endpoint.credentialId, restored.endpoint.credentialId)
        assertTrue(profile.jumps.zip(restored.jumps).all { (before, after) -> before.credentialId != after.credentialId })
        assertEquals(json, HostProfileBackup.encode(listOf(restored)).decodeToString())
    }

    @Test fun mergeSkipsIdenticalSettingsAndPreservesDistinctRoutesWithTheSameName() {
        val other = profile.copy(endpoint = profile.endpoint.copy(port = 2223))
        val backup = HostProfileBackup.decode(HostProfileBackup.encode(listOf(profile, other, other)).inputStream())
        val added = backup.newProfiles(listOf(profile.copy(id = "another-device-id")))

        assertEquals(listOf(2223), added.map { it.endpoint.port })
        assertTrue(backup.newProfiles(listOf(profile) + added).isEmpty())
    }

    @Test fun decodeRejectsUnsupportedVersionsInvalidPortsAndCredentialFields() {
        val backup = HostProfileBackup.encode(listOf(profile, profile.copy(name = "Another server"))).decodeToString()
        val invalid = listOf(
            backup.replace("\"version\": 1", "\"version\": 2"),
            backup.replace("\"port\": 2222", "\"port\": 65536"),
            backup.replace("\"username\": \"operator\"", "\"username\": \"operator\", \"password\": \"example\""),
        )
        invalid.forEach { json ->
            assertThrows(IllegalArgumentException::class.java) { HostProfileBackup.decode(json.byteInputStream()) }
        }
    }

    @Test fun decodeRejectsOversizedFiles() {
        val oversized = ByteArray(1024 * 1024 + 1) { ' '.code.toByte() }
        assertThrows(IllegalArgumentException::class.java) { HostProfileBackup.decode(oversized.inputStream()) }
    }
}
