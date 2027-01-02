package ants

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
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
    private val http by lazy { HttpClient.newHttpClient() }

    @Autowired
    lateinit var migration: Migration

    @Autowired
    lateinit var catalogue: Catalogue

    @Autowired
    lateinit var cloneRepos: CloneRepos

    @Test
    fun `a migrated Claude Agent launches its original model and effort through an Assignment`() =
        migratedAssignment("claude", "claude-sonnet-5-5", "medium")

    @Test
    fun `a migrated Codex Agent launches its original model and effort through an Assignment`() =
        migratedAssignment("codex", "gpt-5.4", "low")

    private fun migratedAssignment(provider: String, model: String, effort: String) {
        val cli = restrictedFixture(provider)
        val file = home.resolve("agents/writer.md")
        file.writeText(file.readText().replace("tools: []", "tools: []\nmodel: $model"))

        fun launch(label: String): Pair<String?, String?> {
            val run = start("assignment-parity", label)
            val plan = AssignmentKey(run, "plan")
            cli.session(plan, cli.result("""{"items":["a","b"]}"""))
            for ((index, size) in listOf(12, 34).withIndex()) {
                cli.session(AssignmentKey(run, "measure", "measure-${index + 1}"), cli.result("""{"size":$size}"""))
            }
            cli.session(AssignmentKey(run, "report"), cli.result("{}"))
            cli.ready()
            completed(run)
            cli.clearReady()
            assertContains(browser.get("/runs/$run/tasks/plan/transcript").body, "Assignment complete.")
            return cli.modelAndEffort(plan)
        }

        assertEquals(model to effort, launch("before migration"))
        migration.migrate()
        assertContains(file.readText(), "model-pairs:")
        assertEquals(model to effort, launch("after migration"))

        file.writeText(file.readText().replace("effort: $effort", "effort: impossible"))
        val refused = start("assignment-parity", "unsupported effort")
        assertContains(browser.get(notification(refused)).body, "Unsupported $provider effort")
        assertFalse(cli.launched(AssignmentKey(refused, "plan")))
    }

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

    @Test
    fun `a restricted Codex Assignment sends its typed Result to the next Task`() = restrictedAssignment("codex")

    @Test
    fun `a restricted Claude Assignment sends its typed Result to the next Task`() = restrictedAssignment("claude")

    @Test
    fun `a migrated Claude read-only Assignment reads and searches through its scoped tools`() = readOnlyAssignment("claude")

    @Test
    fun `a migrated Codex read-only Assignment reads and searches through its scoped tools`() = readOnlyAssignment("codex")

    private fun readOnlyAssignment(provider: String) {
        val cli = restrictedFixture(provider)
        val agent = home.resolve("agents/writer.md")
        agent.writeText("---\ncli: $provider\nsandbox: read-only\n---\nInspect the files.\n")
        migration.migrate()
        val run = start("assignment-parity", "read-only")
        val workspace = workspace(run)
        val file = workspace.resolve("proof.txt").also { it.writeText("The visible answer is seven.") }
        workspace.resolve("settings.yaml").writeText("hidden content")
        val other = home.resolve("outside.txt").also { it.writeText("outside content") }
        Files.createSymbolicLink(workspace.resolve("external.txt"), other)
        val plan = AssignmentKey(run, "plan")
        val cases = listOf(
            Triple("read_file", mapOf("path" to "proof.txt"), "The visible answer is seven."),
            Triple("find_files", mapOf("pattern" to "*.txt"), "proof.txt"),
            Triple("search_files", mapOf("text" to "answer"), "proof.txt"),
            Triple("read_file", mapOf("path" to "settings.yaml"), null),
            Triple("read_file", mapOf("path" to "external.txt"), null),
            Triple("read_file", mapOf("path" to "../outside.txt"), null),
            Triple("Write", mapOf("path" to "changed.txt", "content" to "forbidden"), null),
        )
        val parallel = AssignmentKey(run, "measure", "measure-1")
        val sharedCases = listOf(
            Triple("read_file", mapOf("root" to "run", "path" to "proof.txt"), "The visible answer is seven."),
            Triple("read_file", mapOf("root" to "run", "path" to "instances/measure-2/note.txt"), null),
        )
        val json = JsonMapper.shared()
        fun calls(checks: List<Triple<String, Map<String, String>, String?>>) =
            if (provider == "codex") checks.mapIndexed { i, (name, args, _) -> "call check$i $name ${json.writeValueAsString(args)}" }
            else emptyList()

        cli.session(plan, calls(cases) + "wait answered-tools" + cli.result("""{"items":["a","b"]}"""))
        cli.session(parallel, calls(sharedCases) + "wait answered-shared" + cli.result("""{"size":7}"""))
        cli.session(AssignmentKey(run, "measure", "measure-2"), cli.result("""{"size":7}"""))
        cli.session(AssignmentKey(run, "report"), cli.result("{}"))
        cli.ready()

        fun verify(key: AssignmentKey, checks: List<Triple<String, Map<String, String>, String?>>) {
            eventually { assertContains(cli.prompt(key), "read or search files") }
            if (provider == "claude") {
                val flags = cli.argv(key)
                val allowed = flags[flags.indexOf("--allowedTools") + 1].split(",")
                assertEquals(setOf("mcp__ants__read_file", "mcp__ants__find_files", "mcp__ants__search_files"), allowed.toSet())
            }
            checks.forEachIndexed { index, (name, args, expected) ->
                val (success, result) = toolReply(cli, key, "check$index", name, args)
                assertEquals(expected != null, success, name)
                if (expected != null) assertEquals(expected, result)
            }
        }
        verify(plan, cases)
        assertEquals("The visible answer is seven.", file.readText())
        assertFalse(Files.exists(workspace.resolve("changed.txt")))
        cli.release("answered-tools")
        verify(parallel, sharedCases)
        cli.release("answered-shared")
        completed(run)
        if (provider == "claude")
            assertContains(toolRequest(cli, plan, "read_file", emptyMap()).path("error").path("message").stringValue(), "No live Agent Task")
        assertContains(browser.get("/runs/$run/tasks/plan/transcript").body, "Assignment complete.")
    }

    private fun toolReply(cli: Fixture, key: AssignmentKey, label: String, name: String, args: Map<String, Any>): Pair<Boolean, String> {
        if (cli.isClaude) {
            val reply = toolRequest(cli, key, name, args).path("result")
            assertTrue(reply.isObject)
            return !reply.path("isError").asBoolean() to reply.path("content").path(0).path("text").asString()
        }
        lateinit var reply: tools.jackson.databind.JsonNode
        eventually { reply = JsonMapper.shared().readTree(cli.toolReply(key, label)) }
        return reply.path("success").asBoolean() to reply.path("contentItems").path(0).path("text").asString()
    }

    private fun toolRequest(cli: Fixture, key: AssignmentKey, name: String, args: Map<String, Any>): tools.jackson.databind.JsonNode {
        val json = JsonMapper.shared()
        val flags = cli.argv(key)
        val server = json.readTree(flags[flags.indexOf("--mcp-config") + 1]).path("mcpServers").path("ants")
        val body = json.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call",
            "params" to mapOf("name" to name, "arguments" to args)))
        val call = HttpRequest.newBuilder(URI(server.path("url").stringValue()))
            .header("Authorization", server.path("headers").path("Authorization").stringValue())
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return json.readTree(http.send(call, HttpResponse.BodyHandlers.ofString()).body())
    }

    @Test
    fun `Claude Code applies document Limits to real file effects`() = documentLimits("claude")

    @Test
    fun `Codex applies document Limits to real file effects`() = documentLimits("codex")

    private fun documentLimits(provider: String) {
        val cli = restrictedFixture(provider, single = true)
        home.resolve("agents/writer.md").writeText("""
            ---
            cli: $provider
            tool-policy: shared
            tools: Read, Write(scout/**), Edit(tickets/**)
            ---
            Work on the requested documents.
        """.trimIndent())
        val run = start("assignment-parity", "document limits")
        val workspace = workspace(run)
        val scout = workspace.resolve("scout").createDirectories()
        val tickets = workspace.resolve("tickets").createDirectories()
        val existing = tickets.resolve("existing.md").also { it.writeText("Original") }
        val repository = workspace.resolve("repos/repo").createDirectories()
        val outside = repository.resolve("code.txt").also { it.writeText("Repository") }
        Files.createSymbolicLink(scout.resolve("link"), repository)
        Files.createSymbolicLink(tickets.resolve("link.md"), outside)
        val cases = listOf(
            Triple("create_file", "scout/new.md", true),
            Triple("create_file", "scout/nested/new.md", true),
            Triple("create_file", "scout/new.md", false),
            Triple("edit_file", "scout/new.md", false),
            Triple("create_file", "tickets/new.md", false),
            Triple("edit_file", "tickets/existing.md", true),
            Triple("create_file", "scout/link/new.md", false),
            Triple("edit_file", "tickets/link.md", false),
            Triple("create_file", "scout/../repos/repo/new.md", false),
            Triple("create_file", "scout-sibling/new.md", false),
            Triple("edit_file", "repos/repo/code.txt", false),
        )
        val plan = AssignmentKey(run, "plan")
        fun args(path: String) = mapOf("path" to path, "content" to "Updated document")
        val json = JsonMapper.shared()
        val calls = if (provider == "codex") cases.mapIndexed { index, (tool, path, _) ->
            "call document$index $tool ${json.writeValueAsString(args(path))}"
        } else emptyList()
        cli.session(plan, calls + "wait checked-documents" + cli.result("""{"items":["a","b"]}"""))
        cli.ready()

        eventually { assertContains(cli.prompt(plan), "Each document or Git operation applies its own Limit") }
        cases.forEachIndexed { index, (tool, path, allowed) ->
            val (success, text) = toolReply(cli, plan, "document$index", tool, args(path))
            assertEquals(allowed, success, "$tool $path $text")
        }
        assertEquals("Updated document", scout.resolve("new.md").readText())
        assertEquals("Updated document", scout.resolve("nested/new.md").readText())
        assertEquals("Updated document", existing.readText())
        assertEquals("Repository", outside.readText())
        assertFalse(Files.exists(repository.resolve("new.md")))
        cli.release("checked-documents")
        completed(run)
    }

    @Test
    fun `Claude Code confines approved Git to its clone`() = gitLimits("claude")

    @Test
    fun `Codex confines approved Git to its clone`() = gitLimits("codex")

    private fun gitLimits(provider: String) {
        val cli = restrictedFixture(provider, "protected-commands:\n  git show --stat: []\n", single = true)
        home.resolve("agents/writer.md").writeText("""
            ---
            cli: $provider
            tool-policy: shared
            tools: Bash(git log --oneline -1), Bash(git diff *), Bash(git show *), Bash(git merge-base *)
            ---
            Inspect the requested repository.
        """.trimIndent())
        val run = start("assignment-parity", "git limits")
        val plan = AssignmentKey(run, "plan")
        if (!gitNamespacesAvailable()) {
            assertContains(browser.get(notification(run)).body, "Ants cannot enforce read-only Git")
            assertFalse(cli.launched(plan))
            return
        }
        val repo = workspace(run).resolve("repos/Client Portal").createDirectories()
        cloneRepos.git(repo, "init", "-q")
        val file = repo.resolve("code.txt").also { it.writeText("First version\n") }
        cloneRepos.git(repo, "add", "code.txt")
        cloneRepos.git(repo, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-qm", "Initial source")
        val head = cloneRepos.git(repo, "rev-parse", "HEAD")
        file.writeText("Second version\n")
        Files.createSymbolicLink(repo.resolveSibling("linked"), repo)
        val cases = listOf(
            Triple("Client Portal", listOf("log", "--oneline", "-1"), "Initial source"),
            Triple("Client Portal", listOf("diff", "HEAD", "--", "code.txt"), "+Second version"),
            Triple("Client Portal", listOf("show", "HEAD:code.txt"), "First version"),
            Triple("Client Portal", listOf("merge-base", "HEAD", "HEAD"), head),
            Triple("Client Portal", listOf("show", "--stat", "HEAD"), null),
            Triple("Client Portal", listOf("diff", "--output=changed.txt"), null),
            Triple("Client Portal", listOf("reset", "--hard"), null),
            Triple("Client Portal", listOf("diff", "--no-index", "code.txt", "/etc/passwd"), null),
            Triple("Client Portal", listOf("log", "-1"), null),
            Triple("linked", listOf("log", "--oneline", "-1"), null),
            Triple("../instances/measure-2/repos/Client Portal", listOf("log", "--oneline", "-1"), null),
        )
        fun args(name: String, command: List<String>) = mapOf("repository" to name, "args" to command)
        val json = JsonMapper.shared()
        val calls = if (provider == "codex") cases.mapIndexed { number, (name, command, _) ->
            "call git$number inspect_git ${json.writeValueAsString(args(name, command))}"
        } else emptyList()
        cli.session(plan, calls + "wait checked-git" + cli.result("""{"items":["a","b"]}"""))
        cli.ready()
        eventually { assertContains(cli.prompt(plan), "Each document or Git operation applies its own Limit") }
        val offered = if (provider == "claude") {
            val flags = cli.argv(plan)
            flags[flags.indexOf("--allowedTools") + 1].split(",").map { it.removePrefix("mcp__ants__") }
        } else {
            val registry = json.readTree(cli.dynamicTools(plan))
            (0 until registry.size()).map { registry.path(it).path("name").asString() }
        }
        assertEquals(listOf("inspect_git"), offered)
        cases.forEachIndexed { number, (name, command, expected) ->
            val (success, result) = toolReply(cli, plan, "git$number", "inspect_git", args(name, command))
            assertEquals(expected != null, success, "$command $result")
            if (expected != null) assertContains(result, expected)
        }
        assertFalse(Files.exists(repo.resolve("changed.txt")))
        assertEquals("Second version\n", file.readText())
        cli.release("checked-git")
        completed(run)
    }

    @Test
    fun `a parallel Assignment inspects its own worktree without opening a sibling checkout`() {
        assumeTrue(gitNamespacesAvailable(), "Bubblewrap namespaces are unavailable.")
        val cli = restrictedFixture("codex")
        home.resolve("agents/writer.md").writeText("---\ncli: codex\ntool-policy: shared\ntools: Bash(git log *), Write(/scout/**)\n---\nInspect the requested repository.\n")
        val run = start("assignment-parity", "instance Git Limits")
        val workspace = workspace(run)
        val repo = workspace.resolve("repos/sample").createDirectories()
        cloneRepos.git(repo, "init", "-q", "-b", "work")
        cloneRepos.git(repo, "config", "ants.workBranch", "work")
        cloneRepos.git(repo, "config", "user.name", "Fixture")
        cloneRepos.git(repo, "config", "user.email", "fixture@example.test")
        cloneRepos.git(repo, "commit", "--allow-empty", "-qm", "Worktree history")
        cloneRepos.git(repo, "checkout", "-qb", "work--private-peer")
        cloneRepos.git(repo, "commit", "--allow-empty", "-qm", "Sibling private history")
        cloneRepos.git(repo, "checkout", "-q", "work")
        val plan = AssignmentKey(run, "plan")
        val instance = AssignmentKey(run, "measure", "measure-1")
        cli.session(plan, cli.result("""{"items":["a","b"]}"""))
        cli.session(instance, listOf(
            """call worktree inspect_git {"repository":"sample","args":["log","-1"]}""",
            """call sibling inspect_git {"repository":"../../measure-2/repos/sample","args":["log","-1"]}""",
            """call all-refs inspect_git {"repository":"sample","args":["log","--all"]}""",
            """call sibling-ref inspect_git {"repository":"sample","args":["show","work--private-peer"]}""",
            """call scoped create_file {"root":"run","path":"scout/history.md","content":"Worktree history"}""",
            """call wrong-root create_file {"path":"scout/blocked.md","content":"Wrong root"}""",
            "wait checked-worktree",
        ) + cli.result("""{"size":7}"""))
        cli.session(AssignmentKey(run, "measure", "measure-2"), cli.result("""{"size":7}"""))
        cli.session(AssignmentKey(run, "report"), cli.result("{}"))
        cli.ready()
        try {
            val (success, history) = toolReply(cli, instance, "worktree", "inspect_git", emptyMap())
            assertTrue(success, history)
            assertContains(history, "Worktree history")
            assertFalse("Sibling private history" in history)
            for (denied in listOf("sibling", "all-refs", "sibling-ref")) {
                assertFalse(toolReply(cli, instance, denied, "inspect_git", emptyMap()).first)
            }
            assertTrue(toolReply(cli, instance, "scoped", "create_file", emptyMap()).first)
            assertFalse(toolReply(cli, instance, "wrong-root", "create_file", emptyMap()).first)
            assertEquals("Worktree history", workspace.resolve("scout/history.md").readText())
            assertFalse(Files.exists(workspace.resolve("scout/blocked.md")))
        } finally {
            cli.release("checked-worktree")
        }
        completed(run)
    }

    @Test
    fun `Lead uses its published document Limits and Your tools in an isolated Assignment`() {
        assumeTrue(gitNamespacesAvailable(), "Bubblewrap namespaces are unavailable.")
        val cli = restrictedFixture("claude", single = true, agentName = "a-lead")
        val lead = catalogue.agent("lead")
        val published = catalogue.yours.tools(lead)
        catalogue.yours.publishTools(lead, published + listOf("Write(extra/**)", "Write(settings.yaml)"))
        try {
            val run = start("assignment-parity", "Lead document Limits")
            val plan = AssignmentKey(run, "plan")
            cli.session(plan, listOf("wait checked-lead") + cli.result("""{"items":[]}"""))
            cli.ready()
            try {
                eventually { assertContains(cli.prompt(plan), "Lead's shipped document Limits use the run root") }
                val workspace = workspace(run)
                for (folder in listOf("scout", "tickets", "proposal", "walkthrough", "extra")) {
                    val path = "$folder/nested/note.md"
                    val args = mapOf("path" to path, "content" to "Lead document")
                    val created = toolReply(cli, plan, "created", "create_file", args)
                    assertTrue(created.first, created.second)
                    assertEquals("Lead document", workspace.resolve(path).readText())
                    if (folder != "extra") {
                        val edited = toolReply(cli, plan, "edited", "edit_file", args + ("content" to "Revised document"))
                        assertTrue(edited.first, edited.second)
                        assertEquals("Revised document", workspace.resolve(path).readText())
                    }
                }
                val repo = workspace.resolve("repos/sample").createDirectories()
                cloneRepos.git(repo, "init", "-q")
                cloneRepos.git(repo, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "--allow-empty", "-qm", "Lead checkout")
                val inspections = listOf(
                    Triple("read_file", mapOf("path" to "scout/nested/note.md"), "Revised document"),
                    Triple("find_files", mapOf("pattern" to "note.md"), "scout/nested/note.md"),
                    Triple("search_files", mapOf("text" to "Revised document"), "scout/nested/note.md"),
                    Triple("inspect_git", mapOf("repository" to "sample", "args" to listOf("log", "-1")), "Lead checkout"),
                )
                for ((tool, args, expected) in inspections) {
                    val (success, result) = toolReply(cli, plan, tool, tool, args)
                    assertTrue(success, result)
                    assertContains(result, expected)
                }
                assertFalse(toolReply(cli, plan, "denied", "create_file", mapOf("path" to "settings.yaml", "content" to "Denied")).first)
                assertFalse(Files.exists(workspace.resolve("settings.yaml")))
            } finally {
                cli.release("checked-lead")
            }
            completed(run)
        } finally {
            catalogue.yours.publishTools(lead, published)
        }
    }

    private fun gitNamespacesAvailable() = runCatching {
        ProcessBuilder("bwrap", "--unshare-all", "--ro-bind", "/", "/", "--", "/bin/true")
            .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0
    }.getOrDefault(false)

    private fun restrictedAssignment(aiProvider: String) {
        val sourceMap = home.resolve("test-source-map.md").also { it.writeText("# Source map\n") }
        instruct("work", "Use the metric system.\n")
        val cli = restrictedFixture(aiProvider, """source-maps:
  work: $sourceMap
profiles:
  work:
    vault: notes
    source-map: work
    verbosity: brief
""")
        val run = start("assignment-parity", "restricted", profile = "work")
        val plan = AssignmentKey(run, "plan")
        val invalid = cli.result("""{"items":42}""")
        val valid = cli.result("""{"items":["a","b"]}""")
        if (aiProvider == "claude") cli.session(plan, invalid + "read" + valid)
        else {
            cli.session(plan, invalid)
            cli.session(plan, valid, resume = true)
        }
        for ((index, size) in listOf(12, 34).withIndex()) {
            cli.session(AssignmentKey(run, "measure", "measure-${index + 1}"), cli.result("""{"size":$size}"""))
        }
        val report = AssignmentKey(run, "report")
        cli.session(report, cli.result("{}"))
        cli.ready()
        completed(run)
        val handOff = cli.prompt(plan)
        assertContains(handOff, """"batch":"restricted"""")
        assertContains(handOff, "Use the metric system.")
        assertContains(handOff, "brief verbosity")
        assertContains(handOff, "Vault is $vaultPath")
        assertContains(handOff, "Source map is $sourceMap")
        assertContains(handOff, "Answer History is ${home.resolve("answer-history")}")
        val received = JsonMapper.shared().readValue(cli.prompt(report).substringAfterLast("\n\n"), Map::class.java)
        assertEquals(mapOf("first" to 12, "second" to 34), received)
        val transcript = browser.get("/runs/$run/tasks/plan/transcript").body
        assertContains(transcript, "Assignment complete.")
        assertContains(transcript, "Your Result is invalid")
        if (aiProvider == "codex") {
            assertContains(cli.argv(plan), "app-server")
            assertEquals(cli.pidNumber(plan), cli.pidNumber(plan, 2))
        }
    }

    @Test
    fun `restricted Codex failures clean up their processes while another Task completes`() {
        val cli = restrictedFixture("codex")
        val healthy = start("assignment-parity", "healthy")
        val malformed = start("assignment-parity", "malformed")
        val crashed = start("assignment-parity", "crashed")
        val cancelled = start("assignment-parity", "cancelled")
        val good = AssignmentKey(healthy, "plan")
        val bad = AssignmentKey(malformed, "plan")
        val crash = AssignmentKey(crashed, "plan")
        val cancel = AssignmentKey(cancelled, "plan")
        val report = AssignmentKey(healthy, "report")
        cli.session(good, listOf("foreign completion", "wait finish-restricted") + cli.result("""{"items":["a","b"]}"""))
        cli.session(bad, listOf("wait fail-restricted", "bad JSON", "wait never"))
        cli.session(crash, listOf("wait fail-restricted", "exit 7"))
        cli.session(cancel, listOf("wait never"))
        cli.session(AssignmentKey(healthy, "measure", "measure-1"), cli.result("""{"size":45}"""))
        cli.session(AssignmentKey(healthy, "measure", "measure-2"), cli.result("""{"size":67}"""))
        cli.session(report, cli.result("{}"))
        cli.ready()

        val keys = listOf(good, bad, crash, cancel)
        eventually { keys.forEach { assertContains(cli.prompt(it), """"batch":""") } }
        assertEquals(4, keys.map(cli::sessionId).toSet().size)
        val (goodPid, badPid, crashPid, cancelPid) = keys.map(cli::pid)
        assertTrue(goodPid.isAlive && badPid.isAlive && crashPid.isAlive && cancelPid.isAlive)
        browser.get("/runs/$cancelled")
        browser.post("/runs/$cancelled/cancel", emptyMap())
        eventually { assertFalse(cancelPid.isAlive) }
        cli.release("fail-restricted")
        assertContains(browser.get(notification(malformed)).body, "Codex App Server sent a malformed session event.")
        assertContains(browser.get(notification(crashed)).body, "Codex App Server exited with code 7.")
        eventually { assertFalse(badPid.isAlive || crashPid.isAlive) }
        assertTrue(goodPid.isAlive)
        assertFalse(cli.launched(AssignmentKey(malformed, "report")) || cli.launched(AssignmentKey(crashed, "report")))
        cli.release("finish-restricted")
        completed(healthy)
        assertFalse(goodPid.isAlive)
        assertEquals(mapOf("first" to 45, "second" to 67),
            JsonMapper.shared().readValue(cli.prompt(report).substringAfterLast("\n\n"), Map::class.java))
    }

    @Test
    fun `restricted Codex refuses tools and won't retry through exec`() {
        val cli = restrictedFixture("codex")
        val requested = start("assignment-parity", "unexpected tool")
        val plan = AssignmentKey(requested, "plan")
        // The registered child is itself the protocol boundary. A server-side request violates this route.
        cli.session(plan, listOf("request tool", "wait never"))
        cli.ready()
        assertContains(browser.get(notification(requested)).body, "requested a tool or approval in a restricted Assignment")
        eventually { assertFalse(ProcessHandle.of(cli.pidNumber(plan)).map(ProcessHandle::isAlive).orElse(false)) }
        assertContains(cli.argv(plan), "app-server")

        home.resolve("agents/writer.md").writeText("---\ncli: codex\ntools: [Bash]\nsandbox: read-only\n---\nWrite plainly.\n")
        val configured = start("assignment-parity", "configured tool")
        assertContains(browser.get(notification(configured)).body, "Review legacy access on the Agent writer")
        assertFalse(cli.launched(AssignmentKey(configured, "plan")))
    }

    @Test
    fun `Continue rechecks the subscription and refuses to reload an ephemeral Codex thread`() {
        val cli = restrictedFixture("codex")
        val run = start("assignment-parity", "continue")
        val plan = AssignmentKey(run, "plan")
        cli.session(plan, cli.stuck())
        cli.ready()
        val entry = notification(run)
        assertContains(browser.get(entry).body, "Confirm the measurement.")

        val login = home.resolve("codex/account-status.json")
        val saved = login.readText()
        login.deleteExisting()
        browser.post(entry, mapOf("action" to "continue", "instruction" to "Continue the measurement."))
        val retry = notification(run)
        assertContains(browser.get(retry).body, "Codex: Not logged in.")

        login.writeText(saved)
        browser.post(retry, mapOf("action" to "continue", "instruction" to "Continue the measurement."))
        assertContains(browser.get(notification(run)).body, "This restricted Codex session cannot be resumed after its process exits.")
        assertFalse(cli.launched(plan, 2))
    }

    private fun restrictedFixture(aiProvider: String, scope: String = "", single: Boolean = false, agentName: String = "writer"): Fixture {
        val cli = fixture(aiProvider, scope)
        home.resolve("agents/writer.md").writeText("---\ncli: $aiProvider\ntools: []\nsandbox: read-only\n---\nWrite plainly.\n")
        val fixture = javaClass.getResource("/assignment-parity.bpmn")!!.readText()
        val process = if (single) fixture.substringBefore("    <bpmn:serviceTask id=\"measure\"") + """
            <bpmn:endEvent id="end" />
            <bpmn:sequenceFlow id="f1" sourceRef="start" targetRef="plan" />
            <bpmn:sequenceFlow id="f2" sourceRef="plan" targetRef="end" />
          </bpmn:process>
        </bpmn:definitions>
        """ else fixture
        val xml = process.replace("value=\"draft, notes\"", "value=\"\"")
            .replace("name=\"ants.agent\" value=\"writer\"", "name=\"ants.agent\" value=\"$agentName\"")
            .replace(
                """<operaton:property name="ants.skills" value="" />""",
                """<operaton:property name="ants.skills" value="" />
                  <operaton:property name="ants.restricted-assignment" value="true" />
                  <operaton:property name="ants.vault" value="true" />
                  <operaton:property name="ants.answer-history" value="true" />""",
            )
        deploy("assignment-parity", xml)
        return cli
    }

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
        if (aiProvider == "codex") assertContains(failed, "Codex App Server exited with code 64.")
        else {
            assertContains(failed, "claude exited with code 64")
            assertContains(failed, "Unexpected Assignment request: $unexpected/plan/plan/start.1")
        }
        assertFalse(cli.launched(AssignmentKey(unexpected, "measure", "measure-1")))
    }

    private fun deployParity() = deploy("assignment-parity", javaClass.getResource("/assignment-parity.bpmn")!!.readText())

    private fun completed(run: String) = eventually {
        assertContains(browser.get("/runs/$run").body, """id="state">Completed<""")
    }

    private fun fixture(aiProvider: String, scope: String = ""): Fixture {
        val claude = if (aiProvider == "claude") FakeClaude() else null
        val codex = if (aiProvider == "codex") FakeCodex() else null
        agentTask(
            claude, mapOf("draft" to null, "notes" to null), agent = "cli: $aiProvider\n",
            extra = "agent-tasks: 4\n" + (codex?.let { "codex:\n  command: [${it.command}]\n" } ?: "") + scope,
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

    private fun start(key: String, prompt: String = "", profile: String = ""): String {
        browser.get("/processes/$key")
        val path = browser.post("/processes/$key/runs", mapOf("prompt" to prompt, PROFILE to profile)).path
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
        val isClaude get() = aiProvider == "claude"

        fun session(key: AssignmentKey, lines: List<String>, resume: Boolean = false) {
            val folder = dir.resolve("assignments/${key.path}").createDirectories()
            val turn = if (resume) "resume.2" else "start.1"
            folder.resolve("$turn.tmp").writeText(lines.joinToString("\n", postfix = "\n"))
            Files.move(folder.resolve("$turn.tmp"), folder.resolve("$turn.jsonl"))
        }

        fun ready() = dir.resolve("assignments/ready").createFile()

        fun clearReady() = dir.resolve("assignments/ready").deleteExisting()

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

        fun launched(key: AssignmentKey, turn: Int = 1) = Files.exists(launch(key, turn))

        fun toolReply(key: AssignmentKey, label: String) = launch(key, 1).resolve("$label.json").readText()

        fun dynamicTools(key: AssignmentKey) = launch(key, 1).resolve("tools.json").readText()

        fun argv(key: AssignmentKey) = launch(key, 1).resolve("argv").readLines()

        fun modelAndEffort(key: AssignmentKey): Pair<String?, String?> {
            val first = launch(key, 1)
            if (aiProvider == "claude") return flag(first, "--model") to flag(first, "--effort")
            val request = JsonMapper.shared().readTree(first.resolve("request.json").readText())
            return first.resolve("model").readText() to request.path("params").path("effort").asString()
        }

        fun pidNumber(key: AssignmentKey, turn: Int = 1) = launch(key, turn).resolve("pid").readText().toLong()

        fun pid(key: AssignmentKey): ProcessHandle = ProcessHandle.of(pidNumber(key)).orElseThrow()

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
