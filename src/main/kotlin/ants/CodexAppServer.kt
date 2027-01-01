package ants

import org.operaton.bpm.engine.externaltask.LockedExternalTask
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS

/** Runs a tool-free Assignment in one local App Server. Its ephemeral thread is valid only in this process. */
internal fun AgentLauncher.appServerAssignment(
    task: LockedExternalTask, instance: String, agent: Agent, run: String, cwd: Path, transcript: Transcript.Writer,
    started: (String) -> Unit, prompt: String, schema: Map<*, *>, judge: AgentLauncher.Judge, level: Level,
): Map<*, *> {
    val process = cli("codex", home, APP_SERVER_ARGS).taskIdentity(run, task.activityId, instance)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    clis[process] = run
    val exchange = AppServerExchange(process)
    try {
        requireActive(task)
        exchange.initialize(cliHome("codex"), experimental = true)
        exchange.requireSubscription()
        val thread = exchange.request("thread/start", mapOf(
            "model" to level.model, "modelProvider" to "openai", "allowProviderModelFallback" to false,
            "cwd" to cwd.toAbsolutePath().toString(),
            "approvalPolicy" to "never", "sandbox" to "read-only", "ephemeral" to true,
            "environments" to emptyList<Any>(), "isolatedDynamicTools" to true,
            "baseInstructions" to "Complete the Assignment from the supplied text. Return the requested Result.",
            "developerInstructions" to agent.instructions,
        ))
        val isolated = thread.path("isolatedDynamicTools")
        if (!isolated.isBoolean || !isolated.asBoolean() || thread.path("approvalPolicy").stringValue("") != "never")
            throw AgentLauncher.Failed("Codex App Server did not confirm tool isolation for the restricted Assignment.")
        if (thread.path("modelProvider").stringValue("") != "openai" || thread.path("model").stringValue("") != level.model)
            throw AgentLauncher.Failed("Codex App Server did not confirm the requested subscription provider and model.")
        val threadId = thread.path("thread").requiredId("thread")
        started(threadId)
        var message = prompt
        while (true) {
            transcript.appServerLine("user", "message" to mapOf("role" to "user", "content" to message))
            val beforeResponse = ArrayDeque<JsonNode>()
            val turnId = exchange.request("turn/start", mapOf(
                "threadId" to threadId, "outputSchema" to schema, "effort" to level.effort,
                "input" to listOf(mapOf("type" to "text", "text" to message)),
            )) { event ->
                if (beforeResponse.size == 256) throw AgentLauncher.Failed("Codex App Server sent too many events before acknowledging the turn.")
                beforeResponse.addLast(event)
            }.path("turn").requiredId("turn")
            var answer: String? = null
            while (true) {
                val event = beforeResponse.removeFirstOrNull() ?: exchange.read()
                val params = event.path("params")
                val method = event.path("method").stringValue("")
                if (method !in TURN_EVENTS) continue
                val eventThread = params.path("threadId").stringValue("")
                if (eventThread.isBlank()) throw AgentLauncher.Failed("Codex App Server sent a turn event without a thread id.")
                if (eventThread != threadId) continue
                when (method) {
                    "item/started", "item/completed" -> {
                        val eventTurn = params.path("turnId").stringValue("")
                        if (eventTurn.isBlank()) throw AgentLauncher.Failed("Codex App Server sent an item without a turn id.")
                        if (eventTurn != turnId) continue
                        val item = params.path("item")
                        val type = item.path("type").stringValue("")
                        if (type !in TEXT_ITEMS) throw AgentLauncher.Failed("Codex App Server sent an unsupported item in a restricted Assignment.")
                        if (method != "item/completed" || type != "agentMessage") continue
                        answer = item.path("text").stringValue(null)
                            ?: throw AgentLauncher.Failed("Codex App Server sent a completed message without text.")
                        transcript.appServerLine("item.completed", "item" to mapOf(
                            "type" to "agent_message", "id" to item.path("id").stringValue(""), "text" to answer,
                        ))
                    }
                    "turn/completed" -> {
                        val turn = params.path("turn")
                        if (turn.requiredId("completed turn") != turnId) continue
                        val status = turn.path("status").stringValue("unknown")
                        if (status != "completed") {
                            val error = turn.path("error").path("message").stringValue("")
                            codexLimit(error, clock)?.let { reset ->
                                throw AgentLauncher.Failed("Codex reached its usage limit. Start fresh after ${clock.local(reset)}.")
                            }
                            throw AgentLauncher.Failed("Codex App Server ended the turn with status $status.", error.ifBlank { null })
                        }
                        break
                    }
                }
            }
            val result = answer?.let { runCatching { ResultContract.withoutNulls(appServerJson.readValue(it, Map::class.java)) }.getOrNull() }
            var correction: String? = null
            judge.judge(result, listOf(answer)) { correction = it }
            judge.failure?.let { throw it }
            judge.valid?.let {
                exchange.closeInput()
                if (!process.waitFor(RPC_TIMEOUT_SECONDS, SECONDS))
                    throw AgentLauncher.Failed("Codex App Server did not exit after completing the Assignment.")
                if (process.exitValue() != 0)
                    throw AgentLauncher.Failed("Codex App Server exited with code ${process.exitValue()}.")
                transcript.appServerLine("result", "structured_output" to it)
                return it
            }
            message = checkNotNull(correction)
            exchange.requireSubscription()
        }
    } catch (_: IOException) {
        throw AgentLauncher.Failed("Codex App Server closed its input before completing the Assignment.")
    } finally {
        if (process.isAlive) kill(process)
        try {
            exchange.close()
            process.waitFor(RPC_TIMEOUT_SECONDS, SECONDS)
        } finally {
            clis -= process
        }
    }
}

