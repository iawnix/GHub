package dev.remotegpt.app.data

import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.SshEndpoint
import dev.remotegpt.client.wireJson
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
        val backup = HostProfileBackup.decode(HostProfileBackup.encode(listOf(profile, other)).inputStream())
        val added = backup.newProfiles(listOf(profile.copy(id = "another-device-id")))

        assertEquals(listOf(2223), added.map { it.endpoint.port })
        assertTrue(backup.newProfiles(listOf(profile) + added).isEmpty())
    }

    @Test fun restorePreservesSeparateConnectionsWithIdenticalSettings() {
        val other = profile.copy(id = "second-profile-id",
            endpoint = profile.endpoint.copy(credentialId = "second-endpoint-id"))
        val bytes = HostProfileBackup.encode(listOf(profile, other))
        val backup = HostProfileBackup.decode(bytes.inputStream())
        val restored = backup.newProfiles(emptyList())
        assertEquals(2, restored.size)
        assertNotEquals(restored[0].id, restored[1].id)
        assertNotEquals(restored[0].endpoint.credentialId, restored[1].endpoint.credentialId)
        assertEquals(bytes.decodeToString(), HostProfileBackup.encode(restored).decodeToString())

        val added = backup.newProfiles(listOf(profile)).single()
        assertNotEquals(profile.id, added.id)
        assertTrue(backup.newProfiles(listOf(profile, added)).isEmpty())
    }

    @Test fun legacySavedProfileAndVersionOneBackupUseTheSameDefaults() {
        val stored = wireJson.decodeFromString<HostProfile>(
            """{"name":"Legacy","endpoint":{"host":"old.example","username":"operator"}}""",
        )
        val versionOne = """
            {
                "format": "ghub-ssh-profiles",
                "version": 1,
                "profiles": [
                    {
                        "name": "Legacy",
                        "endpoint": {"host":"old.example","port":22,"username":"operator","auth":"PRIVATE_KEY"},
                        "jumps": [],
                        "codexPath": "codex",
                        "socketPath": "",
                        "defaultCwd": ""
                    }
                ]
            }
        """.trimIndent()
        val restored = HostProfileBackup.decode(versionOne.byteInputStream()).newProfiles(emptyList()).single()
        assertEquals(HostProfileBackup.encode(listOf(stored)).decodeToString(),
            HostProfileBackup.encode(listOf(restored)).decodeToString())
    }

    @Test fun exportRejectsProfilesItWouldNotRestore() {
        val invalid = profile.copy(jumps = listOf(profile.jumps.first().copy(port = 0)))
        assertThrows(IllegalArgumentException::class.java) { HostProfileBackup.encode(listOf(profile, invalid)) }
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

    @Test fun v1RejectsControlCharactersAndExcessiveJumpChainsForImportAndExport() {
        val json = HostProfileBackup.encode(listOf(profile)).decodeToString()
        val corrupt = listOf("Example server", "alice", "first.example", "/opt/bin/codex", "/tmp/codex.sock",
            "/home/operator/project").map { text -> json.replace(text, text + "\\u0000") }
        for (data in corrupt) {
            assertThrows(IllegalArgumentException::class.java) { HostProfileBackup.decode(data.byteInputStream()) }
        }
        for (host in listOf(profile.copy(name = "Misleading\nname"), profile.copy(jumps = List(33) { profile.jumps.first() }))) {
            assertThrows(IllegalArgumentException::class.java) { HostProfileBackup.encode(listOf(host)) }
        }
        val limit = profile.copy(jumps = List(32) { profile.jumps.first() })
        val max = HostProfileBackup.encode(listOf(limit))
        assertEquals(32, HostProfileBackup.decode(max.inputStream()).newProfiles(emptyList()).single().jumps.size)
    }

    @Test fun decodeRejectsOversizedFiles() {
        val oversized = ByteArray(1024 * 1024 + 1) { ' '.code.toByte() }
        assertThrows(IllegalArgumentException::class.java) { HostProfileBackup.decode(oversized.inputStream()) }
    }
}
