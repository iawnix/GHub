package dev.remotegpt.client

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Test
import kotlin.test.*

private class FixtureTransport(override var isOpen: Boolean = true) : MessageTransport {
    val sent = mutableListOf<JsonObject>()
    lateinit var incoming: (String) -> Unit
    lateinit var disconnected: (Throwable?) -> Unit
    override suspend fun connect(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit) { incoming = onMessage; disconnected = onClosed }
    override fun send(text: String) {
        check(isOpen) { "Transport is closed" }
        val obj = wireJson.parseToJsonElement(text).jsonObject
        sent += obj
        if (obj.string("method") == "initialize") incoming(jsonObject("id" to obj["id"], "result" to buildJsonObject { put("userAgent", "codex/0.165.0") }).toString())
    }
    fun respond(msg: JsonObject, result: JsonObject) = incoming(jsonObject("id" to msg["id"], "result" to result).toString())
    override fun close() = Unit
}

class ProtocolTest {
    @Test fun `thread summaries carry source thread ids alongside their real cwd`() {
        val cwd = "/home/dev/.codex/worktrees/6a45/project-name"
        val raw = buildJsonObject {
            put("id", "fork")
            put("cwd", cwd)
            put("forkedFromId", "parent")
        }
        val summary = threadSummary(raw)
        assertEquals("parent", summary.forkedFromId)
        assertEquals(cwd, summary.cwd)
        assertEquals(summary, wireJson.decodeFromString<ThreadSummary>(wireJson.encodeToString(ThreadSummary.serializer(), summary)))
        assertNull(threadSummary(JsonObject(raw - "forkedFromId")).forkedFromId)
        assertNull(threadSummary(JsonObject(raw + ("forkedFromId" to JsonNull))).forkedFromId)
        assertNull(threadSummary(JsonObject(raw + ("forkedFromId" to JsonPrimitive("fork")))).forkedFromId)
        assertNull(wireJson.decodeFromString<ThreadSummary>("""{"id":"old","title":"Old","cwd":"/project"}""").forkedFromId)
    }

    @Test fun `a thread writer conflict leaves the shared connection usable`() = runTest {
        val transport = FixtureTransport()
        val rpc = RpcClient(transport)
        rpc.connect()
        val api = CodexApi(rpc)
        val restore = async { runCatching { api.resumeOrReadEmpty("locked-thread") } }
        yield()
        val request = transport.sent.last()
        assertEquals("thread/resume", request.string("method"))
        transport.incoming(jsonObject("id" to request["id"], "error" to buildJsonObject {
            put("code", -32603)
            put("message", "failed to resume thread: thread-store conflict: thread locked-thread already has an active writer")
        }).toString())
        assertTrue(assertIs<RpcException>(restore.await().exceptionOrNull()).isThreadWriterConflict())
        assertTrue(rpc.isConnected)
        assertEquals(1, transport.sent.count { it.string("method")?.startsWith("thread/") == true })

        val other = async { api.read("another-thread") }
        yield()
        transport.respond(transport.sent.last(), buildJsonObject { put("threadId", "another-thread") })
        assertEquals("another-thread", other.await().string("threadId"))
        rpc.close()
    }

