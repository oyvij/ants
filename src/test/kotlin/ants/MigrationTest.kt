package ants

import org.junit.jupiter.api.Test
import org.operaton.bpm.engine.RepositoryService
import org.operaton.bpm.engine.RuntimeService
import org.springframework.beans.factory.annotation.Autowired
import org.yaml.snakeyaml.Yaml
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The migration of the user's old-shape Processes, Templates, Skills and Agents (ADR 0024), as a start of Ants runs it
 * ([Migration.migrate]), seen where it crosses a boundary: the files in ANTS_HOME, the diagram a Process opens with,
 * and the claude launch of a Run.
 */
class MigrationTest : AntsTest() {
    private val browser by lazy { browser().also { it.login() } }
    private val claude = FakeClaude()

    @Autowired
    lateinit var migration: Migration

    @Autowired
    lateinit var repository: RepositoryService

    @Autowired
    lateinit var runtime: RuntimeService

    @Autowired
    lateinit var catalogue: Catalogue

    private val done = """{"type":"result","subtype":"success","is_error":false,"session_id":"${'$'}SESSION","structured_output":{"outcome":"done","summary":"Drafted.","output":{"text":"Hi"}}}"""
    private val textSchema = """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}"""
    private val agentTask = javaClass.getResource("/agent-task.bpmn")!!.readText()

    /** agent-task.bpmn under [key], its Task naming the Skill [skill] the old way, with [extra] properties. */
    private fun oldShape(key: String, skill: String = "brief", agent: String = "writer", extra: String = "") = agentTask.replace("\"agent-task\"", "\"$key\"")
        .replace("""<operaton:property name="ants.agent" value="writer" />""", """<operaton:property name="ants.agent" value="$agent" />""")
        .replace("""<operaton:property name="ants.skills" value="draft" />""", """<operaton:property name="ants.skill" value="$skill" />$extra""")

    /** Deploys [bpmn] as an older Ants did, without today's Checks. */
    private fun deployedByOlderAnts(key: String, bpmn: String) {
        repository.createDeployment().name("$key.bpmn").addString("$key.bpmn", bpmn).deploy()
    }

    private fun property(name: String, value: String) = """<operaton:property name="$name" value="${value.replace("\"", "&quot;").replace("\n", "&#10;")}" />"""

    /** The Agent `writer` listing only `brief`; `brief` declares inputs, uses `helper`, opts in to the Vault and promises [textSchema]. */
    private fun oldSkills() {
        settings(claude, "agent-tasks: 3\n")
        home.resolve("agents/writer.md").writeText("---\nskills: brief\n---\nWrite plainly.\n")
        val brief = home.resolve("skills/brief").createDirectories()
        brief.resolve("SKILL.md").writeText("---\nname: brief\ndescription: Writes a brief.\nmetadata:\n  ants-inputs: prompt tone audience\n" +
            "  ants-uses: helper\n  varde-vault: true\n  ants-verbosity: true\n---\nWrite the brief.\n")
        brief.resolve("result.schema.json").writeText(textSchema)
        home.resolve("skills/helper").createDirectories().resolve("SKILL.md").writeText("---\nname: helper\ndescription: Helps.\n---\nHelp.\n")
    }

    /** Every file under ANTS_HOME's own folders, by path, with its text. */
    private fun files(): Map<String, String> = listOf("agents", "skills", "templates").map(home::resolve).filter { it.exists() }
        .flatMap { folder -> folder.walk().filter { it.isRegularFile() }.map { it.relativeTo(home).toString() to it.readText() } }.toMap()

    /** A launch as it compares across Runs: its argv and prompt with the Run's workspace, session id and MCP token taken out. */
    private fun comparable(launch: FakeClaude.Launch, run: String): List<String> {
        val workspace = workspace(run).toString()
        val session = launch.flag("--session-id")!!
        return (launch.argv + launch.stdin).map { it.replace(workspace, "WORKSPACE").replace(session, "SESSION").replace(Regex("Bearer [0-9a-f-]+"), "Bearer TOKEN") }
    }

    private fun start(key: String) = browser.get("/processes/$key").let { browser.post("/processes/$key/runs", mapOf("prompt" to "Say hello")).path.removePrefix("/runs/") }

    private fun completed(run: String) = eventually { assertContains(browser.get("/runs/$run").body, """id="state">Completed<""") }

