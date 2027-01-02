package dev.remotegpt.app

import dev.remotegpt.app.data.EditorDraft
import dev.remotegpt.app.data.EditorDraftStore
import dev.remotegpt.app.data.RemoteImageCache
import dev.remotegpt.app.ui.formatByteSize
import dev.remotegpt.app.ui.parsePortInput
import dev.remotegpt.app.ui.sanitizeApprovalCommand
import dev.remotegpt.app.ui.validateHostDraft
import dev.remotegpt.client.AuthKind
import dev.remotegpt.client.Credential
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.ServerRequest
import dev.remotegpt.client.SshEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class HardeningUnitTest {
    @Test fun hostProfilePolicyScrubsUnusedCredentialFields() {
        val mixed = Credential(privateKey = "KEY", password = "PASS", passphrase = "PHRASE")
        assertEquals(Credential(password = "PASS"), HostProfilePolicy.scrubCredential(AuthKind.PASSWORD, mixed))
        assertEquals(Credential(privateKey = "KEY", passphrase = "PHRASE"), HostProfilePolicy.scrubCredential(AuthKind.PRIVATE_KEY, mixed))
        assertEquals(Credential(), HostProfilePolicy.scrubCredential(AuthKind.INTERACTIVE, mixed))
        assertTrue(HostProfilePolicy.shouldRemoveSecret(AuthKind.INTERACTIVE, mixed))
        assertFalse(HostProfilePolicy.shouldRemoveSecret(AuthKind.PASSWORD, mixed))
        assertTrue(HostProfilePolicy.shouldRemoveSecret(AuthKind.PASSWORD, Credential(privateKey = "KEY")))
    }

    @Test fun editorDraftStoreRecoversFromCorruptedJson() = runBlocking {
        val dir = Files.createTempDirectory("editor-draft-test").toFile()
        try {
            val store = EditorDraftStore(dir)
            val draft = EditorDraft("/work/app.kt", "old", "abc", "new")
            store.write("host-1", draft)
            assertEquals(draft, store.read("host-1"))

            // Corrupt the persisted draft file and verify read() recovers safely without crashing.
            File(dir, "host-1.json").writeText("{truncated-json")
            assertNull(store.read("host-1"))
            assertFalse(File(dir, "host-1.json").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun remoteImageCacheDoesNotSerializeDifferentDownloadsAndClearsPerHost() = runBlocking {
        val dir = Files.createTempDirectory("image-cache-test").toFile()
        try {
            val cache = RemoteImageCache(dir)
            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstFinish = CompletableDeferred<Unit>()
            val secondDownloads = AtomicInteger(0)

            val first = async {
                cache.get("h1:/a.png", { null }, host = "h1") { out ->
                    firstStarted.complete(Unit)
                    allowFirstFinish.await()
                    out.write("first".toByteArray())
                }
            }
            firstStarted.await()

            // A second key must download immediately without being blocked by the first download.
            val second = cache.get("h2:/b.png", { null }, host = "h2") { out ->
                secondDownloads.incrementAndGet()
                out.write("second".toByteArray())
            }
            assertEquals(1, secondDownloads.get())
            assertTrue(second.file.exists())

            allowFirstFinish.complete(Unit)
            val firstEntry = first.await()
            assertTrue(firstEntry.file.exists())

            // Deleting host h1 removes only h1's cached images.
            cache.clearHost("h1")
            assertFalse(firstEntry.file.exists())
            assertTrue(second.file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun approvalDirectActionPolicyRejectsMultilineLongEscalatedAndHiddenCharCommands() {
        fun req(method: String = "item/commandExecution/requestApproval", block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
            ServerRequest("e1", JsonPrimitive(1), method, buildJsonObject {
                put("threadId", "t1"); put("itemId", "i1"); block()
            })

        assertTrue(TaskNotificationTracker.canApproveDirectly(req { put("command", "./gradlew test") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo ok\nrm -rf /") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo ok & rm -rf /") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo ok && rm -rf /") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo ok || rm -rf /") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo ok; rm -rf /") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "cat a | sh") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo $(whoami)") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "(rm -rf /)") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo `whoami`") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo ok > /tmp/out") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "cat < /etc/passwd") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "a".repeat(161)) }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "echo \u202Eevil") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req { put("command", "ls"); put("grantRoot", "/etc") }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(req {
            put("command", "curl https://example.com")
            put("networkApprovalContext", buildJsonObject { put("host", "example.com") })
        }, question = false))
        assertFalse(TaskNotificationTracker.canApproveDirectly(
            req(method = "item/fileChange/requestApproval") { put("reason", "Modify config") },
            question = false,
        ))
        val detail = TaskNotificationTracker.requestDetail(req {
            put("command", "npm test"); put("cwd", "/repo"); put("grantRoot", "/tmp")
        }, question = false)
        assertTrue(detail!!.contains("cwd: /repo"))
        assertTrue(detail.contains("write: /tmp"))
    }

    @Test fun sanitizeApprovalCommandEscapesBidiAndControlCharacters() {
        val (clean, hasHiddenClean) = sanitizeApprovalCommand("ls -la\necho ok")
        assertEquals("ls -la\necho ok", clean)
        assertFalse(hasHiddenClean)

        val (sanitized, hasHidden) = sanitizeApprovalCommand("echo \u202Esecret\rmask")
        assertTrue(hasHidden)
        assertTrue(sanitized.contains("\\u202E"))
        assertTrue(sanitized.contains("\\u000D"))
    }

    @Test fun parsePortInputFiltersNonDigitsAndCapsAtMaxPort() {
        assertEquals(22, parsePortInput("22"))
        assertEquals(2222, parsePortInput("22a22"))
        assertEquals(65535, parsePortInput("99999"))
        assertEquals(0, parsePortInput("abc"))
    }

    @Test fun validateHostDraftSkipsCredentialCheckInOverviewOnlyMode() {
        val profile = HostProfile(
            name = "Dev",
            endpoint = SshEndpoint(host = "dev.example", port = 22, username = "dev", auth = AuthKind.PRIVATE_KEY),
        )
        assertNotNull(validateHostDraft(profile, emptyMap(), checkCredentials = true))
        assertNull(validateHostDraft(profile, emptyMap(), checkCredentials = false))
    }

    @Test fun remoteImageCacheRecoversAfterCancelledDownloadAndBlocksRecreatedHostDir() = runBlocking {
        val dir = Files.createTempDirectory("image-cache-cancel-test").toFile()
        try {
            val cache = RemoteImageCache(dir)
            val started = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val cancelledJob = launch {
                cache.get("h1:/cancelled.png", { null }, host = "h1") {
                    started.complete(Unit)
                    neverFinish.await()
                }
            }
            started.await()
            cancelledJob.cancelAndJoin()

            // A subsequent request for the exact same key must succeed instead of hitting a poisoned inFlight entry.
            val recovered = cache.get("h1:/cancelled.png", { null }, host = "h1") { out ->
                out.write("recovered".toByteArray())
            }
            assertTrue(recovered.file.exists())
            assertEquals("recovered", recovered.file.readText())

            // Deleting host h1 while a download is in flight must reject the stale download and leave no host dir.
            val secondStarted = CompletableDeferred<Unit>()
            val resumeDownload = CompletableDeferred<Unit>()
            val staleDownload = async {
                runCatching {
                    cache.get("h1:/race.png", { null }, host = "h1") { out ->
                        secondStarted.complete(Unit)
                        resumeDownload.await()
                        out.write("stale".toByteArray())
                    }
                }
            }
            secondStarted.await()
            cache.clearHost("h1")
            resumeDownload.complete(Unit)
            val result = staleDownload.await()
            assertTrue(result.exceptionOrNull() is IOException)
            assertTrue(dir.listFiles().orEmpty().none { it.isDirectory && it.walkTopDown().any { f -> f.isFile } })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun formatByteSizeUsesConsistentUnits() {
        assertEquals("512 B", formatByteSize(512))
        assertTrue(formatByteSize(2048).endsWith(" KB"))
        assertTrue(formatByteSize(5L * 1024 * 1024).endsWith(" MB"))
        assertTrue(formatByteSize(3L * 1024 * 1024 * 1024).endsWith(" GB"))
    }
}
