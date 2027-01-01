package dev.remotegpt.app

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.data.OpenSshConfig
import dev.remotegpt.app.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConfigImportDeviceTest {
    @get:Rule val compose = createComposeRule()
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    // In-process provider with no permissions or storage. Identity files are deliberately not real keys.
    private class Documents : ContentProvider() {
        val tree = DocumentsContract.buildTreeDocumentUri("test.documents", "test-root")
        val opened = mutableListOf<String>()
        val resolver: ContentResolver = ContentResolver.wrap(this)
        private val kind = "OPENSSH PRIVATE KEY"
        val fixture = "-----BEGIN $kind-----\nsynthetic example\n-----END $kind-----\n"
        fun document(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

        override fun onCreate() = true
        override fun getType(uri: Uri) = "text/plain"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("read only")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("read only")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            error("read only")

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
                           sortOrder: String?): MatrixCursor {
            assertEquals(DocumentsContract.buildChildDocumentsUriUsingTree(tree, "test-root"), uri)
            return MatrixCursor(requireNotNull(projection)).apply {
                addRow(arrayOf("a", "example", "text/plain"))
                addRow(arrayOf("b", "example.pub", "text/plain"))
                addRow(arrayOf("c", "ambiguous", "text/plain"))
                addRow(arrayOf("d", "ambiguous", "text/plain"))
                addRow(arrayOf("e", "sub", DocumentsContract.Document.MIME_TYPE_DIR))
                addRow(arrayOf("f", "other", "text/plain"))
                addRow(arrayOf("g", "sub", "text/plain"))
                addRow(arrayOf("h", "variant", "text/plain"))
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            assertEquals("r", mode)
            val id = DocumentsContract.getDocumentId(uri)
            opened.add(id)
            val data = when (id) {
                "a" -> fixture.replace("\n", "\r\n")
                "b" -> "ssh-ed25519 synthetic-public-value"
                else -> error("Unexpected document access")
            }
            val (input, output) = ParcelFileDescriptor.createPipe()
            ParcelFileDescriptor.AutoCloseOutputStream(output).use { it.write(data.encodeToByteArray()) }
            return input
        }
    }

    @Test fun documentReaderRejectsPublicKeysAndNormalizesWindowsNewlines() {
        val docs = Documents()
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { readPrivateKeyDocument(docs.resolver, docs.document("b")) }
        }
        val result = runBlocking { readPrivateKeyDocument(docs.resolver, docs.document("a")) }
        assertTrue(docs.fixture == result)
    }

    @Test fun matchingReadsOnlyRequestedUnambiguousChildren() {
        val docs = Documents()
        val paths = listOf("~/.ssh/example", "~/.ssh/example.pub", "~/.ssh/ambiguous", "~/.ssh/sub",
            "~/.ssh/nested/other", "~/.ssh/../other", "/other", "~/.ssh/missing", "~/.ssh/nested/example",
            "/different/.ssh/example", "~/.ssh/variant", """~\.ssh\variant""")
        val matches = runBlocking { linkIdentityFiles(docs.resolver, docs.tree, paths) }
        assertEquals(setOf("~/.ssh/example"), matches.keys)
        assertEquals(listOf("a"), docs.opened)
    }

    @Test fun genericFolderPickerSupportsCancellationAndImportsOnlyAfterConfirmation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val docs = Documents()
        val launches = mutableListOf<Intent>()
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                             options: ActivityOptionsCompat?) {
                    launches.add(contract.createIntent(context, input))
                    if (launches.size == 1) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                    else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(docs.tree))
                }
            }
        }
        val config = OpenSshConfig.parse("Host primary\n User demo\n IdentityFile ~/.ssh/example")
        var submitted = false
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                WorkbenchTheme {
                    SshConfigDialog(config, {}, docs.resolver) { names, keys, username ->
                        val plan = config.plan(names, keys, emptyList(), username)
                        val endpoint = plan.hosts.single().endpoint
                        assertTrue(plan.secrets.getValue(endpoint.credentialId).privateKey == docs.fixture)
                        submitted = true
                    }
                }
            }
        }
        compose.onNodeWithText(label(R.string.ssh_config_next)).performClick()
        val button = compose.onNodeWithText(label(R.string.ssh_link_folder))
        button.performScrollTo().performClick()
        button.assertIsEnabled()
        compose.runOnIdle {
            assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, launches.single().action)
            assertNull(launches.single().data)
            assertNull(launches.single().component)
            assertNull(launches.single().getPackage())
            assertFalse(launches.single().hasExtra(DocumentsContract.EXTRA_INITIAL_URI))
            assertTrue(docs.opened.isEmpty())
        }
        button.performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(tr(R.string.ssh_link_result, 1, 1)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle {
            assertEquals(listOf("a"), docs.opened)
            assertFalse(submitted)
        }
        compose.onNodeWithText(label(R.string.ssh_config_save)).assertIsEnabled().performClick()
        compose.runOnIdle { assertTrue(submitted) }
    }

    @Test fun chooseAliasesAndReviewOneSharedIdentityWithoutReadingLocalFiles() {
        val config = OpenSshConfig.parse("""
            Host primary
              HostName first.example
            Host secondary
              HostName second.example
              ProxyJump primary
            Host *
              User demo
              IdentityFile ~/.ssh/demo-key
        """.trimIndent())
        var result = emptySet<String>()
        compose.setContent { WorkbenchTheme {
            SshConfigDialog(config, {}) { names, keys, _ ->
                assertTrue(keys.isEmpty())
                result = names
            }
        } }
        compose.onNodeWithText(label(R.string.ssh_config_next)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.ssh_config_select_all)).performClick()
        compose.onNodeWithText(label(R.string.ssh_config_next)).performClick()
        compose.onNodeWithText(label(R.string.ssh_link_folder)).assertIsEnabled()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("~/.ssh/demo-key"))
        compose.onAllNodesWithText("~/.ssh/demo-key").assertCountEquals(1)
        compose.onNodeWithText(label(R.string.ssh_config_save)).performClick()
        compose.runOnIdle { assertEquals(setOf("primary", "secondary"), result) }
    }
}