    @Test
    fun `an old Process, Template and Skill are migrated once, and the Process launches as the same Task drawn the new way does`() {
        oldSkills()
        claude.session("draft", done)
        deployedByOlderAnts("old-shape", oldShape("old-shape"))
        val template = home.resolve("templates/old.bpmn").apply { writeText(oldShape("old")) }
        val before = files()

        migration.migrate()

        // The Task now carries what the Skill gave it: an Assignment, since it used another Skill, both Skills, the
        // Skill's schema and Vault opt-in, and an empty input for the one it declared and didn't fill.
        val drawn = agentTask.replace("\"agent-task\"", "\"new-shape\"").replace("""<operaton:property name="ants.skills" value="draft" />""",
            property("ants.skills", "brief, helper") + property("ants.assignment", "Follow the Skill brief.") +
                property("ants.result-schema", textSchema) + property("ants.vault", "true"))
            .replace("""<operaton:inputParameter name="tone">dry</operaton:inputParameter>""",
                """<operaton:inputParameter name="tone">dry</operaton:inputParameter><operaton:inputParameter name="audience"></operaton:inputParameter>""")
        browser.get("/processes")
        val deployed = browser.upload("/processes", "file", "new-shape.bpmn", drawn.toByteArray()).body
        assertFalse("role=\"alert\"" in deployed, deployed)
        val migrated = start("old-shape")
        completed(migrated)
        val reference = start("new-shape")
        completed(reference)
        val (old, new) = claude.launches("draft")
        assertEquals(comparable(new, reference), comparable(old, migrated))
        assertContains(old.stdin, "Follow the Skill brief.")
        assertEquals(setOf("brief", "helper"), old.skills.keys)

        // Each changed file's old version sits beside it; the Skill is plain, and the Agent lists the Skill its Task now names.
        assertEquals(before.getValue("templates/old.bpmn"), home.resolve("templates/old.bpmn.old").readText())
        assertContains(template.readText(), "ants.skills")
        assertFalse("\"ants.skill\"" in template.readText())
        assertEquals(before.getValue("skills/brief/SKILL.md"), home.resolve("skills/brief/SKILL.md.old").readText())
        assertEquals("---\nname: brief\ndescription: Writes a brief.\n---\nWrite the brief.\n", home.resolve("skills/brief/SKILL.md").readText())
        assertFalse(home.resolve("skills/brief/result.schema.json").exists())
        assertEquals(textSchema, home.resolve("skills/brief/result.schema.json.old").readText())
        assertEquals(before.getValue("agents/writer.md"), home.resolve("agents/writer.md.old").readText())
        assertContains(home.resolve("agents/writer.md").readText(), "skills: ${catalogue.skill("brief").id}, ${catalogue.skill("helper").id}\n")

        // A second start changes nothing.
        val after = files()
        val versions = repository.createProcessDefinitionQuery().count()
        migration.migrate()
        assertEquals(after, files())
        assertEquals(versions, repository.createProcessDefinitionQuery().count())
    }

    @Test
    fun `every Agent and Skill without an id gets one, an outside one in ANTS_HOME, and a second start changes nothing`() {
        val outsideAgents = Files.createTempDirectory("outside-agents")
        outsideAgents.resolve("outsider.md").writeText("---\nname: outsider\n---\nLook around.\n")
        val outsideSkills = Files.createTempDirectory("outside-skills")
        outsideSkills.resolve("far").createDirectories().resolve("SKILL.md").writeText("---\nname: far\ndescription: Far away.\n---\nGo.\n")
        settings(claude, "agent-folders: [$outsideAgents]\nskill-folders: [$outsideSkills]\n")
        home.resolve("agents/writer.md").writeText("---\nname: writer\nskills: brief\n---\nWrite plainly.\n")
        home.resolve("agents/plain.md").writeText("Just do it.\n")
        home.resolve("agents/kept.md").writeText("---\nid: a-kept01\nname: kept\n---\nKeep it.\n")
        home.resolve("skills/brief").createDirectories().resolve("SKILL.md").writeText("---\nname: brief\ndescription: Writes a brief.\n---\nWrite the brief.\n")
        val before = files()
        val outside = listOf(outsideAgents, outsideSkills).flatMap { folder -> folder.walk().map { it.toString() to it.readText() } }

        migration.migrate()

        val idLine = Regex("(?m)^id: (a-[a-z0-9]{6})$")
        val writer = withoutPairs(home.resolve("agents/writer.md"))
        assertEquals("---\nid: ${idLine.find(writer)!!.groupValues[1]}\nname: writer\nskills: ${catalogue.skill("brief").id}\n---\nWrite plainly.\n", writer)
        assertEquals(before.getValue("agents/writer.md"), home.resolve("agents/writer.md.old").readText())
        val plain = withoutPairs(home.resolve("agents/plain.md"))
        assertEquals("---\nid: ${idLine.find(plain)!!.groupValues[1]}\n---\nJust do it.\n", plain)
        assertEquals("plain", Agent(home.resolve("agents/plain.md")).name)
        assertEquals(before.getValue("agents/plain.md"), home.resolve("agents/plain.md.old").readText())
        assertEquals(before.getValue("agents/kept.md"), withoutPairs(home.resolve("agents/kept.md")))
        assertEquals(before.getValue("agents/kept.md"), home.resolve("agents/kept.md.old").readText())
        assertTrue(Regex("id: k-[a-z0-9]{6}\n").matches(home.resolve("skills/brief/ants.yaml").readText()))
        assertEquals(before.getValue("skills/brief/SKILL.md"), home.resolve("skills/brief/SKILL.md").readText())

        assertEquals(outside, listOf(outsideAgents, outsideSkills).flatMap { folder -> folder.walk().map { it.toString() to it.readText() } })
        assertEquals(listOf(outsideAgents.resolve("outsider.md").toString()), Yaml().load<Map<String, String>>(home.resolve("agent-ids.yaml").readText()).values.toList())
        assertEquals(listOf(outsideSkills.resolve("far").toString()), Yaml().load<Map<String, String>>(home.resolve("skill-ids.yaml").readText()).values.toList())

        val after = files() + listOf("agent-ids.yaml", "skill-ids.yaml").associateWith { home.resolve(it).readText() }
        migration.migrate()
        assertEquals(after, files() + listOf("agent-ids.yaml", "skill-ids.yaml").associateWith { home.resolve(it).readText() })
    }