    @Test fun `saved history refreshes the latest turn without resuming or writing`() = runTest {
        val transport = FixtureTransport()
        RpcClient(transport).use { rpc ->
            rpc.connect()
            val api = CodexApi(rpc)
            fun page(vararg ids: String) = buildJsonObject {
                put("nextCursor", "older")
                putJsonArray("data") { ids.forEach { id -> addJsonObject {
                    put("id", id); put("status", "completed")
                    putJsonArray("items") { addJsonObject {
                        put("id", "reply"); put("type", "agentMessage"); put("text", "Updated $id")
                    } }
                } } }
            }
            suspend fun respond(limit: Int, data: JsonObject, cursor: String? = null) {
                yield()
                val request = transport.sent.last()
                assertEquals("thread/turns/list", request.string("method"))
                val params = request.obj("params")
                assertEquals("locked", params.string("threadId"))
                assertEquals("full", params.string("itemsView"))
                assertEquals("desc", params.string("sortDirection"))
                assertEquals(limit.toString(), params.string("limit"))
                assertEquals(cursor, params.string("cursor"))
                transport.respond(request, data)
            }
            var current = Conversation("locked")
            val first = async { api.savedHistory("locked", current, append = false, polling = false) }
            respond(20, page("b", "a"))
            current = Timeline.history("locked", first.await())
            current = current.copy(items = current.items.map { it.copy(text = "cached") })
            val same = async { api.savedHistory("locked", current, append = false, polling = true) }
            respond(1, page("b"))
            current = Timeline.refresh(current, current, Timeline.history("locked", same.await()))
            assertEquals(listOf("cached", "Updated b"), current.items.map { it.text })
            val changed = async { api.savedHistory("locked", current, append = false, polling = true) }
            respond(1, page("d"))
            respond(20, page("d", "c", "b"))
            current = Timeline.refresh(current, current, Timeline.history("locked", changed.await()))
            assertEquals(listOf("a", "b", "c", "d"), current.items.map { it.turnId })
            val more = async { api.savedHistory("locked", current, append = true, polling = false) }
            respond(20, page("start"), "older")
            assertEquals("start", Timeline.older(current, Timeline.history("locked", more.await())).items.first().turnId)
            for (incomplete in listOf(jsonObject(), page(), jsonObject("data" to JsonArray(listOf(jsonObject("id" to str("d"))))))) {
                val failed = async { runCatching { api.savedHistory("locked", current, append = false, polling = false) } }
                respond(20, incomplete)
                assertIs<IllegalStateException>(failed.await().exceptionOrNull())
            }
            assertEquals(List(8) { "thread/turns/list" }, transport.sent.drop(2).map { it.string("method") })
        }
    }

    @Test fun `writer errors are recognized without matching unrelated RPC failures`() {
        assertTrue(RpcException(-32600, "thread a-123 already has an active writer", "thread/resume").isThreadWriterConflict())
        assertTrue(RpcException(-32603, "thread-store conflict: thread a-123 already has an active writer", "turn/start").isThreadWriterConflict())
        for (method in listOf("thread/name/set", "thread/resume", "turn/start", "turn/steer")) {
            assertFalse(RpcException(-32603, "thread-store conflict: stale metadata revision", method).isThreadWriterConflict())
        }
        assertFalse(RpcException(-32603, "thread a-123 already has an active writer", "initialize").isThreadWriterConflict())
        assertFalse(RpcException(-32600, "no rollout found for thread id a-123", "thread/resume").isThreadWriterConflict())
    }

