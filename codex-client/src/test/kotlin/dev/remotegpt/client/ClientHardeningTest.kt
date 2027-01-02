package dev.remotegpt.client

import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import kotlin.test.*

class ClientHardeningTest {
    private class ManualTransport : MessageTransport {
        val sent = mutableListOf<JsonObject>()
        var closed = false
        private var onMessage: ((String) -> Unit)? = null
        private var onClosed: ((Throwable?) -> Unit)? = null

        override val isOpen: Boolean get() = !closed
        override suspend fun connect(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit) {
            this.onMessage = onMessage
            this.onClosed = onClosed
        }
        override fun send(text: String) {
            val msg = wireJson.parseToJsonElement(text).jsonObject
            sent += msg
            if (msg.string("method") == "initialize") {
                onMessage?.invoke(jsonObject("id" to msg["id"], "result" to buildJsonObject {
                    put("userAgent", "codex/0.165.0")
                }).toString())
            }
        }
        fun incoming(text: String) = onMessage?.invoke(text)
        override fun close() { closed = true; onClosed?.invoke(null) }
    }

    @Test fun `external cancellation on mutation propagates CancellationException instead of UncertainDelivery`() = runTest {
        val transport = ManualTransport()
        val rpc = RpcClient(transport, timeoutMs = 60_000)
        rpc.connect()
        val job = launch {
            rpc.request("turn/start", mutation = true)
        }
        testScheduler.runCurrent()
        assertEquals("turn/start", transport.sent.last().string("method"))
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        rpc.close()
    }

    @Test fun `timeout on mutation still throws UncertainDelivery`() = runTest {
        val transport = ManualTransport()
        val rpc = RpcClient(transport, timeoutMs = 50)
        rpc.connect()
        assertFailsWith<UncertainDelivery> {
            rpc.request("turn/start", mutation = true)
        }
        rpc.close()
    }

    @Test fun `ordered events allows a single oversized event when queue is empty and overflows on backlog`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var overflowCount = 0
        val buffer = OrderedRpcEvents(dispatcher) { overflowCount++ }
        val hugeEvent = RpcEvent.Notification("item/completed", buildJsonObject { put("threadId", "t") })
        buffer.offer(hugeEvent, 3_000_000)
        assertEquals(0, overflowCount)
        testScheduler.runCurrent()
        assertEquals(hugeEvent, buffer.output.tryReceive().getOrThrow())