private fun Transcript.Writer.appServerLine(type: String, field: Pair<String, Any>) =
    line(appServerJson.writeValueAsString(mapOf("type" to type, field)))

private fun JsonNode.requiredId(what: String): String = path("id").stringValue("").takeIf(String::isNotBlank)
    ?: throw AgentLauncher.Failed("Codex App Server sent a $what without an id.")

internal class AppServerExchange(private val process: Process) : AutoCloseable {
    private val input = process.outputWriter()
    private val lines = ArrayBlockingQueue<Result<String?>>(256)
    private val reader = Thread.ofVirtual().start {
        try {
            process.inputReader().useLines { stream -> stream.forEach { lines.put(Result.success(it)) } }
            lines.put(Result.success(null))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: IOException) {
            lines.put(Result.failure(e))
        }
    }
    private var nextId = 0

    fun initialize(home: Path, experimental: Boolean = false) {
        val init = request("initialize", mapOf(
            "clientInfo" to mapOf("name" to "ants", "version" to "1"),
            "capabilities" to mapOf("experimentalApi" to experimental),
        ))
        val reportedHome = init.path("codexHome").stringValue("")
        if (reportedHome.isEmpty() || !runCatching { Files.isSameFile(Path.of(reportedHome), home) }.getOrDefault(false))
            throw AgentLauncher.Failed("Codex App Server did not verify Ants' Codex home.")
        send(mapOf("method" to "initialized"))
    }

    private fun send(message: Map<String, Any?>) {
        input.write(appServerJson.writeValueAsString(message))
        input.newLine()
        input.flush()
    }

    fun accountStatus(): JsonNode = request("account/read", mapOf("refreshToken" to false))

    fun requireSubscription() {
        val auth = codexSubscriptionAuth(accountStatus())
        if (auth != SubscriptionAuth.SUBSCRIPTION) throw AgentLauncher.Failed("Codex: ${auth.label}. See Settings.")
    }

    fun request(method: String, params: Map<String, Any?>, event: (JsonNode) -> Unit = {}): JsonNode {
        val id = ++nextId
        send(mapOf("id" to id, "method" to method, "params" to params))
        val deadline = System.nanoTime() + SECONDS.toNanos(RPC_TIMEOUT_SECONDS)
        while (true) {
            val response = read(deadline)
            val responseId = response.path("id")
            if (responseId.isMissingNode) {
                event(response)
                continue
            }
            if (!responseId.isInt || responseId.asInt() != id) throw AgentLauncher.Failed("Codex App Server sent an unexpected response to $method.")
            val result = response.path("result")
            if (!result.isObject) throw AgentLauncher.Failed("Codex App Server rejected $method.", response.path("error").path("message").stringValue(null))
            return result
        }
    }

    fun read(deadline: Long? = null): JsonNode {
        val value = if (deadline == null) lines.take() else {
            val remaining = deadline - System.nanoTime()
            remaining.takeIf { it > 0 }?.let { lines.poll(it, NANOSECONDS) }
                ?: throw AgentLauncher.Failed("Codex App Server did not answer in time.")
        }
        val line = value.getOrNull() ?: run {
            val exit = process.exitValueIfReady()
            throw AgentLauncher.Failed(if (exit == null || exit == 0) "Codex App Server closed its output before completing the Assignment."
                else "Codex App Server exited with code $exit.")
        }
        val event = runCatching { appServerJson.readTree(line) }.getOrNull()
        if (event == null || !event.isObject || (!event.has("id") && !event.path("method").isString))
            throw AgentLauncher.Failed("Codex App Server sent a malformed session event.")
        if (event.has("id") && event.has("method"))
            throw AgentLauncher.Failed("Codex App Server requested a tool or approval in a restricted Assignment.")
        return event
    }

    fun closeInput() = input.close()

    override fun close() {
        reader.interrupt()
        try {
            closeInput()
        } catch (_: IOException) {
            // The child may already have closed the pipe.
        }
    }

    private fun Process.exitValueIfReady(): Int? = if (waitFor(1, SECONDS)) exitValue() else null
}

private const val RPC_TIMEOUT_SECONDS = 10L
private val TURN_EVENTS = setOf("item/started", "item/completed", "turn/completed")
private val TEXT_ITEMS = setOf("userMessage", "agentMessage", "reasoning", "plan", "contextCompaction")
private val appServerJson = JsonMapper.shared()