    @Test fun `plan and execute turns carry real mode settings while ordinary turns inherit`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect(); val api = CodexApi(rpc)
        for (mode in listOf(null, "plan", "default")) {
            val response = async { api.send("thread", "hello", emptyList(), "model", "id", "high", mode) }
            yield()
            val request = t.sent.last()
            assertEquals("turn/start", request.string("method"))
            val params = request.obj("params")
            if (mode == null) assertFalse(params.containsKey("collaborationMode"))
            else {
                assertEquals(mode, params.obj("collaborationMode").string("mode"))
                assertEquals("model", params.obj("collaborationMode").obj("settings").string("model"))
                assertEquals("high", params.obj("collaborationMode").obj("settings").string("reasoning_effort"))
                assertEquals(JsonNull, params.obj("collaborationMode").obj("settings")["developer_instructions"])
            }
            t.respond(request, buildJsonObject { }); response.await()
        }
        rpc.close()
    }
    @Test fun `official queue and steer methods use v2 protocol names and preconditions`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect(); val api = CodexApi(rpc)
        val queued = async { api.queueAdd("thread", "follow up", listOf("/tmp/a.png"), "client-1") }
        yield()
        val add = t.sent.last()
        assertEquals("thread/queue/add", add.string("method"))
        assertEquals("client-1", add.obj("params").string("clientUserMessageId"))
        assertEquals("localImage", add.obj("params").array("input")[1].jsonObject.string("type"))
        t.respond(add, buildJsonObject { putJsonObject("queuedSubmission") { put("id", "queued-1") } })
        assertEquals("queued-1", queued.await().obj("queuedSubmission").string("id"))

        val steering = async { api.steer("thread", "turn-1", "change direction", emptyList(), "client-2") }
        yield()
        val steer = t.sent.last()
        assertEquals("turn/steer", steer.string("method"))
        assertEquals("turn-1", steer.obj("params").string("expectedTurnId"))
        t.respond(steer, buildJsonObject { put("turnId", "turn-1") })
        steering.await()
        rpc.close()
    }

    @Test fun `goal mutations carry user origin and do not start a turn`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect(); val api = CodexApi(rpc)
        val setting = async { api.setGoal("thread", "Ship it", budget = 10000) }; yield()
        val set = t.sent.last()
        assertEquals("thread/goal/set", set.string("method"))
        assertEquals("user", set.obj("params").string("origin"))
        assertEquals(10000, set.obj("params")["tokenBudget"]?.jsonPrimitive?.int)
        t.respond(set, buildJsonObject { putJsonObject("goal") { put("objective", "Ship it"); put("status", "active"); put("tokensUsed", 42) } })
        assertEquals(42L, setting.await()?.tokensUsed)
        val pause = async { api.setGoal("thread", status = "paused") }; yield()
        val pauseRequest = t.sent.last()
        assertFalse(pauseRequest.obj("params").containsKey("objective"))
        assertFalse(pauseRequest.obj("params").containsKey("tokenBudget"))
        assertEquals("paused", pauseRequest.obj("params").string("status"))
        t.respond(pauseRequest, buildJsonObject { put("goal", JsonNull) }); pause.await()
        val clearing = async { api.clearGoal("thread") }; yield()
        assertEquals("thread/goal/clear", t.sent.last().string("method"))
        assertEquals("user", t.sent.last().obj("params").string("origin"))
        t.respond(t.sent.last(), buildJsonObject { }); clearing.await()
        assertTrue(t.sent.none { it.string("method") == "turn/start" })
        rpc.close()
    }

    @Test fun `Pro account rate limits prefer the Codex bucket and keep independent limits separate`() = runTest {
        val transport = FixtureTransport()
        val rpc = RpcClient(transport)
        rpc.connect()
        val reading = async { CodexApi(rpc).accountRateLimits() }
        yield()
        val request = transport.sent.last()
        assertEquals("account/rateLimits/read", request.string("method"))
        transport.respond(request, wireJson.parseToJsonElement("""
            {
              "rateLimits": {"planType": "pro", "primary": {"usedPercent": 90}},
              "rateLimitsByLimitId": {
                "example-model": {
                  "limitId": "example-model", "limitName": " Example model ",
                  "planType": "pro", "primary": {"usedPercent": 85}
                },
                "codex": {
                  "planType": "pro",
                  "primary": {"usedPercent": 25, "windowDurationMins": 300, "resetsAt": 1790000000},
                  "secondary": {"usedPercent": 0, "windowDurationMins": 10080, "resetsAt": null}
                }
              }
            }
        """).jsonObject)
        assertEquals(
            AccountRateLimits(RateLimitWindow(25, 300, 1790000000), RateLimitWindow(0, 10080, null),
                planType = "pro", additionalBuckets = listOf(
                    AccountRateLimitBucket("example-model", "Example model", RateLimitWindow(85, null, null), null),
                )),
            reading.await(),
        )
        rpc.close()
    }

    @Test fun `legacy quota can report a single window and missing quotas remain unavailable`() {
        fun parse(json: String) = parseAccountRateLimits(wireJson.parseToJsonElement(json).jsonObject)

        assertEquals(AccountRateLimits(null, RateLimitWindow(50, null, null)),
            parse("""{"rateLimits":{"primary":null,"secondary":{"usedPercent":50}}}"""))
        assertNull(parse("""{"rateLimits":{"primary":{"windowDurationMins":300}}}"""))
        assertEquals(AccountRateLimits(null, null, additionalBuckets = listOf(
            AccountRateLimitBucket("another-meter", null, RateLimitWindow(25, null, null), null),
        )), parse("""{"rateLimits":{"limitId":"another-meter","primary":{"usedPercent":25}}}"""))
        assertNull(parse("""{"rateLimits":{"limitId":true,"primary":{"usedPercent":25}}}"""))
        assertNull(parse("""{"rateLimits":null,"rateLimitsByLimitId":null}"""))
    }

    @Test fun `independent-only quotas tolerate missing labels and deduplicate the legacy mirror and aliases`() {
        val limits = assertNotNull(parseAccountRateLimits(wireJson.parseToJsonElement("""
            {
              "rateLimits": {"limitId": "example-model", "planType": "promax", "primary": {"usedPercent": 99}},
              "rateLimitsByLimitId": {
                "codex": {"limitId": "third-meter", "primary": {"usedPercent": 5}},
                "example-alias": {"limitId": "example-model", "primary": {"usedPercent": 22}},
                "example-model": {"limitName": "  ", "primary": {"usedPercent": 0, "resetsAt": 0}},
                "invalid": {"limitName": "Invalid", "primary": {"usedPercent": -1}},
                "invalid-type": "unavailable"
              }
            }
        """).jsonObject))

        assertNull(limits.primary)
        assertNull(limits.secondary)
        assertEquals("promax", limits.planType)
        assertEquals(listOf(
            AccountRateLimitBucket("example-model", null, RateLimitWindow(0, null, null), null),
            AccountRateLimitBucket("third-meter", null, RateLimitWindow(5, null, null), null),
        ), limits.additionalBuckets)
    }

    @Test fun `quota plan metadata remains available without usage windows`() {
        fun parsePlan(plan: String) = parseAccountRateLimits(wireJson.parseToJsonElement(
            """{"rateLimits":{"planType":"$plan"},"rateLimitsByLimitId":{"codex":{"primary":{"usedPercent":null}}}}""",
        ).jsonObject)

        assertEquals(AccountRateLimits(null, null, planType = "prolite"), parsePlan("prolite"))
        assertEquals(AccountRateLimits(null, null, planType = "future_plan"), parsePlan("future_plan"))
        assertNull(parsePlan("unknown"))
    }

    @Test fun `traffic sizes match UTF8 without exposing message contents`() = runTest {
        val texts = listOf("plain", "中文😀", "\uD800", "\uDC00", "a\uD800b")
        texts.forEach { assertEquals(it.toByteArray(Charsets.UTF_8).size.toLong(), utf8Size(it)) }
        val t = FixtureTransport()
        val traffic = mutableListOf<Pair<String, Long>>()
        val rpc = RpcClient(t, onTraffic = { direction, bytes -> traffic += direction to bytes })
        rpc.connect()
        assertTrue(traffic.any { it.first == "rx" && it.second > 0 })
        assertEquals(t.sent.sumOf { it.toString().toByteArray().size.toLong() }, traffic.filter { it.first == "tx" }.sumOf { it.second })
        rpc.close()
        val safe = RpcClient(FixtureTransport(), onTraffic = { _, _ -> error("diagnostics failed") })
        safe.connect()
        safe.close()
    }

    private val questionParams = """{"threadId":"thread","turnId":"turn","itemId":"call-q","isBlocking":false,"questions":[{"id":"scope","header":"Scope","question":"How far?","isOther":true,"options":[{"label":"Structures","description":"Prepare structures"}]}]}"""

    @Test fun `questions use response IDs and cannot be resubmitted after submission or remote resolution`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":0,"method":"item/tool/requestUserInput","params":$questionParams}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertFalse(request.supportedApproval)
        assertFalse(request.isBlocking)
        assertEquals("How far?", request.userQuestions?.single()?.question)
        val before = t.sent.size
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("wrong" to listOf("A"))) }
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("scope" to listOf(""))) }
        assertEquals(before, t.sent.size)
        rpc.answerQuestions(request, mapOf("scope" to listOf("Custom answer")))
        assertEquals(JsonPrimitive(0), t.sent.last()["id"])
        assertEquals(wireJson.parseToJsonElement("""{"answers":{"scope":{"answers":["Custom answer"]}}}"""), t.sent.last()["result"])
        assertFailsWith<IllegalStateException> { rpc.answerQuestions(request, mapOf("scope" to listOf("Structures"))) }
        t.incoming("""{"method":"serverRequest/resolved","params":{"threadId":"thread","requestId":0}}""")
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("scope" to listOf("Structures"))) }
        rpc.close()
    }

    @Test fun `questions resolved elsewhere and old connection questions cannot be answered`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":"q","method":"item/tool/requestUserInput","params":$questionParams}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request.copy(epoch = "old"), mapOf("scope" to listOf("A"))) }
        t.incoming("""{"method":"serverRequest/resolved","params":{"threadId":"thread","requestId":"q"}}""")
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("scope" to listOf("A"))) }
        rpc.close()
    }

    @Test fun `invalid question requests fail validation instead of exposing a partial form`() {
        val params = wireJson.parseToJsonElement(questionParams).jsonObject
        assertNotNull(UserQuestions.parseRequest(params))
        val question = params.array("questions").single()
        assertNull(UserQuestions.parseRequest(JsonObject(params + ("questions" to JsonArray(listOf(question, question))))))
        assertNull(UserQuestions.parseRequest(JsonObject(params + ("questions" to JsonArray(listOf(JsonNull))))))
        assertNull(UserQuestions.parseRequest(JsonObject(params + ("questions" to JsonArray(emptyList())))))
        assertNull(UserQuestions.parseRequest(JsonObject(params - "threadId")))
    }

    @Test fun `question options are enforced unless the server permits free text`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val params = questionParams.replace("\"isOther\":true", "\"isOther\":false").replace("\"isBlocking\":false,", "")
        t.incoming("""{"id":5,"method":"item/tool/requestUserInput","params":$params}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertTrue(request.isBlocking)
        assertFailsWith<IllegalArgumentException> { rpc.answerQuestions(request, mapOf("scope" to listOf("invented"))) }
        assertFalse(rpc.questionsSubmitted(request))
        rpc.answerQuestions(request, mapOf("scope" to listOf("Structures")))
        assertTrue(rpc.questionsSubmitted(request))
        rpc.close()
    }

    @Test fun `timing callback is optional and cannot change request delivery`() = runTest {
        val t = FixtureTransport()
        val timings = mutableListOf<Triple<String, Long, String>>()
        val rpc = RpcClient(t, onTiming = { method, elapsed, outcome ->
            timings += Triple(method, elapsed, outcome)
            error("diagnostic sink failure")
        })
        rpc.connect()
        val response = async { rpc.request("thread/read", buildJsonObject { put("threadId", "private-session") }) }
        testScheduler.runCurrent()
        t.respond(t.sent.last(), buildJsonObject { put("text", "private-message") })
        assertEquals("private-message", response.await().string("text"))
        assertEquals(listOf("initialize", "thread/read"), timings.map { it.first })
        assertTrue(timings.all { it.second >= 0 && it.third == "ok" })
        assertFalse(timings.toString().contains("private"))
        rpc.close()
    }

    @Test fun `initialization uses official framing and opts into collaboration mode APIs`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t, clientVersion = "0.1.59"); rpc.connect()
        assertEquals(listOf("initialize", "initialized"), t.sent.map { it.string("method") })
        assertFalse(t.sent.first().containsKey("jsonrpc"))
        assertEquals("0.1.59", t.sent.first().obj("params").obj("clientInfo").string("version"))
        assertEquals(true, t.sent.first().obj("params").obj("capabilities")["experimentalApi"]?.jsonPrimitive?.boolean)
        rpc.close()
    }

    @Test fun `closed transport rejects approval and question submission before fencing`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":"a-1","method":"item/commandExecution/requestApproval","params":{"threadId":"thread","command":"pwd"}}""")
        val approval = (rpc.events.receive() as RpcEvent.Request).request
        t.incoming("""{"id":"q-1","method":"item/tool/requestUserInput","params":$questionParams}""")
        val question = (rpc.events.receive() as RpcEvent.Request).request
        t.isOpen = false
        assertFailsWith<IllegalStateException> { rpc.approve(approval, "accept") }
        assertFalse(rpc.approvalSubmitted(approval))
        assertFailsWith<IllegalStateException> { rpc.answerQuestions(question, mapOf("scope" to listOf("Structures"))) }
        assertFalse(rpc.questionsSubmitted(question))
        t.isOpen = true
        rpc.approve(approval, "accept")
        assertTrue(rpc.approvalSubmitted(approval))
        rpc.close()
    }

    @Test fun `ssh prompt bridge cancels immediately when parent connection job is cancelled`() = runBlocking {
        val parent = Job()
        val entered = CompletableDeferred<Unit>()
        val worker = async(Dispatchers.Default) {
            runPromptInterruptibly(parent) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        parent.cancel()
        withTimeout(2_000) {
            assertFailsWith<CancellationException> { worker.await() }
        }
        val jumps = listOf(SshEndpoint("jump1.example", 22, "u"), SshEndpoint("jump2.example", 2222, "u"))
        assertEquals("", hopRoutePrefix(jumps, 0))
        assertEquals("jump1.example:22", hopRoutePrefix(jumps, 1))
        assertEquals("jump1.example:22->jump2.example:2222", hopRoutePrefix(jumps, 2))
    }

    @Test fun `out of order results are matched to their requests`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val a = async { rpc.request("thread/list") }; val b = async { rpc.request("model/list") }
        testScheduler.runCurrent()
        t.respond(t.sent.last(), buildJsonObject { put("value", "models") })
        t.respond(t.sent[t.sent.lastIndex - 1], buildJsonObject { put("value", "threads") })
        assertEquals("models", b.await().string("value")); assertEquals("threads", a.await().string("value")); rpc.close()
    }

    @Test fun `lost response to mutation is uncertain and is never retried`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t, 100); rpc.connect()
        assertFailsWith<UncertainDelivery> { rpc.request("turn/start", mutation = true) }
        assertEquals(1, t.sent.count { it.string("method") == "turn/start" }); rpc.close()
    }

    @Test fun `server rejection is distinct from uncertain delivery`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val result = async { runCatching { rpc.request("turn/start", mutation = true) } }
        testScheduler.runCurrent()
        t.incoming(jsonObject("id" to t.sent.last()["id"], "error" to buildJsonObject { put("code", -32602); put("message", "invalid") }).toString())
        assertIs<RpcException>(result.await().exceptionOrNull()); rpc.close()
    }

    @Test fun `approval resolved by another client cannot be answered again`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":"server-1","method":"item/commandExecution/requestApproval","params":{"threadId":"thread","command":"pwd"}}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        rpc.approve(request, "accept")
        assertEquals("accept", t.sent.last().obj("result").string("decision"))
        t.incoming("""{"method":"serverRequest/resolved","params":{"threadId":"thread","requestId":"server-1"}}""")
        assertFailsWith<IllegalArgumentException> { rpc.approve(request, "accept") }; rpc.close()
    }

    @Test fun `old connection approval cannot be replayed into new connection`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val old = ServerRequest("old-epoch", JsonPrimitive(1), "item/fileChange/requestApproval", JsonObject(emptyMap()))
        assertFailsWith<IllegalArgumentException> { rpc.approve(old, "accept") }; rpc.close()
    }

    @Test fun `unsupported server request fails closed without granting permissions`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":77,"method":"new/permission/request","params":{"unknown":true}}""")
        val req = (rpc.events.receive() as RpcEvent.Request).request
        assertFalse(req.supportedApproval)
        rpc.rejectUnsupported(req)
        assertEquals(-32601, t.sent.last().obj("error")["code"]?.jsonPrimitive?.int)
        assertFalse(t.sent.last().containsKey("result")); rpc.close()
    }

    @Test fun `dynamic tools display their qualified name without taking the shared request`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val sentBeforeCall = t.sent.toList()
        t.incoming("""{"id":78,"method":"item/tool/call","params":{"threadId":"thread","turnId":"turn","callId":"call","namespace":"desktop","tool":"choose","arguments":{"value":"private"}}}""")
        val request = (rpc.events.receive() as RpcEvent.Request).request
        assertTrue(request.isDynamicToolCall)
        assertFalse(request.supportedApproval)
        assertNull(request.userQuestions)
        assertEquals("desktop.choose", request.dynamicToolName)
        assertEquals("choose", request.copy(params = JsonObject(request.params - "namespace")).dynamicToolName)
        assertNull(request.copy(params = JsonObject(request.params - "tool")).dynamicToolName)
        assertNull(request.copy(method = "future/request").dynamicToolName)

        rpc.rejectUnsupported(request)
        assertEquals(sentBeforeCall, t.sent)

        t.incoming("""{"method":"serverRequest/resolved","params":{"requestId":78,"threadId":"thread"}}""")
        assertEquals("serverRequest/resolved", assertIs<RpcEvent.Notification>(rpc.events.receive()).method)
        rpc.rejectUnsupported(request)
        assertEquals(sentBeforeCall, t.sent)
        assertTrue(rpc.isConnected)
        rpc.close()
    }

    @Test fun `stop a turn while a dynamic tool request is waiting`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        t.incoming("""{"id":78,"method":"item/tool/call","params":{"threadId":"thread","turnId":"turn","tool":"desktop"}}""")
        assertTrue(assertIs<RpcEvent.Request>(rpc.events.receive()).request.isDynamicToolCall)

        val stopped = async { CodexApi(rpc).interrupt("thread", "turn") }
        yield()
        val stop = t.sent.last()
        assertEquals("turn/interrupt", stop.string("method"))
        assertEquals("thread", stop.obj("params").string("threadId"))
        assertEquals("turn", stop.obj("params").string("turnId"))
        t.respond(stop, buildJsonObject {})
        stopped.await()
        rpc.close()
    }

    @Test fun `transport disconnection releases pending requests`() = runTest {
        val t = FixtureTransport(); val rpc = RpcClient(t); rpc.connect()
        val pending = async { runCatching { rpc.request("thread/read") } }
        testScheduler.runCurrent(); t.disconnected(IllegalStateException("offline"))
        assertTrue(pending.await().isFailure); assertIs<RpcEvent.Disconnected>(rpc.events.receive())
    }

    @Test fun `timeline final item replaces deltas and ignores late deltas`() {
        val start = Conversation("t")
        val delta = wireJson.parseToJsonElement("""{"threadId":"t","turnId":"turn","itemId":"i","delta":"hel"}""").jsonObject
        val partial = Timeline.notification(start, "item/agentMessage/delta", delta)
        val final = wireJson.parseToJsonElement("""{"threadId":"t","turnId":"turn","item":{"id":"i","type":"agentMessage","text":"hello","newField":123}}""").jsonObject
        val completed = Timeline.notification(partial, "item/completed", final)
        assertEquals("hello", Timeline.notification(completed, "item/agentMessage/delta", delta).items.single().text)
        assertEquals(completed, Timeline.notification(completed, "item/completed", final))
    }

    @Test fun `image view items expose their remote path for the client image viewer`() {
        val item = Timeline.parseItem(
            buildJsonObject {
                put("id", "image-item")
                put("type", "imageView")
                put("path", "/tmp/remote/plan.png")
            }, "turn", true,
        )
        assertEquals("imageView", item.kind)
        assertEquals(listOf("/tmp/remote/plan.png"), item.imagePaths)
        assertTrue(item.text.isEmpty())
        assertTrue(item.complete)
    }

    @Test fun `pagination retains newer live version of overlapping items`() {
        val fresh = TimelineItem("i", "turn", "agentMessage", "new", true)
        val old = fresh.copy(text = "old")
        val merged = Timeline.older(Conversation("t", listOf(fresh)), Conversation("t", listOf(old), nextCursor = "next"))
        assertEquals(listOf(fresh), merged.items); assertEquals("next", merged.nextCursor)
    }

    @Test fun `unknown item is visible and does not break history`() {
        val item = Timeline.parseItem(buildJsonObject { put("id", "x"); put("type", "futureTool") }, "turn", true)
        assertTrue(item.text.contains("futureTool"))
    }

    @Test fun `history refresh preserves older loaded pages and completed events during fetch`() {
        val old = TimelineItem("old", "turn0", "agentMessage", "older", true)
        val partial = TimelineItem("i", "turn1", "agentMessage", "hel")
        val before = Conversation("t", listOf(old, partial), "turn1", "cursor-old", "active")
        val finished = partial.copy(text = "hello", complete = true)
        val arrived = TimelineItem("new", "turn2", "agentMessage", "next", true)
        val live = before.copy(items = listOf(old, finished, arrived), activeTurn = null, status = "completed")
        val page = Conversation("t", listOf(partial), "turn1", "cursor-new", "active")
        val merged = Timeline.refresh(before, live, page)
        assertEquals(listOf(old, finished, arrived), merged.items)
        assertNull(merged.activeTurn)
        assertEquals("cursor-old", merged.nextCursor)
    }

    @Test fun `authoritative refresh replaces stale cached text`() {
        val stale = TimelineItem("i", "turn", "agentMessage", "stale", true)
        val before = Conversation("t", listOf(stale))
        val page = before.copy(items = listOf(stale.copy(text = "server")))
        assertEquals("server", Timeline.refresh(before, before, page).items.single().text)
    }

    @Test fun `shell parameters cannot break out of single quoted argument`() {
        assertEquals("'a'\"'\"'b'", shellQuote("a'b"))
        assertEquals("'\$(whoami)'", shellQuote("\$(whoami)"))
        assertFailsWith<IllegalArgumentException> { shellQuote("a\u0000b") }
    }
}
