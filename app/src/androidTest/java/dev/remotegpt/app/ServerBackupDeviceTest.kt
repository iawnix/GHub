package dev.remotegpt.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.ServerBackup
import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.Credential
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.SshEndpoint
import java.util.UUID
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServerBackupDeviceTest {
    @Test fun restoreRewrapsAnExportAfterItsOriginalSecretIsRemoved() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RemoteApplication
        val store = app.secrets
        val host = HostProfile(name = "Offline fixture", endpoint = SshEndpoint(
            host = "server.example", username = "demo", auth = AuthKind.PASSWORD))
        val value = Credential(password = UUID.randomUUID().toString())
        val password = UUID.randomUUID().toString().toCharArray()
        val original = host.endpoint.credentialId
        val staged = mutableSetOf<String>()
        try {
            store.save(original, value)
            val backup = ServerBackup.encrypt(listOf(host), password, store::read)
            store.remove(original)
            val plan = ServerBackup.decode(backup, password).plan(emptyList(), overwrite = false)
            val restored = plan.hosts.single().endpoint.credentialId
            assertNotEquals(original, restored)
            plan.secrets.forEach { (id, secret) ->
                staged += id
                store.save(id, secret)
            }
            // Do not put the credential in assertion output.
            assertTrue(store.read(restored) == value)
        } finally {
            password.fill(0.toChar())
            (staged + original).forEach(store::remove)
        }
    }
}
