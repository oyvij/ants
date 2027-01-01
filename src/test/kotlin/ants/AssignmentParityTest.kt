package ants

import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AssignmentParityTest : AntsTest() {
    private val browser by lazy { browser().also { it.login() } }

    @Test
    fun `Claude Code passes the shipped Vault Assignment Result to its Round`() = shippedAssignment("claude")

    @Test
    fun `Codex passes the shipped Vault Assignment Result to its Round`() = shippedAssignment("codex")

    @Test
    fun `Claude Code routes parallel Assignments by Run and Task instance`() = parallelAssignments("claude")

    @Test
    fun `Codex routes parallel Assignments by Run and Task instance`() = parallelAssignments("codex")

    @Test
    fun `Claude Code shows malformed Results and unexpected fixture requests as Task failures`() = failures("claude")

    @Test
    fun `Codex shows malformed Results and unexpected fixture requests as Task failures`() = failures("codex")

    private fun shippedAssignment(aiProvider: String) {
        val cli = fixture(aiProvider)
        val shipped = javaClass.getResource("/shipped/processes/set-up-vault.bpmn")!!.readText()
        val key = "set_up_vault"
        // Use the shipped Process with an Agent on the AI provider being tested.
        deploy(key, shipped.replace("""name="ants.agent" value="a-librarian"""", """name="ants.agent" value="writer""""))
        val run = start(key)
        val assignment = AssignmentKey(run, "initvault")
        val output = """{"questions":[{"id":"readers","title":"Readers","ask":"Who reads the Vault?","context":"Sets the Note detail.","recommendation":"The user alone.","why":"It is personal."}],"written":false}"""
        cli.session(assignment, cli.result(output))
        cli.session(assignment, cli.result("""{"questions":[],"written":true}"""), resume = true)
        cli.ready()

        val round = notification(run)
        val page = browser.get(round).body
        assertContains(page, "Who reads the Vault?")
        assertContains(page, "The user alone.")
        val handOff = cli.prompt(assignment)
        assertTrue(handOff.startsWith("The workspace is "), handOff)
        assertContains(handOff, "Set up or revise the Vault rules")

        browser.post("$round/answers", mapOf("answer.readers" to "Only the project team."))
        completed(run)
        assertContains(cli.prompt(assignment, 2), "Only the project team.")
        assertEquals(cli.sessionId(assignment), cli.resumedSession(assignment))
    }

    private fun parallelAssignments(aiProvider: String) {
        val cli = fixture(aiProvider)
        deployParity()
        val first = start("assignment-parity", "alpha")
        val second = start("assignment-parity", "beta")
        val runs = listOf(Triple(first, "alpha", listOf(12, 34)), Triple(second, "beta", listOf(56, 78)))
        for ((run, batch, sizes) in runs) {
            cli.session(AssignmentKey(run, "plan"), cli.result("""{"items":["$batch-one","$batch-two"]}"""))
            sizes.forEachIndexed { index, size ->
                val assignment = AssignmentKey(run, "measure", "measure-${index + 1}")
                val measured = cli.result("""{"size":$size}""")
                if (index == 0) {
                    cli.session(assignment, listOf("wait finish-measuring") + cli.stuck())
                    cli.session(assignment, measured, resume = true)
                } else {
                    cli.session(assignment, listOf("wait finish-measuring") + measured)
                }
            }
            cli.session(AssignmentKey(run, "report"), cli.result("{}"))
        }
        cli.ready()

        val sessions = mutableSetOf<String>()
        for ((run, batch, _) in runs) {
            eventually { assertContains(cli.prompt(AssignmentKey(run, "plan")), """"batch":"$batch"""") }
            for ((index, item) in listOf("$batch-one", "$batch-two").withIndex()) {
                val assignment = AssignmentKey(run, "measure", "measure-${index + 1}")
                eventually { assertContains(cli.prompt(assignment), """"item":"$item"""") }
                assertTrue(sessions.add(cli.sessionId(assignment)), "A measuring session was shared")
            }
        }
        cli.release("finish-measuring")
        val pending = runs.map { (run, batch, _) -> Triple(run, batch, notification(run)) }
        for ((_, batch, entry) in pending) {
            assertContains(browser.get(entry).body, "Confirm the measurement.")
            browser.post(entry, mapOf("action" to "continue", "instruction" to "Use the $batch measurement."))
        }
        for ((run, batch, sizes) in runs) {
            completed(run)
            val resumed = AssignmentKey(run, "measure", "measure-1")
            assertEquals(cli.sessionId(resumed), cli.resumedSession(resumed))
            assertEquals("Use the $batch measurement.", cli.prompt(resumed, 2))
            val received = JsonMapper.shared().readValue(cli.prompt(AssignmentKey(run, "report")).substringAfterLast("\n\n"), Map::class.java)
            assertEquals(mapOf("first" to sizes[0], "second" to sizes[1]), received)
        }
    }

    private fun failures(aiProvider: String) {
        val cli = fixture(aiProvider)
        deployParity()
        val malformed = start("assignment-parity", "malformed")
        val invalid = cli.result("""{"items":42}""")
        if (aiProvider == "claude") {
            cli.session(AssignmentKey(malformed, "plan"), invalid + "read" + invalid)
        } else {
            cli.session(AssignmentKey(malformed, "plan"), invalid)
            cli.session(AssignmentKey(malformed, "plan"), invalid, resume = true)
        }
        cli.ready()
        val rejected = browser.get(notification(malformed)).body
        assertContains(rejected, "The Result is invalid")
        assertContains(rejected, "items")
        assertFalse(cli.launched(AssignmentKey(malformed, "measure", "measure-1")))

        val unexpected = start("assignment-parity", "unregistered")
        val failed = browser.get(notification(unexpected)).body
        assertContains(failed, "$aiProvider exited with code 64")
        assertContains(failed, "Unexpected Assignment request: $unexpected/plan/plan/start.1")
        assertFalse(cli.launched(AssignmentKey(unexpected, "measure", "measure-1")))
    }

    private fun deployParity() = deploy("assignment-parity", javaClass.getResource("/assignment-parity.bpmn")!!.readText())

    private fun completed(run: String) = eventually {
        assertContains(browser.get("/runs/$run").body, """id="state">Completed<""")
    }

    private fun fixture(aiProvider: String): Fixture {
        val claude = if (aiProvider == "claude") FakeClaude() else null
        val codex = if (aiProvider == "codex") FakeCodex() else null
        agentTask(
            claude, mapOf("draft" to null, "notes" to null), agent = "cli: $aiProvider\n",
            extra = "agent-tasks: 4\n" + (codex?.let { "codex:\n  command: [${it.command}]\n" } ?: ""),
        )
        home.resolve("agents/writer.md").writeText(
            "---\ncli: $aiProvider\nskills: draft, notes, init-vault, search-knowledge\n---\nWrite plainly.\n",
        )
        val dir = claude?.dir ?: checkNotNull(codex).dir
        javaClass.getResourceAsStream("/fake-assignment.sh")!!.use { Files.copy(it, dir.resolve("fake-assignment.sh")) }
        dir.resolve("assignments").createDirectories()
        return Fixture(aiProvider, dir)
    }

    private fun deploy(key: String, xml: String) {
        browser.get("/processes")
        val page = browser.upload("/processes", "file", "$key.bpmn", xml.toByteArray()).body
        assertFalse("role=\"alert\"" in page, page)
    }

    private fun start(key: String, prompt: String = ""): String {
        browser.get("/processes/$key")
        val path = browser.post("/processes/$key/runs", mapOf("prompt" to prompt)).path
        assertTrue(path.startsWith("/runs/"), path)
        return path.removePrefix("/runs/")
    }

    private fun notification(run: String): String {
        var path = ""
        eventually {
            val page = browser.get("/notifications").body
            val row = Regex("""<tr[^>]*>(?:(?!</tr>).)*?/runs/$run"(?:(?!</tr>).)*</tr>""", RegexOption.DOT_MATCHES_ALL).find(page)
            path = assertNotNull(Regex("""href="(/notifications/[^"]+)"""").find(assertNotNull(row, page).value)).groupValues[1]
        }
        return path
    }

    private data class AssignmentKey(val run: String, val task: String, val instance: String = task) {
        val path get() = "$run/$task/$instance"
    }

    private class Fixture(private val aiProvider: String, private val dir: Path) {
        fun session(key: AssignmentKey, lines: List<String>, resume: Boolean = false) {
            val folder = dir.resolve("assignments/${key.path}").createDirectories()
            val turn = if (resume) "resume.2" else "start.1"
            folder.resolve("$turn.tmp").writeText(lines.joinToString("\n", postfix = "\n"))
            Files.move(folder.resolve("$turn.tmp"), folder.resolve("$turn.jsonl"))
        }

        fun ready() = dir.resolve("assignments/ready").createFile()

        fun release(file: String) = dir.resolve(file).createFile()

        fun result(output: String) = events(
            """{"outcome":"done","summary":"Assignment complete.","output":$output,"needs":null}""",
        )

        fun stuck() = events(
            """{"outcome":"stuck","summary":"Measurement needs confirmation.","output":null,"needs":"Confirm the measurement."}""",
        )

        private fun events(result: String): List<String> {
            return if (aiProvider == "claude") {
                val structured = result.replace(""","needs":null""", "").replace(""","output":null""", "")
                listOf("""{"type":"result","subtype":"success","is_error":false,"session_id":"${'$'}SESSION","structured_output":$structured}""")
            } else {
                val answer = JsonMapper.shared().writeValueAsString(result)
                listOf(
                    """{"type":"thread.started","thread_id":"${'$'}SESSION"}""",
                    """{"type":"turn.started"}""",
                    """{"type":"item.completed","item":{"id":"result","type":"agent_message","text":$answer}}""",
                    """{"type":"turn.completed","usage":{"input_tokens":10,"cached_input_tokens":0,"output_tokens":10}}""",
                )
            }
        }

        private fun launch(key: AssignmentKey, turn: Int) =
            dir.resolve("assignment-launches/${key.path}/$turn")

        fun launched(key: AssignmentKey) = Files.exists(launch(key, 1))

        fun prompt(key: AssignmentKey, turn: Int = 1): String {
            val stdin = launch(key, turn).resolve("stdin").readText().trimEnd()
            return if (aiProvider == "codex") stdin else JsonMapper.shared().readTree(stdin.lineSequence().first()).path("message").path("content").asString()
        }

        fun sessionId(key: AssignmentKey): String {
            val first = launch(key, 1)
            return if (aiProvider == "codex") first.resolve("thread").readText() else flag(first, "--session-id")
        }

        fun resumedSession(key: AssignmentKey) =
            flag(launch(key, 2), if (aiProvider == "codex") "resume" else "--resume")

        private fun flag(launch: Path, flag: String) =
            launch.resolve("argv").readLines().zipWithNext().single { it.first == flag }.second
    }
}
