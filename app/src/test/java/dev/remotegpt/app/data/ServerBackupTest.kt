package dev.remotegpt.app.data

import dev.remotegpt.app.HostProfilePolicy
import dev.remotegpt.client.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class ServerBackupTest {
    private val target = HostProfile(name = "GPU", endpoint = SshEndpoint("gpu.example", 22, "test"),
        jumps = listOf(SshEndpoint("jump.example", 2222, "test", auth = AuthKind.PASSWORD)),
        defaultCwd = "/experiments", socketPath = "/run/daemon")
    private val password by lazy { UUID.randomUUID().toString().toCharArray() }

    @Test fun fullBackupAuthenticatesAndRemapsEveryCredential() {
        val values = mapOf(
            target.endpoint.credentialId to Credential(privateKey = UUID.randomUUID().toString(), passphrase = UUID.randomUUID().toString()),
            target.jumps.single().credentialId to Credential(password = UUID.randomUUID().toString()),
        )
        val file = ServerBackup.encrypt(listOf(target), password, values::getValue)
        assertTrue(ServerBackup.encrypted(file))
        assertFalse(file.decodeToString().contains(target.endpoint.host))
        assertFalse(file.decodeToString().contains(values.getValue(target.endpoint.credentialId).privateKey))
        assertFalse(file.contentEquals(ServerBackup.encrypt(listOf(target), password, values::getValue)))
        val plan = ServerBackup.decode(file, password).plan(emptyList(), overwrite = false)
        val copy = plan.hosts.single()
        assertNotEquals(target.id, copy.id)
        assertEquals(values[target.endpoint.credentialId], plan.secrets[copy.endpoint.credentialId])
        assertEquals(values[target.jumps.single().credentialId], plan.secrets[copy.jumps.single().credentialId])
        assertTrue(plan.secrets.keys.intersect(values.keys).isEmpty())
        assertThrows(AEADBadTagException::class.java) { ServerBackup.decode(file, UUID.randomUUID().toString().toCharArray()) }
        file[file.lastIndex] = (file.last().toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java) { ServerBackup.decode(file, password) }
    }

    @Test fun ordinaryV1ImportMatchesTheUpstreamDuplicateCounts() {
        val other = target.copy(endpoint = target.endpoint.copy(port = 23))
        val data = ServerBackup.decode(HostProfileBackup.encode(listOf(target, target, other)), null)
        val plan = data.plan(listOf(target), false)
        assertEquals(listOf(22, 23), plan.hosts.map { it.endpoint.port })
        assertTrue(plan.secrets.isEmpty())
        assertTrue(plan.retiredIds.isEmpty())
        assertEquals(1, plan.skipped)
        assertTrue(data.plan(plan.hosts + target, false).hosts.isEmpty())
    }

    @Test fun plainImportOnlyOverwritesAnUnambiguousRoute() {
        val other = target.copy(endpoint = target.endpoint.copy(port = 23))
        val data = ServerBackup.decode(HostProfileBackup.encode(listOf(target, other)), null)
        val existing = target.copy(defaultCwd = "/old")
        val plan = data.plan(listOf(existing), true)
        assertTrue(plan.secrets.isEmpty())
        assertEquals(target, plan.hosts.single { it.id == target.id })
        assertEquals(2, plan.hosts.size)
        assertTrue(plan.retiredIds.isEmpty())
        assertThrows(ServerBackup.AmbiguousRestore::class.java) {
            data.plan(listOf(existing, existing.copy(id = "second")), true)
        }
        assertThrows(ServerBackup.AmbiguousRestore::class.java) {
            ServerBackup.decode(HostProfileBackup.encode(listOf(target, target)), null).plan(listOf(existing), true)
        }
    }

    @Test fun encryptedMergePreservesCredentialOrderAndCleansIrrelevantFields() {
        val challenge = SshEndpoint("challenge.example", 22, "test", auth = AuthKind.INTERACTIVE)
        val other = target.copy(id = "other", jumps = target.jumps + challenge,
            endpoint = target.endpoint.copy(credentialId = "other-test-id"))
        val mixed = Credential(privateKey = UUID.randomUUID().toString(), password = UUID.randomUUID().toString(),
            passphrase = UUID.randomUUID().toString())
        val file = ServerBackup.encrypt(listOf(target, other), password) { id ->
            assertNotEquals(challenge.credentialId, id)
            if (id == target.endpoint.credentialId) Credential() else mixed
        }
        val plan = ServerBackup.decode(file, password).plan(listOf(target), false)
        val host = plan.hosts.single()
        assertEquals(1, plan.skipped)
        assertEquals(mixed.copy(password = ""), plan.secrets[host.endpoint.credentialId])
        assertEquals(Credential(password = mixed.password), plan.secrets[host.jumps.first().credentialId])
        assertFalse(plan.secrets.containsKey(host.jumps.last().credentialId))
    }

    @Test fun truncatedUnknownOrOversizedBackupsCannotDowngradeToPlainText() {
        val magic = "GHUBSSH".encodeToByteArray()
        for (file in listOf(magic, magic + 1.toByte(), magic + 2.toByte() + ByteArray(64),
            ByteArray(ServerBackup.MAX_BYTES + 1))) {
            assertThrows(IllegalArgumentException::class.java) { ServerBackup.decode(file, password) }
        }
        val plain = HostProfileBackup.encode(listOf(target))
        assertThrows(IllegalArgumentException::class.java) { ServerBackup.decode(plain, password) }
        assertThrows(IllegalArgumentException::class.java) {
            ServerBackup.encrypt(listOf(target), CharArray(9)) { Credential() }
        }
        val settings = HostProfileBackup.decode(plain.inputStream())
        assertThrows(IllegalArgumentException::class.java) { settings.validateCredentialCounts(listOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { settings.validateCredentialCounts(listOf(2, 1)) }
    }

    @Test fun interruptedWritesAndFailedRoomTransactionsRollBackOnlyStagedSecrets() {
        val plan = RestorePlan(listOf(target), mapOf("new" to Credential(), "another" to Credential()),
            setOf("original"), setOf(target.id), 0)
        for (breakAt in listOf("new", "another", "database")) {
            val saved = mutableSetOf("original")
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    plan.commit({ id, _ ->
                        saved += id
                        if (id == breakAt) throw CancellationException()
                    }, { saved.remove(it) }) {
                        assertEquals("database", breakAt)
                        throw CancellationException()
                    }
                }
            }
            assertEquals(setOf("original"), saved)
        }
        val saved = mutableSetOf("original")
        val clean = runBlocking {
            plan.commit({ id, _ -> saved += id }, { saved.remove(it) }) {
                assertEquals(setOf("original", "new", "another"), saved)
            }
        }
        assertTrue(clean)
        assertEquals(setOf("new", "another"), saved)
    }

    @Test fun anOldEditorCannotReplaceRestoredJumpCredentialsOrRecreateADeletedProfile() {
        // The editor may survive activity recreation while the restore is still decoding.
        val opened = wireJson.decodeFromString<HostProfile>(wireJson.encodeToString(target))
        val draft = opened.copy(name = "Renamed offline")
        val file = ServerBackup.encrypt(listOf(target), password) { id ->
            if (id == target.jumps.single().credentialId) Credential(password = UUID.randomUUID().toString()) else Credential()
        }
        val plan = ServerBackup.decode(file, password).plan(listOf(target), overwrite = true)
        val restored = plan.hosts.single()
        assertEquals(opened.id, restored.id)
        assertEquals(opened.endpoint, restored.endpoint)
        assertNotEquals(opened.jumps.single().credentialId, restored.jumps.single().credentialId)
        assertTrue(HostProfilePolicy.matchesEditor(draft.id, opened, target))
        assertFalse(HostProfilePolicy.matchesEditor(draft.id, opened, restored))
        assertFalse(HostProfilePolicy.matchesEditor(draft.id, null, restored))
        assertFalse(HostProfilePolicy.matchesEditor(draft.id, opened, null))
        assertTrue(HostProfilePolicy.matchesEditor(draft.id, restored, restored))
        assertTrue(HostProfilePolicy.matchesEditor(draft.id, null, null))
    }

    @Test fun plainRestoreAlsoInvalidatesEditsWhenOnlyTheSocketChanged() {
        val opened = target.copy(socketPath = "/old")
        val backup = ServerBackup.decode(HostProfileBackup.encode(listOf(target)), null)
        val restored = backup.plan(listOf(opened), overwrite = true).hosts.single()
        assertEquals(opened.endpoint, restored.endpoint)
        assertEquals(opened.jumps, restored.jumps)
        assertFalse(HostProfilePolicy.matchesEditor(opened.id, opened, restored))
        assertFalse(HostProfilePolicy.matchesEditor("other", restored, restored))
    }

    @Test fun encryptedOverwriteStagesFreshIdsAndPreservesMissingCredentials() {
        val backup = ServerBackup.encrypt(listOf(target), password) {
            if (it == target.endpoint.credentialId) Credential(privateKey = UUID.randomUUID().toString()) else Credential()
        }
        val restored = ServerBackup.decode(backup, password)
        assertTrue(restored.plan(listOf(target), false).hosts.isEmpty())
        val plan = restored.plan(listOf(target), true)
        val host = plan.hosts.single()
        assertEquals(target.id, host.id)
        assertEquals(target.jumps, host.jumps)
        assertNotEquals(target.endpoint.credentialId, host.endpoint.credentialId)
        assertFalse(HostProfilePolicy.matchesEditor(target.id, target, host))
        assertEquals(setOf(target.endpoint.credentialId), plan.retiredIds)
    }
}
