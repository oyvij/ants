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

    private fun shippedAssignment(provider: String) {
        val cli = fixture(provider)
        val shipped = javaClass.getResource("/shipped/processes/set-up-vault.bpmn")!!.readText()
        val key = "set_up_vault"
        // Use the shipped Assignment, schema and flow with an Agent on the provider being tested.
        deploy(key, shipped.replace("""name="ants.agent" value="a-librarian"""", """name="ants.agent" value="writer""""))
        val run = start(key)
        val output = """{"questions":[{"id":"readers","title":"Readers","ask":"Who reads the Vault?","context":"Sets the Note detail.","recommendation":"The user alone.","why":"It is personal."}],"written":false}"""
        cli.session(run, "initvault", "initvault", lines = cli.result(output))

        val round = notification(run)
        val page = browser.get(round).body
        assertContains(page, "Who reads the Vault?")
        assertContains(page, "The user alone.")
        assertContains(cli.prompt(run, "initvault", "initvault"), "Set up or revise the Vault rules")
        assertFalse("Follow the Skill in " in cli.prompt(run, "initvault", "initvault"))

        cli.session(run, "initvault", "initvault", cli.result("""{"questions":[],"written":true}"""), resume = true)
        browser.post("$round/answers", mapOf("answer.readers" to "Only the project team."))
        completed(run)
        assertContains(cli.prompt(run, "initvault", "initvault", 2), "Only the project team.")
        assertEquals(cli.sessionId(run, "initvault", "initvault"), cli.resumedSession(run, "initvault", "initvault"))
    }

    private fun parallelAssignments(provider: String) {
        val cli = fixture(provider)
        deployParity()
        val first = start("assignment-parity", "alpha")
        val second = start("assignment-parity", "beta")
        val runs = listOf(Triple(first, "alpha", listOf(12, 34)), Triple(second, "beta", listOf(56, 78)))
        for ((run, batch, sizes) in runs) {
            cli.session(run, "plan", "plan", cli.result("""{"items":["$batch-one","$batch-two"]}"""))
            sizes.forEachIndexed { index, size ->
                cli.session(run, "measure", "measure-${index + 1}", listOf("wait finish-measuring") + cli.result("""{"size":$size}"""))
            }
            cli.session(run, "report", "report", cli.result("{}"))
        }

        val sessions = mutableSetOf<String>()
        for ((run, batch, _) in runs) {
            eventually { assertContains(cli.prompt(run, "plan", "plan"), """"batch":"$batch"""") }
            for ((index, item) in listOf("$batch-one", "$batch-two").withIndex()) {
                val instance = "measure-${index + 1}"
                eventually { assertContains(cli.prompt(run, "measure", instance), """"item":"$item"""") }
                assertTrue(sessions.add(cli.sessionId(run, "measure", instance)), "A measuring session was shared")
            }
        }
        cli.release("finish-measuring")
        for ((run, _, sizes) in runs) {
            completed(run)
            val received = JsonMapper.shared().readValue(cli.prompt(run, "report", "report").substringAfterLast("\n\n"), Map::class.java)
            assertEquals(mapOf("first" to sizes[0], "second" to sizes[1]), received)
        }
    }

    private fun failures(provider: String) {
        val cli = fixture(provider)
        deployParity()
        val malformed = start("assignment-parity", "malformed")
        val invalid = cli.result("""{"items":42}""")
        if (provider == "claude") {
            cli.session(malformed, "plan", "plan", invalid + "read" + invalid)
        } else {
            cli.session(malformed, "plan", "plan", invalid)
            cli.session(malformed, "plan", "plan", invalid, resume = true)
        }
        val rejected = browser.get(notification(malformed)).body
        assertContains(rejected, "The Result is invalid")
        assertContains(rejected, "items")
        assertFalse(cli.launched(malformed, "measure", "measure-1"))

        val unexpected = start("assignment-parity", "unregistered")
        val failed = browser.get(notification(unexpected)).body
        assertContains(failed, "$provider exited with code 64")
        assertContains(failed, "Unexpected Assignment request: $unexpected/plan/plan/start.1")
        assertFalse(cli.launched(unexpected, "measure", "measure-1"))
    }

    private fun deployParity() = deploy("assignment-parity", javaClass.getResource("/assignment-parity.bpmn")!!.readText())

    private fun completed(run: String) = eventually {
        assertContains(browser.get("/runs/$run").body, """id="state">Completed<""")
    }

    private fun fixture(provider: String): Fixture {
        val claude = if (provider == "claude") FakeClaude() else null
        val codex = if (provider == "codex") FakeCodex() else null
        agentTask(
            claude, mapOf("draft" to null, "notes" to null), agent = "cli: $provider\n",
            extra = "agent-tasks: 4\n" + (codex?.let { "codex:\n  command: [${it.command}]\n" } ?: ""),
        )
        home.resolve("agents/writer.md").writeText(
            "---\ncli: $provider\nskills: draft, notes, init-vault, search-knowledge\n---\nWrite plainly.\n",
        )
        val dir = claude?.dir ?: checkNotNull(codex).dir
        javaClass.getResourceAsStream("/fake-assignment.sh")!!.use { Files.copy(it, dir.resolve("fake-assignment.sh")) }
        dir.resolve("assignments").createDirectories()
        return Fixture(provider, dir)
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

    private class Fixture(private val provider: String, private val dir: Path) {
        fun session(run: String, task: String, instance: String, lines: List<String>, resume: Boolean = false) {
            val folder = dir.resolve("assignments/$run/$task/$instance").createDirectories()
            val turn = if (resume) "resume.2" else "start.1"
            folder.resolve("$turn.tmp").writeText(lines.joinToString("\n", postfix = "\n"))
            Files.move(folder.resolve("$turn.tmp"), folder.resolve("$turn.jsonl"))
        }

        fun release(file: String) = dir.resolve(file).createFile()

        fun result(output: String): List<String> {
            val result = """{"outcome":"done","summary":"Assignment complete.","output":$output}"""
            return if (provider == "claude") {
                listOf("""{"type":"result","subtype":"success","is_error":false,"session_id":"${'$'}SESSION","structured_output":$result}""")
            } else {
                val answer = JsonMapper.shared().writeValueAsString(result.dropLast(1) + ""","needs":null}""")
                listOf(
                    """{"type":"thread.started","thread_id":"${'$'}SESSION"}""",
                    """{"type":"turn.started"}""",
                    """{"type":"item.completed","item":{"id":"result","type":"agent_message","text":$answer}}""",
                    """{"type":"turn.completed","usage":{"input_tokens":10,"cached_input_tokens":0,"output_tokens":10}}""",
                )
            }
        }

        private fun launch(run: String, task: String, instance: String, turn: Int) =
            dir.resolve("assignment-launches/$run/$task/$instance/$turn")

        fun launched(run: String, task: String, instance: String) = Files.exists(launch(run, task, instance, 1))

        fun prompt(run: String, task: String, instance: String, turn: Int = 1): String {
            val stdin = launch(run, task, instance, turn).resolve("stdin").readText().trimEnd()
            return if (provider == "codex") stdin else JsonMapper.shared().readTree(stdin.lineSequence().first()).path("message").path("content").asString()
        }

        fun sessionId(run: String, task: String, instance: String): String {
            val first = launch(run, task, instance, 1)
            return if (provider == "codex") first.resolve("thread").readText() else flag(first, "--session-id")
        }

        fun resumedSession(run: String, task: String, instance: String) =
            flag(launch(run, task, instance, 2), if (provider == "codex") "resume" else "--resume")

        private fun flag(launch: Path, flag: String) =
            launch.resolve("argv").readLines().zipWithNext().single { it.first == flag }.second
    }
}
