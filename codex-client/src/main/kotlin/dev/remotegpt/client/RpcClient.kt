package dev.remotegpt.client

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

interface MessageTransport : Closeable {
    val isOpen: Boolean get() = true
    suspend fun connect(onMessage: (String) -> Unit, onClosed: (Throwable?) -> Unit)
    fun send(text: String)
}

/** One instance per connection. IDs and approvals never survive a reconnect. */
class RpcClient(private val transport: MessageTransport, private val timeoutMs: Long = 30_000,
    private val onTiming: (String, Long, String) -> Unit = { _, _, _ -> },
    private val onTraffic: ((String, Long) -> Unit)? = null,
    private val clientVersion: String = "0.1.0",
) : Closeable {
    val epoch = UUID.randomUUID().toString()
    private val eventBuffer = OrderedRpcEvents { disconnected(EventBacklog()); transport.close() }
    val events get() = eventBuffer.output
    private val sequence = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val approvals = ConcurrentHashMap<String, ServerRequest>()
    private val submittedApprovals = ConcurrentHashMap.newKeySet<String>()
    private val barriers = ConcurrentHashMap.newKeySet<CompletableDeferred<Unit>>()
    private val closed = AtomicBoolean(false)
    val isConnected get() = !closed.get()
    @Volatile var disconnectReason: Throwable? = null
        private set

    suspend fun connect(): JsonObject {
        try {
            transport.connect(::receive, ::disconnected)
            val initialized = request("initialize", buildJsonObject {
                putJsonObject("clientInfo") { put("name", "remote_gpt_android"); put("title", "GHub"); put("version", clientVersion) }
                putJsonObject("capabilities") { put("experimentalApi", true) }
            })
            send(buildJsonObject { put("method", "initialized"); putJsonObject("params") {} }.toString())
            return initialized
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    suspend fun request(method: String, params: JsonObject = JsonObject(emptyMap()), mutation: Boolean = false): JsonObject {
        if (closed.get()) throw ClientStateException(ClientErrorCode.CONNECTION_CLOSED, "Connection is closed")
        val id = sequence.incrementAndGet()
        val deferred = CompletableDeferred<JsonObject>()
        val started = System.nanoTime()
        var outcome = "failed"
        var sent = false
        pending[id.toString()] = deferred
        try {
            if (closed.get() || !transport.isOpen) throw ClientStateException(ClientErrorCode.CONNECTION_CLOSED, "Connection is closed")
            send(buildJsonObject { put("id", id); put("method", method); put("params", params) }.toString())
            sent = true
            return withTimeout(timeoutMs) { deferred.await() }.also { outcome = "ok" }
        } catch (e: RpcException) {
            throw RpcException(e.code, e.message.orEmpty(), method)
        } catch (e: TimeoutCancellationException) {
            if (mutation && sent) throw UncertainDelivery(method, e)
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (mutation && sent) throw UncertainDelivery(method, e)
            throw e
        } finally {
            pending.remove(id.toString())
            // Diagnostics cannot affect delivery semantics or leak request arguments.
            runCatching { onTiming(method, (System.nanoTime() - started) / 1_000_000, outcome) }
        }
    }

    fun approvalSubmitted(request: ServerRequest): Boolean = request.epoch == epoch && request.id.toString() in submittedApprovals

    fun approve(request: ServerRequest, decision: String) {
        if (closed.get() || !transport.isOpen) throw ClientStateException(ClientErrorCode.CONNECTION_CLOSED, "Connection is closed")
        if (request.epoch != epoch || approvals[request.id.toString()] != request) {
            throw ClientArgumentException(ClientErrorCode.REQUEST_EXPIRED, "Approval request has expired")
        }
        if (!request.supportedApproval) {
            throw ClientArgumentException(ClientErrorCode.UNSUPPORTED_APPROVAL, "Unsupported approval method")
        }
        require(decision in setOf("accept", "acceptForSession", "decline", "cancel"))
        if (!submittedApprovals.add(request.id.toString())) {
            throw ClientStateException(ClientErrorCode.APPROVAL_ALREADY_SUBMITTED, "Approval already submitted")
        }
        send(buildJsonObject {
            put("id", request.id); putJsonObject("result") { put("decision", decision) }
        }.toString())
        // Keep pending until serverRequest/resolved: send() is not an acknowledgement.
    }

    fun questionsSubmitted(request: ServerRequest): Boolean = request.epoch == epoch && request.id.toString() in submittedApprovals

    fun answerQuestions(request: ServerRequest, answers: Map<String, List<String>>) {
        if (closed.get() || !transport.isOpen) throw ClientStateException(ClientErrorCode.CONNECTION_CLOSED, "Connection is closed")
        if (request.epoch != epoch || approvals[request.id.toString()] != request) {
            throw ClientArgumentException(ClientErrorCode.REQUEST_EXPIRED, "Question request has expired")
        }
        val questions = request.userQuestions
            ?: throw ClientArgumentException(ClientErrorCode.UNSUPPORTED_QUESTION, "Unsupported question payload")
        if (answers.keys != questions.map { it.id }.toSet()) {
            throw ClientArgumentException(ClientErrorCode.INCOMPLETE_ANSWERS, "Answer every question")
        }
        questions.forEach { question ->
            val answer = answers.getValue(question.id)
            if (answer.size != 1 || answer.single().isBlank()) {
                throw ClientArgumentException(ClientErrorCode.INCOMPLETE_ANSWERS, "Answer every question")
            }
            if (!(question.options.isEmpty() || question.isOther || question.options.any { it.label == answer.single() })) {
                throw ClientArgumentException(ClientErrorCode.INVALID_OPTION_ANSWER, "Select one of the provided options")
            }
        }
        if (!submittedApprovals.add(request.id.toString())) {
            throw ClientStateException(ClientErrorCode.ANSWER_ALREADY_SUBMITTED, "Answer already submitted")
        }
        // A send failure can have uncertain delivery. Keep the submission fenced
        // until resolution or reconnect, just like permission responses.
        send(buildJsonObject {
            put("id", request.id)
            putJsonObject("result") {
                putJsonObject("answers") {
                    answers.forEach { (id, values) -> putJsonObject(id) {
                        put("answers", JsonArray(values.map(::JsonPrimitive)))
                    } }
                }
            }
        }.toString())
    }

    fun rejectUnsupported(request: ServerRequest) {
        if (request.epoch != epoch || !approvals.containsKey(request.id.toString())) return
        send(buildJsonObject {
            put("id", request.id)
            putJsonObject("error") { put("code", -32601); put("message", "This client cannot handle ${request.method}; no permission was granted.") }
        }.toString())
        approvals.remove(request.id.toString())
    }

    /** Apply preceding notifications before merging a history snapshot, avoiding doubled deltas. */
    suspend fun awaitEventsApplied() {
        val applied = CompletableDeferred<Unit>()
        barriers += applied
        try {
            if (closed.get()) throw ClientStateException(ClientErrorCode.CONNECTION_CLOSED, "Connection is closed")
            eventBuffer.offer(RpcEvent.Barrier(applied), 0)
            withTimeout(timeoutMs) { applied.await() }
        } finally { barriers -= applied }
    }

    private fun send(text: String) {
        transport.send(text)
        onTraffic?.let { observer -> runCatching { observer("tx", utf8Size(text)) } }
    }

    private fun receive(text: String) {
        if (closed.get()) return
        onTraffic?.let { observer -> runCatching { observer("rx", utf8Size(text)) } }
        try {
            val msg = wireJson.parseToJsonElement(text) as? JsonObject ?: return
            val method = msg.string("method")
            val id = msg["id"]
            if (method != null) {
                val params = msg.obj("params")
                if (id != null) {
                    val req = ServerRequest(epoch, id, method, params)
                    // A dynamic tool call may also reach the client that can run it. Observe it
                    // without retaining it as a replyable request or taking the server callback.
                    if (!req.isDynamicToolCall) approvals[id.toString()] = req
                    eventBuffer.offer(RpcEvent.Request(req), text.length)
                } else {
                    if (method == "serverRequest/resolved") {
                        approvals.remove(params["requestId"].toString())
                        submittedApprovals.remove(params["requestId"].toString())
                    }
                    eventBuffer.offer(RpcEvent.Notification(method, params), text.length)
                }
            } else if (id != null) {
                val idKey = (id as? JsonPrimitive)?.contentOrNull ?: return
                pending.remove(idKey)?.let { waiter ->
                    if (msg["error"] is JsonObject) {
                        val error = msg.obj("error")
                        waiter.completeExceptionally(RpcException(error["code"]?.jsonPrimitive?.intOrNull ?: -1, error.string("message") ?: "Request failed"))
                    } else waiter.complete(msg["result"] as? JsonObject ?: JsonObject(emptyMap()))
                }
            }
        } catch (e: Exception) { disconnected(e); transport.close() }
    }

    private fun disconnected(reason: Throwable?) {
        if (!closed.compareAndSet(false, true)) return
        disconnectReason = reason
        approvals.clear()
        submittedApprovals.clear()
        pending.values.forEach { it.completeExceptionally(reason ?: ClientStateException(ClientErrorCode.CONNECTION_CLOSED, "Connection is closed")) }
        pending.clear()
        barriers.forEach { it.completeExceptionally(reason ?: ClientStateException(ClientErrorCode.CONNECTION_CLOSED, "Connection is closed")) }
        barriers.clear()
        eventBuffer.close(reason)
    }

    /** Invalidate requests immediately; callers may dispose blocking SSH resources on IO. */
    fun invalidate() = disconnected(null)
    override fun close() { invalidate(); transport.close() }
}

/** Count wire UTF-8 bytes without allocating a second copy of large history replies. */
internal fun utf8Size(text: String): Long {
    var bytes = 0L
    var index = 0
    while (index < text.length) {
        val c = text[index++]
        bytes += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            c.isHighSurrogate() && index < text.length && text[index].isLowSurrogate() -> { index++; 4 }
            c.isSurrogate() -> 1
            else -> 3
        }
    }
    return bytes
}