    @Test
    fun `the names in the latest Processes and Templates become ids once, each name kept beside its id and the old versions kept`() {
        settings(claude, "agent-tasks: 3\n")
        home.resolve("agents/writer.md").writeText("---\nname: writer\nskills: draft\n---\nWrite plainly.\n")
        home.resolve("skills/draft").createDirectories().resolve("SKILL.md").writeText("---\nname: draft\ndescription: Drafts.\n---\nDraft it.\n")
        val named = agentTask.replace("\"agent-task\"", "\"by-name\"")
        deployedByOlderAnts("by-name", named)
        val template = home.resolve("templates/by-name.bpmn").apply { writeText(named) }

        migration.migrate()

        val agent = catalogue.agent("writer").id!!
        val skill = catalogue.skill("draft").id!!
        val latest = repository.createProcessDefinitionQuery().processDefinitionKey("by-name").latestVersion().singleResult()!!
        val diagram = repository.getProcessModel(latest.id)!!.readAllBytes().decodeToString()
        for (linked in listOf(diagram, template.readText())) {
            assertContains(linked, """name="ants.agent" value="$agent"""")
            assertContains(linked, """name="ants.name.$agent" value="writer"""")
            assertContains(linked, """name="ants.skills" value="$skill"""")
            assertContains(linked, """name="ants.name.$skill" value="draft"""")
        }
        assertEquals(named, home.resolve("templates/by-name.bpmn.old").readText())
        assertEquals(2, repository.createProcessDefinitionQuery().processDefinitionKey("by-name").count())

        val after = files()
        val versions = repository.createProcessDefinitionQuery().count()
        migration.migrate()
        assertEquals(after, files())
        assertEquals(versions, repository.createProcessDefinitionQuery().count())
    }

    @Test
    fun `the names in the user's Agents' skills become ids once, the old file kept, and outside Agents are untouched`() {
        val outsideAgents = Files.createTempDirectory("outside-agents")
        outsideAgents.resolve("outsider.md").writeText("---\nname: outsider\nskills: brief\n---\nLook around.\n")
        settings(claude, "agent-folders: [$outsideAgents]\n")
        home.resolve("skills/brief").createDirectories().resolve("SKILL.md").writeText("---\nname: brief\ndescription: Writes a brief.\n---\nWrite the brief.\n")
        home.resolve("skills/brief/ants.yaml").writeText("id: k-brief01\n")
        home.resolve("agents/writer.md").writeText("---\nid: a-writer1\nname: writer\nskills: brief, k-brief01, tdd, missing\n---\nWrite plainly.\n")
        home.resolve("agents/linked.md").writeText("---\nid: a-linked1\nname: linked\nskills: k-brief01\n---\nLinked.\n")
        home.resolve("agents/all.md").writeText("---\nid: a-every1\nname: all\nskills: '*'\n---\nEverything.\n")
        val before = files()
        val outside = outsideAgents.resolve("outsider.md").readText()

        migration.migrate()

        assertEquals("---\nid: a-writer1\nname: writer\nskills: k-brief01, k-tdd, missing\n---\nWrite plainly.\n", withoutPairs(home.resolve("agents/writer.md")))
        assertEquals(before.getValue("agents/writer.md"), home.resolve("agents/writer.md.old").readText())
        for (unchanged in listOf("agents/linked.md", "agents/all.md")) {
            assertEquals(before.getValue(unchanged), withoutPairs(home.resolve(unchanged)))
            assertEquals(before.getValue(unchanged), home.resolve("$unchanged.old").readText())
        }
        assertEquals(outside, outsideAgents.resolve("outsider.md").readText())
        assertEquals(listOf("outsider.md"), outsideAgents.toFile().list()!!.toList())

        val after = files()
        migration.migrate()
        assertEquals(after, files())
    }

    @Test
    fun `a Skill used by two Tasks with different overrides keeps each Task's own`() {
        oldSkills()
        val verdict = """{"type":"object","properties":{"verdict":{"type":"string"}}}"""
        deployedByOlderAnts("plain", oldShape("plain"))
        deployedByOlderAnts("overridden", oldShape("overridden", extra = property("ants.result-schema", verdict) + property("ants.vault", "false")))

        migration.migrate()

        val plain = browser.get("/processes/plain/diagram.bpmn").body
        assertContains(plain, property("ants.result-schema", textSchema).removeSuffix(" />"))
        assertContains(plain, property("ants.vault", "true").removeSuffix(" />"))
        val overridden = browser.get("/processes/overridden/diagram.bpmn").body
        assertContains(overridden, property("ants.result-schema", verdict).removeSuffix(" />"))
        assertContains(overridden, property("ants.vault", "false").removeSuffix(" />"))
        assertFalse(textSchema.replace("\"", "&quot;") in overridden)
    }

    @Test
    fun `a Task naming a shipped Skill that is now a shipped Task's Assignment gets that Task's Assignment, Skills, schema and toggles`() {
        settings(claude, "agent-tasks: 3\n")
        // A user's Save of Build and ship's scout, and a copy of Grill you answer as a Template.
        deployedByOlderAnts("my-scout", oldShape("my-scout", skill = "scout", agent = "scout").replace("\"draft\"", "\"scout\""))
        home.resolve("templates/my-grill.bpmn").writeText(oldShape("my_grill", skill = "grill", agent = "griller").replace("\"draft\"", "\"grill\""))

        migration.migrate()

        val shipped = home.resolve("shipped/processes/build-and-ship.bpmn").readText()
        fun properties(xml: String, task: String) = Regex("""<(?:bpmn:)?serviceTask id="$task".*?</(?:bpmn:)?serviceTask>""", RegexOption.DOT_MATCHES_ALL).find(xml)!!.value
            .let { Regex("""<operaton:property name="(ants\.(?:assignment|skills|result-schema|vault|answer-history))" value="([^"]*)"""").findAll(it) }
            .associate { it.groupValues[1] to it.groupValues[2] }
        val scout = properties(browser.get("/processes/my-scout/diagram.bpmn").body, "scout")
        assertEquals(properties(shipped, "scout"), scout)
        assertTrue("ants.assignment" in scout)
        assertEquals(properties(shipped, "grill"), properties(home.resolve("templates/my-grill.bpmn").readText(), "grill"))
    }

    @Test
    fun `a Run in flight on an old version of a Process runs its Task as the migrated version has it`() {
        settings(claude, "agent-tasks: 0\n") // held until the migration
        home.resolve("agents/writer.md").writeText("---\nskills: draft\n---\nWrite plainly.\n")
        val draft = home.resolve("skills/draft").createDirectories()
        draft.resolve("SKILL.md").writeText("---\nname: draft\ndescription: Drafts.\n---\nDraft it.\n")
        draft.resolve("result.schema.json").writeText(textSchema)
        claude.session("draft", done)
        deployedByOlderAnts("in-flight", oldShape("in-flight", skill = "draft"))
        val run = runtime.startProcessInstanceByKey("in-flight", mapOf("prompt" to "Say hello")).id

        migration.migrate()
        assertFalse(draft.resolve("result.schema.json").exists()) // only the new version has the schema now
        settings(claude, "agent-tasks: 3\n")

        completed(run)
        val launch = claude.launches("draft").single()
        assertTrue(launch.stdin.contains("\"content\":\"/draft The workspace is"), launch.stdin)
        val schema = JsonMapper.shared().readValue(launch.flag("--json-schema")!!, Map::class.java)
        assertEquals(JsonMapper.shared().readValue(textSchema, Map::class.java), (schema["properties"] as Map<*, *>)["output"])
    }

    /** agent-task.bpmn under [key], its Task on the Agent [agent] with the name [kept] beside it, and the properties [rest] in place of its Skills. */
    private fun onAgent(key: String, agent: String, kept: String, rest: String) = agentTask.replace("\"agent-task\"", "\"$key\"")
        .replace("""<operaton:property name="ants.agent" value="writer" />""", property("ants.agent", agent) + property("ants.name.$agent", kept))
        .replace("""<operaton:property name="ants.skills" value="draft" />""", rest)

    /** The Task's properties in [bpmn], in order. */
    private fun properties(bpmn: String) = Regex("""<operaton:property name="(ants\.[^"]+)" value="([^"]*)"""").findAll(bpmn).map { it.groupValues[1] to it.groupValues[2] }.toList()

    @Test
    fun `a saved Process and Templates naming old shipped Agents move to the new ones with the old Skills and level pinned, the old files kept`() {
        val assignment = property("ants.assignment", "Do it.")
        deployedByOlderAnts("old-architect", onAgent("old-architect", "a-architect", "architect", assignment))
        val pr = home.resolve("templates/old-pr.bpmn").apply { writeText(onAgent("old_pr", "a-pr", "pr", assignment + property("ants.skills", "k-pr") + property("ants.name.k-pr", "pr"))) }
        // The implementer ran on engineer's level, so none is pinned.
        val implementer = home.resolve("templates/old-implementer.bpmn").apply { writeText(onAgent("old_implementer", "a-implementer", "implementer", assignment)) }
        val before = files()

        migration.migrate()

        val versions = repository.createProcessDefinitionQuery().processDefinitionKey("old-architect").orderByProcessDefinitionVersion().asc().list()
        assertEquals(2, versions.size) // the old version kept
        fun deployed(index: Int) = properties(repository.getProcessModel(versions[index].id)!!.readAllBytes().decodeToString())
        assertEquals(listOf("ants.agent" to "a-architect", "ants.name.a-architect" to "architect", "ants.assignment" to "Do it."), deployed(0))
        assertEquals(listOf("ants.agent" to "a-lead", "ants.name.a-lead" to "lead", "ants.assignment" to "Do it.", "ants.skills" to "", "ants.level" to "10"), deployed(1))
        assertEquals(
            listOf("ants.agent" to "a-engineer", "ants.name.a-engineer" to "engineer", "ants.assignment" to "Do it.", "ants.skills" to "k-pr", "ants.name.k-pr" to "pr", "ants.level" to "5"),
            properties(pr.readText()),
        )
        val skills = listOf("implement", "tdd", "code-review", "codebase-design")
        assertEquals(
            listOf("ants.agent" to "a-engineer", "ants.name.a-engineer" to "engineer", "ants.assignment" to "Do it.", "ants.skills" to skills.joinToString(", ") { "k-$it" }) +
                skills.map { "ants.name.k-$it" to it },
            properties(implementer.readText()),
        )
        for (template in listOf("templates/old-pr.bpmn", "templates/old-implementer.bpmn")) assertEquals(before.getValue(template), home.resolve("$template.old").readText())

        // A second start changes nothing.
        val after = files()
        val count = repository.createProcessDefinitionQuery().count()
        migration.migrate()
        assertEquals(after, files())
        assertEquals(count, repository.createProcessDefinitionQuery().count())
    }

    @Test
    fun `a Task from a Run in flight on an old shipped Agent launches on the new one with the Skills and level it had`() {
        settings(claude, "agent-tasks: 0\n") // held until the migration
        claude.session("draft", done)
        val assignment = property("ants.assignment", "Tell the story.")
        deployedByOlderAnts("in-flight-agent", onAgent("in-flight-agent", "a-storyteller", "storyteller", assignment))
        val run = runtime.startProcessInstanceByKey("in-flight-agent", mapOf("prompt" to "Say hello")).id
        migration.migrate()
        // The same Task drawn on lead, with the storyteller's Skill and level.
        browser.get("/processes")
        val drawn = onAgent("on-lead", "a-lead", "lead", assignment + property("ants.skills", "k-walkthrough") + property("ants.name.k-walkthrough", "walkthrough") + property("ants.level", "5"))
        val deployed = browser.upload("/processes", "file", "on-lead.bpmn", drawn.toByteArray()).body
        assertFalse("role=\"alert\"" in deployed, deployed)
        settings(claude, "agent-tasks: 3\n")

        completed(run)
        val reference = start("on-lead")
        completed(reference)
        val (old, new) = claude.launches("draft")
        assertEquals(comparable(new, reference), comparable(old, run))
        assertEquals(setOf("walkthrough"), old.skills.keys)
    }

    @Test
    fun `a copy of a shipped Agent, a user's Agent named like an old one, and the Tasks naming them are left alone`() {
        home.resolve("agents/implementer-copy.md").writeText("---\nid: a-copy01\nname: implementer-copy\nskills: k-tdd\n---\nImplement it.\n")
        home.resolve("agents/scout.md").writeText("---\nid: a-mine01\nname: scout\nskills: k-tdd\n---\nScout it.\n")
        val assignment = property("ants.assignment", "Do it.")
        home.resolve("templates/on-copy.bpmn").writeText(onAgent("on_copy", "a-copy01", "implementer-copy", assignment))
        home.resolve("templates/on-mine.bpmn").writeText(onAgent("on_mine", "a-mine01", "scout", assignment))
        deployedByOlderAnts("on-mine", onAgent("on-mine", "a-mine01", "scout", assignment))
        // The user's own Agent whose id is an old shipped Agent's.
        home.resolve("agents/my-griller.md").writeText("---\nid: a-griller\nname: my-griller\nskills: k-tdd\n---\nGrill it.\n")
        home.resolve("templates/on-my-griller.bpmn").writeText(onAgent("on_my_griller", "a-griller", "my-griller", assignment))
        val before = files()

        migration.migrate()

        for ((path, original) in before) {
            val file = home.resolve(path)
            assertEquals(original, if (path.startsWith("agents/")) withoutPairs(file) else file.readText())
        }
        assertEquals(1, repository.createProcessDefinitionQuery().processDefinitionKey("on-mine").count())
    }

    @Test
    fun `a Process Draft naming an old shipped Agent moves to the new one once, the old Draft kept`() {
        val drafts = Drafts(home)
        drafts.save(DraftKind.PROCESS, DraftPage("drafted-griller", "Drafted griller", onAgent("drafted-griller", "a-griller", "griller", property("ants.assignment", "Grill."))), DraftFrom.NEW)
        val file = home.resolve("drafts/processes/drafted-griller.yaml")
        val before = file.readText()

        migration.migrate()

        val draft = drafts.get(DraftKind.PROCESS, "drafted-griller")!!
        assertEquals("Drafted griller", draft.name)
        assertEquals(
            listOf("ants.agent" to "a-lead", "ants.name.a-lead" to "lead", "ants.assignment" to "Grill.", "ants.skills" to "k-grilling", "ants.name.k-grilling" to "grilling"),
            properties(draft.content),
        )
        assertEquals(before, home.resolve("drafts/processes/drafted-griller.yaml.old").readText())

        val after = file.readText()
        migration.migrate()
        assertEquals(after, file.readText())
    }

    private fun onLevel(key: String, agent: String, level: Int) = onAgent(key, agent, if (agent == "a-writer1") "writer" else "coder",
        property("ants.skills", "k-draft1") + property("ants.name.k-draft1", "draft") + property("ants.level", "$level"))

    private fun levelOf(bpmn: String) = Regex("""name="ants.level" value="(\d+)"""").find(bpmn)?.groupValues?.get(1)?.toInt()

    private fun claudeAndCodexAgents() {
        settings(claude, "agent-tasks: 0\n")
        home.resolve("agents/writer.md").writeText("---\nid: a-writer1\nname: writer\nskills: draft\n---\nWrite plainly.\n")
        home.resolve("agents/coder.md").writeText("---\nid: a-coder01\nname: coder\ncli: codex\nskills: draft\n---\nCode plainly.\n")
        home.resolve("skills/draft").createDirectories().resolve("SKILL.md").writeText("---\nname: draft\ndescription: Drafts.\n---\nDraft it.\n")
        home.resolve("skills/draft/ants.yaml").writeText("id: k-draft1\n")
    }

    private fun withoutPairs(file: Path): String {
        val (meta, body) = frontmatter(file.readText())
        return "---\n" + yaml.dump(meta - "model-pairs") + "---\n" + body
    }

    private fun levelsNotYetRemapped() = home.resolve("migrated/levels").toFile().delete()

    @Test
    fun `the claude levels of the user's Templates are remapped once to the 12-level ladder, codex ones left alone, the old files kept`() {
        claudeAndCodexAgents()
        levelsNotYetRemapped()
        val claudeTemplates = (1..5).associateWith { level -> home.resolve("templates/claude-$level.bpmn").apply { writeText(onLevel("claude_$level", "a-writer1", level)) } }
        val codexTemplates = (1..5).associateWith { level -> home.resolve("templates/codex-$level.bpmn").apply { writeText(onLevel("codex_$level", "a-coder01", level)) } }
        val before = files()

        migration.migrate()

        assertEquals(mapOf(1 to 2, 2 to 5, 3 to 9, 4 to 10, 5 to 12), claudeTemplates.mapValues { levelOf(it.value.readText()) })
        for (template in claudeTemplates.values) assertEquals(before.getValue("templates/${template.fileName}"), home.resolve("templates/${template.fileName}.old").readText())
        for (template in codexTemplates.values) {
            assertEquals(before.getValue("templates/${template.fileName}"), template.readText())
            assertFalse(home.resolve("templates/${template.fileName}.old").exists())
        }

        val after = files()
        migration.migrate()
        assertEquals(after, files())
    }

    @Test
    fun `the claude levels of the user's Processes are remapped once as a new version, which the marker tells from the old one`() {
        claudeAndCodexAgents()
        levelsNotYetRemapped()
        for (level in 1..5) deployedByOlderAnts("claude-$level", onLevel("claude-$level", "a-writer1", level))
        deployedByOlderAnts("codex-3", onLevel("codex-3", "a-coder01", 3))
        fun versions(key: String) = repository.createProcessDefinitionQuery().processDefinitionKey(key).orderByProcessDefinitionVersion().asc().list()
        fun deployedAt(version: org.operaton.bpm.engine.repository.ProcessDefinition) =
            repository.createDeploymentQuery().deploymentId(version.deploymentId).singleResult()!!.deploymentTime.toInstant()
        fun level(version: org.operaton.bpm.engine.repository.ProcessDefinition) = levelOf(repository.getProcessModel(version.id)!!.readAllBytes().decodeToString())

        migration.migrate()

        assertEquals(mapOf(1 to listOf(1, 2), 2 to listOf(2, 5), 3 to listOf(3, 9), 4 to listOf(4, 10), 5 to listOf(5, 12)), (1..5).associateWith { versions("claude-$it").map(::level) })
        assertEquals(listOf(3), versions("codex-3").map(::level))
        val remappedAt = migration.levelsRemappedAt()!!
        for (key in (1..5).map { "claude-$it" }) {
            val (old, new) = versions(key)
            assertTrue(deployedAt(old) < remappedAt, "$key's old version was deployed at ${deployedAt(old)}, not before $remappedAt")
            assertFalse(deployedAt(new) < remappedAt, "$key's new version was deployed at ${deployedAt(new)}, before $remappedAt")
        }

        val count = repository.createProcessDefinitionQuery().count()
        migration.migrate()
        assertEquals(count, repository.createProcessDefinitionQuery().count())
        assertEquals(remappedAt, migration.levelsRemappedAt())
    }

    @Test
    fun `startup saves the original choice and seeds only the missing provider`() {
        val file = home.resolve("agents/migrate-me.md")
        file.writeText("---\nid: a-presrv\ncli: codex\nsandbox: read-only\nmodel: custom-codex\n---\nReport the supplied input.\n")

        migration.migrate()

        val metadata = frontmatter(file.readText()).first
        assertEquals(mapOf(
            "codex" to mapOf("model" to "custom-codex", "effort" to "low"),
            "claude" to mapOf("model" to "sonnet", "effort" to "medium", "seeded" to true),
        ), metadata["model-pairs"])
        assertEquals("codex", metadata["cli"])
        assertEquals(mapOf("sandbox" to "read-only"), metadata["legacy-tool-access"])
        assertEquals("Glob, Grep, Read", metadata["tools"])
        val migrated = file.readText()
        migration.migrate()
        assertEquals(migrated, file.readText())
    }

    @Test
    fun `the current Claude and Codex ladders are converted independently`() {
        val cases = mapOf(
            "claude" to listOf(
                "haiku low", "haiku medium", "haiku high", "sonnet low", "sonnet medium", "sonnet high",
                "sonnet max", "opus low", "opus medium", "opus high", "opus xhigh", "opus max",
            ),
            "codex" to listOf("gpt-5.1-codex-mini low", "gpt-5.2-codex low", "gpt-5.2-codex medium", "gpt-5.2-codex high", "gpt-5.2-codex xhigh"),
        )
        val files = cases.flatMap { (provider, choices) ->
            val numbered = choices.mapIndexed { index, choice -> "level: ${index + 1}\n" to choice }
            val withPin = "level: 3\nmodel: ignored-pinned-model\n" to choices[2]
            val default = "" to choices[if (provider == "claude") 4 else 1]
            val missingEffort = "model-pairs:\n  $provider:\n    model: custom-id\n" to
                "custom-id ${if (provider == "claude") "medium" else "low"}"
            val clamped = "level: 99\n" to choices.last()
            (numbered + listOf(withPin, default, missingEffort, clamped)).mapIndexed { index, (legacy, expected) ->
                val file = home.resolve("agents/$provider-$index.md")
                file.writeText("---\ncli: $provider\n$legacy---\nReport.\n")
                file to expected
            }
        }

        migration.migrate()

        for ((file, expected) in files) assertEquals(expected, Agent(file).launchLevel.label, file.toString())
    }

    @Test
    fun `a restart completes an interrupted old-ladder upgrade without remapping completed Agents`() {
        levelsNotYetRemapped()
        val folder = home.resolve("agents")
        val converted = folder.resolve("converted.md").apply { writeText("---\nid: a-retry1\nlevel: 2\n---\nThink.\n") }
        val pending = folder.resolve("pending.md")
        val pendingTemplate = home.resolve("templates/pending.bpmn")
        val pinned = folder.resolve("pinned-haiku.md").apply {
            writeText("---\nid: a-retry3\nmodel: claude-haiku-4-5-20251001\n---\nReport.\n")
        }
        val outside = Files.createTempDirectory("pre-remap-outside")
        val outsideSource = "---\nlevel: 5\n---\nReport.\n"
        val outsideFile = outside.resolve("outside-writer.md").apply { writeText(outsideSource) }
        Files.setLastModifiedTime(outsideFile, java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-01-01T00:00:00Z")))
        settings(claude, "agent-folders: [$outside]\n")
        migration.migrate()
        assertEquals(Level("claude-haiku-4-5-20251001", null), Agent(pinned).launchLevel)
        assertEquals(Level("opus", "max"), catalogue.agent("outside-writer").launchLevel)
        assertEquals(outsideSource, outsideFile.readText())
        val convertedText = converted.readText()
        assertEquals(Level("sonnet", "medium"), Agent(converted).launchLevel)

        // The old-ladder migration marker exists, but a crash left an Agent pending.
        home.resolve("migrated/levels-in-progress").writeText("")
        pending.writeText("---\nid: a-retry2\nlevel: 5\n---\nThink.\n")
        pendingTemplate.writeText(onLevel("pending", "a-retry2", 5))
        Files.setLastModifiedTime(pendingTemplate, java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-01-01T00:00:00Z")))
        migration.migrate()

        assertEquals(convertedText, converted.readText())
        assertEquals(Level("opus", "max"), Agent(pending).launchLevel)
        assertEquals(12, levelOf(pendingTemplate.readText()))
        assertFalse(home.resolve("migrated/levels-in-progress").exists())
    }

    @Test
    fun `the levels of the user's claude Agents, Agent Drafts and Process Drafts are remapped once, codex ones left alone, the old files kept`() {
        claudeAndCodexAgents()
        levelsNotYetRemapped()
        val claudeAgents = (1..5).associateWith { level -> home.resolve("agents/claude-$level.md").apply { writeText("---\nid: a-claude$level\nname: claude-$level\nlevel: $level\n---\nThink.\n") } }
        val codexAgent = home.resolve("agents/codex-4.md").apply { writeText("---\nid: a-codex04\nname: codex-4\ncli: codex\nlevel: 4\n---\nCode.\n") }
        val drafts = Drafts(home)
        drafts.save(DraftKind.AGENT, DraftPage("drafted-claude", "drafted-claude", "drafted-claude", "---\nname: drafted-claude\nlevel: 3\n---\nThink.\n"), DraftFrom.NEW)
        drafts.save(DraftKind.AGENT, DraftPage("drafted-codex", "drafted-codex", "drafted-codex", "---\nname: drafted-codex\ncli: codex\nlevel: 3\n---\nCode.\n"), DraftFrom.NEW)
        drafts.save(DraftKind.PROCESS, DraftPage("drafted-claude-process", "Drafted claude", onLevel("drafted-claude-process", "a-writer1", 4)), DraftFrom.NEW)
        drafts.save(DraftKind.PROCESS, DraftPage("drafted-codex-process", "Drafted codex", onLevel("drafted-codex-process", "a-coder01", 4)), DraftFrom.NEW)
        fun draftFile(kind: DraftKind, id: String) = drafts.file(kind, id)
        val untouched = listOf(draftFile(DraftKind.PROCESS, "drafted-codex-process")).associateWith { it.readText() }
        val changed = (claudeAgents.values + listOf(codexAgent, draftFile(DraftKind.AGENT, "drafted-codex"), draftFile(DraftKind.AGENT, "drafted-claude"), draftFile(DraftKind.PROCESS, "drafted-claude-process"))).associateWith { it.readText() }

        migration.migrate()

        assertEquals(mapOf(1 to 2, 2 to 5, 3 to 9, 4 to 10, 5 to 12), claudeAgents.mapValues { Agent(it.value).level })
        val expected = listOf(Level("haiku", "medium"), Level("sonnet", "medium"), Level("opus", "medium"), Level("opus", "high"), Level("opus", "max"))
        assertEquals(expected, claudeAgents.values.map { Agent(it).launchLevel })
        assertEquals(Level("gpt-5.2-codex", "high"), Agent(codexAgent).launchLevel)
        assertEquals(9, Agent(Path.of("drafted-claude.md"), drafts.get(DraftKind.AGENT, "drafted-claude")!!.content).level)
        assertEquals(10, levelOf(drafts.get(DraftKind.PROCESS, "drafted-claude-process")!!.content))
        for ((file, text) in changed) assertEquals(text, file.resolveSibling("${file.fileName}.old").readText())
        for ((file, text) in untouched) {
            assertEquals(text, file.readText())
            assertFalse(file.resolveSibling("${file.fileName}.old").exists())
        }

        val after = files() + changed.keys.associate { it.toString() to it.readText() }
        migration.migrate()
        assertEquals(after, files() + changed.keys.associate { it.toString() to it.readText() })
    }

    @Test
    fun `a Task moved off an old shipped Agent ends on the level that Agent ran, not remapped again, and its own old level is remapped`() {
        levelsNotYetRemapped()
        val assignment = property("ants.assignment", "Do it.")
        val pr = home.resolve("templates/old-pr-levels.bpmn").apply { writeText(onAgent("old_pr_levels", "a-pr", "pr", assignment)) }
        val pinned = home.resolve("templates/old-pr-pinned.bpmn").apply { writeText(onAgent("old_pr_pinned", "a-pr", "pr", assignment + property("ants.level", "3"))) }

        migration.migrate()

        assertEquals(5, levelOf(pr.readText()))
        assertEquals(9, levelOf(pinned.readText()))
        assertContains(pinned.readText(), """name="ants.agent" value="a-engineer"""")
    }

    @Test
    fun `a Process the Checks refuse after migration leaves its Agents as they were, and its Runs fail saying what to fix`() {
        oldSkills()
        settings(claude, "agent-tasks: 0\n") // held until the migration
        home.resolve("agents/writer.md").writeText("---\nid: a-writer\nskills: brief\n---\nWrite plainly.\n")
        val agent = home.resolve("agents/writer.md").readText()
        // An old Ants deployed it without today's Checks, which refuse its result schema.
        deployedByOlderAnts("refused", oldShape("refused", extra = property("ants.result-schema", "[1]")))
        val run = runtime.startProcessInstanceByKey("refused", mapOf("prompt" to "Say hello")).id

        migration.migrate()

        assertEquals(agent.replace("skills: brief", "skills: ${catalogue.skill("brief").id}"), withoutPairs(home.resolve("agents/writer.md")))
        assertEquals(agent, home.resolve("agents/writer.md.old").readText())
        settings(claude, "agent-tasks: 3\n")
        eventually { assertContains(browser.get("/runs/$run").body, "[failed] The Process refused was not migrated to Assignments and Skills when Ants started") }
        assertContains(browser.get("/runs/$run").body, "Its result schema is invalid")
    }
}

/** The migration runs as Ants starts. */
class MigrationBootTest {
    @Test
    fun `a start migrates the user's old-shape Template`() {
        val home = AntsTest.tempHome()
        val template = home.resolve("templates").createDirectories().resolve("old.bpmn")
        template.writeText(javaClass.getResource("/agent-task.bpmn")!!.readText().replace("name=\"ants.skills\"", "name=\"ants.skill\""))
        AntsTest.bootAnother(home)
        assertContains(template.readText(), "name=\"ants.skills\" value=\"draft\"")
        assertContains(home.resolve("templates/old.bpmn.old").readText(), "name=\"ants.skill\" value=\"draft\"")
    }
}