        // Keep both offers ahead of the worker so their combined size exceeds 2 MiB.
        val slowBuffer = OrderedRpcEvents(dispatcher) { overflowCount++ }
        val queued = RpcEvent.Notification("item/started", buildJsonObject { put("threadId", "t") })
        slowBuffer.offer(queued, 1_500_000)
        assertEquals(0, overflowCount)
        slowBuffer.offer(RpcEvent.Notification("item/completed", buildJsonObject { put("threadId", "t") }), 1_500_000)
        assertEquals(1, overflowCount)
        testScheduler.runCurrent()
        assertEquals(queued, slowBuffer.output.tryReceive().getOrThrow())
        assertTrue(slowBuffer.output.tryReceive().isFailure)
        buffer.close(null)
        slowBuffer.close(null)
    }

    @Test fun `hardened SSH config excludes weak legacy algorithms and keeps modern ones`() {
        val config = SshCrypto.hardenedConfig()
        val kex = config.keyExchangeFactories.map { it.name }.toSet()
        val ciphers = config.cipherFactories.map { it.name }.toSet()
        val macs = config.macFactories.map { it.name }.toSet()
        val keys = config.keyAlgorithms.map { it.name }.toSet()

        assertTrue("curve25519-sha256" in kex)
        assertFalse("diffie-hellman-group1-sha1" in kex)
        assertFalse("diffie-hellman-group14-sha1" in kex)
        assertFalse("diffie-hellman-group-exchange-sha1" in kex)

        assertTrue("chacha20-poly1305@openssh.com" in ciphers || "aes256-gcm@openssh.com" in ciphers)
        assertTrue("aes256-ctr" in ciphers)
        assertTrue(ciphers.none { it.contains("cbc", ignoreCase = true) || it.contains("3des", ignoreCase = true) || it.contains("blowfish", ignoreCase = true) })

        assertTrue("hmac-sha2-256-etm@openssh.com" in macs || "hmac-sha2-256" in macs)
        assertTrue(macs.none { it.contains("md5", ignoreCase = true) || it.contains("sha1", ignoreCase = true) || it.contains("ripemd", ignoreCase = true) })

        assertTrue("ssh-ed25519" in keys)
        assertTrue("rsa-sha2-512" in keys || "rsa-sha2-256" in keys)
        assertFalse("ssh-dss" in keys)
        assertFalse("ssh-rsa" in keys)
    }

    @Test fun `readLimited throws typed OUTPUT_LIMIT_EXCEEDED error`() {
        val error = assertFailsWith<ClientArgumentException> {
            readLimited(ByteArrayInputStream(ByteArray(32)), limit = 16)
        }
        assertEquals(ClientErrorCode.OUTPUT_LIMIT_EXCEEDED, error.code)
    }

    @Test fun `reasoning streaming keeps TimelineItem immutable and clears indices on completion`() {
        var state = Conversation("t1")
        val delta0 = buildJsonObject {
            put("threadId", "t1"); put("turnId", "turn1"); put("itemId", "r1")
            put("summaryIndex", 0); put("delta", "Step A")
        }
        val part1 = buildJsonObject {
            put("threadId", "t1"); put("turnId", "turn1"); put("itemId", "r1"); put("summaryIndex", 1)
        }
        val delta1 = buildJsonObject {
            put("threadId", "t1"); put("turnId", "turn1"); put("itemId", "r1")
            put("summaryIndex", 1); put("delta", "Step B")
        }
        state = Timeline.notification(state, "item/reasoning/summaryTextDelta", delta0)
        val snapshotBeforePart1 = state.items.single()
        state = Timeline.notification(state, "item/reasoning/summaryPartAdded", part1)
        assertEquals("Step A", snapshotBeforePart1.text)
        state = Timeline.notification(state, "item/reasoning/summaryTextDelta", delta1)
        assertEquals("Step A\nStep B", state.items.single().text)
        assertEquals(1, state.streamingSummaryIndices[state.items.single().identityKey])

        val completed = buildJsonObject {
            put("threadId", "t1"); put("turnId", "turn1")
            putJsonObject("item") {
                put("id", "r1"); put("type", "reasoning")
                putJsonArray("summary") { add("Step A"); add("Step B") }
            }
        }
        state = Timeline.notification(state, "item/completed", completed)
        assertTrue(state.streamingSummaryIndices.isEmpty())
    }

    @Test fun `threadSummary parses server approvalPolicy and sandboxPolicy formats`() {
        val raw = buildJsonObject {
            put("id", "th-1")
            put("name", "Danger thread")
            put("cwd", "/work")
            put("approvalPolicy", "never")
            putJsonObject("sandboxPolicy") { put("type", "dangerFullAccess") }
        }
        val summary = threadSummary(raw)
        assertEquals("never", summary.approvalPolicy)
        assertEquals("danger-full-access", summary.sandboxPolicy)

        val legacyRaw = buildJsonObject {
            put("id", "th-2")
            put("cwd", "/work")
            put("approvalPolicy", "onRequest")
            put("sandbox", "read-only")
        }
        val legacySummary = threadSummary(legacyRaw)
        assertEquals("on-request", legacySummary.approvalPolicy)
        assertEquals("read-only", legacySummary.sandboxPolicy)
    }

    @Test fun `pre-send closed transport on mutation throws CONNECTION_CLOSED instead of UncertainDelivery`() = runTest {
        val transport = ManualTransport()
        val rpc = RpcClient(transport, timeoutMs = 5_000)
        rpc.connect()
        transport.closed = true
        val error = assertFailsWith<ClientStateException> {
            rpc.request("turn/start", mutation = true)
        }
        assertEquals(ClientErrorCode.CONNECTION_CLOSED, error.code)
        rpc.close()
    }

    @Test fun `malformed timeline items and non-object JSON frames do not crash consumer`() = runTest {
        val transport = ManualTransport()
        val rpc = RpcClient(transport)
        rpc.connect()
        transport.incoming("[1, 2, 3]")
        transport.incoming("""{"id":{"nested":true},"result":{}}""")
        assertTrue(rpc.isConnected)

        val page = buildJsonObject {
            putJsonArray("data") {
                add(JsonPrimitive("not-an-object"))
                add(buildJsonObject {
                    put("id", "turn-1")
                    put("status", "completed")
                    putJsonArray("items") {
                        add(JsonPrimitive("bad-item"))
                        add(buildJsonObject { put("type", "agentMessage"); put("text", "missing id") })
                        add(buildJsonObject {
                            put("id", "fc-1"); put("type", "fileChange")
                            putJsonArray("changes") {
                                add(JsonPrimitive("bad-change"))
                                add(buildJsonObject { put("path", "a.kt"); put("diff", "+x") })
                            }
                        })
                    }
                })
            }
        }
        val history = Timeline.history("t1", page)
        assertEquals(1, history.items.size)
        assertEquals("fc-1", history.items.single().id)
        assertEquals("a.kt\n+x", history.items.single().text)

        val updated = Timeline.notification(history, "item/completed", buildJsonObject {
            put("threadId", "t1"); put("turnId", "turn-1")
            putJsonObject("item") { put("type", "agentMessage"); put("text", "missing id") }
        })
        assertEquals(history.items, updated.items)
        rpc.close()
    }
}
