package ants

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.security.crypto.factory.PasswordEncoderFactories
import org.yaml.snakeyaml.Yaml
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SettingsTest : AntsTest() {
    private val browser by lazy { browser().also { it.login() } }
    private val file = home.resolve("settings.yaml")
    private lateinit var before: String

    @BeforeEach
    fun keep() {
        before = file.readText()
    }

    @AfterEach
    fun restore() {
        file.writeText(before)
    }

    private fun yaml(): Map<*, *> = Yaml().load(file.readText())

    /** Presses [action] on the settings page with [form] as every field's value; a field left out is empty. */
    private fun press(action: String, form: Map<String, String>): String {
        browser.get("/settings")
        return browser.post("/settings", form + ("action" to action)).body.replace("&#34;", "\"")
    }

    private fun executable(name: String) = loginBin.resolve(name).apply { writeText("#!/bin/sh\n"); toFile().setExecutable(true) }

    @Test
    fun `Reset Safe empties every Kept value, keeps the Secret labels and Protected Commands, and shows a new Safe key once`() {
        try {
            settings.save { it["secrets"] = mapOf("npm" to listOf("NPM_TOKEN")); it["protected-commands"] = mapOf("yarn" to listOf("npm")) }
            secretStore.saveSettingsValues(mapOf("npm" to "tok-9f3a"))
            secretStore.saveScriptValues("s-post01", mapOf("SLACK_TOKEN" to "xoxb-s3cret"))
            assertContains(browser.get("/settings").body, """<button name="action" value="reset-safe"""")

            browser.post("/settings", listOf("action" to "reset-safe"))

            assertEquals(emptyMap(), secretStore.settingsValues())
            assertEquals(emptyMap(), secretStore.scriptValues("s-post01"))
            assertEquals(mapOf("npm" to listOf("NPM_TOKEN")), yaml()["secrets"])
            assertEquals(mapOf("yarn" to listOf("npm")), yaml()["protected-commands"])
            val key = assertNotNull(secretStore.newKey())
            assertContains(browser.get("/settings").body, "<code>$key</code>")
            assertTrue(SecretStore(secretStore.file.parent).also { it.unlock("admin") }.settingsValues().isEmpty())
        } finally {
            secretStore.keySaved()
        }
    }

    @Test
    fun `logging in unlocks the Safe after a restart, and a password from the environment unlocks it at boot`() {
        val home = tempHome()
        home.createDirectories().resolve("settings.yaml").writeText("password: '${PasswordEncoderFactories.createDelegatingPasswordEncoder().encode("s3cret-pw")}'\n")
        fun url(ants: Any) = "http://127.0.0.1:${(ants as WebServerApplicationContext).webServer!!.port}"
        fun store(ants: ConfigurableApplicationContext) = ants.getBean(SecretStore::class.java)
        startAnother(home).use { ants ->
            Browser(url(ants)).login("s3cret-pw") // wraps the Safe key Ants made with no password it knew
            store(ants).saveSettingsValues(mapOf("npm" to "tok-9f3a"))
        }
        startAnother(home).use { ants ->
            assertTrue(store(ants).locked)
            Browser(url(ants)).login("wrong")
            assertTrue(store(ants).locked)
            Browser(url(ants)).login("s3cret-pw")
            assertEquals(mapOf("npm" to "tok-9f3a"), store(ants).settingsValues())
        }
        startAnother(home, "--ants.password=s3cret-pw").use { ants ->
            assertEquals(mapOf("npm" to "tok-9f3a"), store(ants).settingsValues())
        }
    }

    @Test
    fun `Keep open warns before it is turned on, keeps the Safe unlocked across restarts, and off deletes the key file`() {
        val warning = "guards against disk leaks only"
        val home = tempHome()
        fun url(ants: Any) = "http://127.0.0.1:${(ants as WebServerApplicationContext).webServer!!.port}"
        fun store(ants: ConfigurableApplicationContext) = ants.getBean(SecretStore::class.java)
        home.createDirectories().resolve("settings.yaml").writeText("password: '${PasswordEncoderFactories.createDelegatingPasswordEncoder().encode("s3cret-pw")}'\n")
        startAnother(home).use { ants ->
            val browser = Browser(url(ants)).also { it.login("s3cret-pw") }
            store(ants).saveSettingsValues(mapOf("npm" to "tok-9f3a"))
            assertContains(browser.get("/settings").body, warning) // before turning it on, beside Turn on
            assertEquals(200, browser.post("/settings/keep-open", mapOf("on" to "true")).status)
            assertContains(browser.get("/settings").body, warning)
        }
        startAnother(home).use { ants ->
            assertEquals(mapOf("npm" to "tok-9f3a"), store(ants).settingsValues()) // no login
            val browser = Browser(url(ants)).also { it.login("s3cret-pw") }
            assertContains(browser.get("/settings").body, warning)
            assertEquals(200, browser.post("/settings/keep-open", mapOf("on" to "false")).status)
            assertFalse(store(ants).keyFile.exists())
        }
        startAnother(home).use { ants -> assertTrue(store(ants).locked) }
        startAnother(home, "--ants.password=s3cret-pw").use { ants ->
            assertContains(Browser(url(ants)).also { it.login("s3cret-pw") }.get("/settings").body, warning)
        }
    }

    @Test
    fun `Keep open is offered only while the Safe is unlocked, and turning it on while locked is refused`() {
        browser.get("/settings") // logs in first, which unlocks the Safe
        secretStore.lock()
        try {
            assertFalse("""form="keep-open" name="on" value="true"""" in browser.get("/settings").body)
            val response = browser.post("/settings/keep-open", mapOf("on" to "true"))
            assertEquals(200, response.status)
            assertContains(response.body, toastMarkup(Toast.Kind.ERROR, "Keep open is off", "Unlock the Safe first, then turn Keep open on."))
            assertFalse(secretStore.keepOpen)
        } finally {
            secretStore.unlock("admin")
        }
        assertContains(browser.get("/settings").body, """form="keep-open" name="on" value="true"""")
    }

    @Test
    fun `a password changed on the page keeps the Safe, and one reset outside Ants asks for the Safe key once`() {
        val home = tempHome()
        val encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder()
        home.createDirectories().resolve("settings.yaml").writeText("password: '${encoder.encode("first-pw")}'\n")
        fun url(ants: Any) = "http://127.0.0.1:${(ants as WebServerApplicationContext).webServer!!.port}"
        fun store(ants: ConfigurableApplicationContext) = ants.getBean(SecretStore::class.java)
        val key = startAnother(home).use { ants ->
            Browser(url(ants)).apply { login("first-pw"); get("/settings"); post("/settings", mapOf("action" to "save", "password" to "page-pw")) }
            store(ants).saveSettingsValues(mapOf("npm" to "tok-9f3a"))
            store(ants).newKey()!!
        }
        startAnother(home).use { ants ->
            Browser(url(ants)).login("page-pw")
            assertEquals(mapOf("npm" to "tok-9f3a"), store(ants).settingsValues())
        }

        home.resolve("settings.yaml").writeText("password: '${encoder.encode("reset-pw")}'\n") // as `ants password` does
        startAnother(home).use { ants ->
            val browser = Browser(url(ants)).apply { login("reset-pw") }
            assertTrue(store(ants).locked)
            browser.get("/settings")
            browser.post("/settings/safe/unlock", mapOf("key" to key))
            assertEquals(mapOf("npm" to "tok-9f3a"), store(ants).settingsValues())
        }
        startAnother(home).use { ants ->
            Browser(url(ants)).login("reset-pw")
            assertEquals(mapOf("npm" to "tok-9f3a"), store(ants).settingsValues())
        }
        startAnother(home, "--ants.password=env-pw").use { ants ->
            assertTrue(store(ants).locked)
            assertTrue(store(ants).unlockWithKey(key))
        }
        startAnother(home, "--ants.password=env-pw").use { ants ->
            assertEquals(mapOf("npm" to "tok-9f3a"), store(ants).settingsValues())
        }
    }

    @Test
    fun `saving the page writes settings yaml, and a hand edit shows on the page`() {
        press("save", mapOf("agent-tasks" to "5", "subagent-depth" to "2", "retries" to "4", "claude.command" to "nono run -- claude", "claude.env" to "PATH HOME", "agent-folders" to "/tmp/a\n/tmp/b"))
        assertEquals(5, yaml()["agent-tasks"])
        assertEquals(2, yaml()["subagent-depth"])
        assertEquals(4, yaml()["retries"])
        assertEquals(mapOf("command" to listOf("nono", "run", "--", "claude"), "env" to listOf("PATH", "HOME")), yaml()["claude"])
        assertEquals(listOf("/tmp/a", "/tmp/b"), yaml()["agent-folders"])

        file.writeText("agent-tasks: 7\nsubagent-depth: 3\nretries: 1\nclaude:\n  command: [env, claude]\nskill-folders: [/tmp/skills]\n")
        val page = browser.get("/settings").body
        assertContains(page, """name="agent-tasks" value="7"""")
        assertContains(page, """name="subagent-depth" value="3"""")
        assertContains(page, """name="retries" value="1"""")
        assertContains(page, """name="claude.command" value="env claude"""")
        assertContains(page, """name="skill-folders" value="/tmp/skills"""")
    }

    @Test
    fun `Agent and Skill folders are rows after Ants' own, each row one folder`() {
        browser.get("/settings")
        browser.post("/settings", listOf("action" to "save", "agent-folders" to "/tmp/a", "agent-folders" to "", "agent-folders" to "/tmp/b"))
        assertEquals(listOf("/tmp/a", "/tmp/b"), yaml()["agent-folders"])
        val page = browser.get("/settings").body
        assertContains(page, """value="${home.resolve("agents")}" disabled""")
        assertContains(page, """value="${home.resolve("skills")}" disabled""")
        assertContains(page, """name="agent-folders" value="/tmp/b"""")
    }

    @Test
    fun `the Server card shows the address Ants listens on, beside the password`() {
        val page = browser.get("/settings").body
        assertContains(page, """value="127.0.0.1:$port" readonly""")
        assertContains(page, """name="password"""")
    }

    @Test
    fun `Detect finds the CLIs through the login shell`() {
        val claude = executable("claude")
        val gh = executable("gh")
        val page = press("detect", emptyMap())
        assertContains(page, """name="claude.path" value="$claude"""")
        assertContains(page, """name="gh.path" value="$gh"""")
        press("save", mapOf("claude.path" to "$claude"))
        assertEquals(mapOf("path" to "$claude"), yaml()["claude"])
    }

    @Test
    fun `a first start detects the CLIs into the new settings yaml`() {
        val codex = executable("codex")
        val other = tempHome()
        bootAnother(other)
        assertEquals(mapOf("path" to "$codex"), Yaml().load<Map<*, *>>(other.resolve("settings.yaml").readText())["codex"])
    }

    @Test
    fun `the command prefix and env allow-list saved on the page reach the launched CLI`() {
        val claude = FakeClaude()
        val extra = Files.createTempDirectory("extra")
        // The Agent and Skill come from extra folders; drop any same-named ones another test left in Ants' own.
        home.resolve("agents/writer.md").toFile().delete()
        home.resolve("skills/draft").toFile().deleteRecursively()
        extra.resolve("agents").createDirectories().resolve("writer.md").writeText("---\nskills: draft\n---\nWrite plainly.\n")
        extra.resolve("skills/draft").createDirectories().resolve("SKILL.md").writeText("---\nname: draft\ndescription: Drafts.\n---\nDraft.\n")
        claude.session("draft", """{"type":"result","subtype":"success","structured_output":{"outcome":"done","summary":"Drafted.","output":{}}}""")
        press("save", mapOf(
            "claude.command" to "/usr/bin/env ANTS_PREFIX=on ${claude.command}",
            "claude.env" to "PATH",
            "agent-folders" to "$extra/agents",
            "skill-folders" to "$extra/skills",
            "vaults[0].name" to "notes", "vaults[0].path" to "$extra",
        ))
        browser.import("agent-task.bpmn")
        val run = browser.post("/processes/agent-task/runs", mapOf("prompt" to "Say hello")).path
        eventually { assertContains(browser.get(run).body, """id="state">Completed<""") }
        val launch = claude.launches("draft").single()
        assertEquals("on", launch.env["ANTS_PREFIX"])
        assertEquals(null, launch.env["HOME"]) // outside the allow-list
    }

    @Test
    fun `the page has no trace of Varde`() {
        assertFalse(Regex("(?i)varde").containsMatchIn(browser.get("/settings").body))
    }

    @Test
    fun `a start drops an old Varde config from settings yaml and keeps the rest`() {
        val other = tempHome().createDirectories()
        other.resolve("settings.yaml").writeText("varde-config: ~/.varde/config.toml\nagent-tasks: 2\n")
        bootAnother(other)
        val text = other.resolve("settings.yaml").readText()
        assertFalse("varde" in text)
        assertEquals(2, Yaml().load<Map<*, *>>(text)["agent-tasks"])
    }

    @Test
    fun `named Vaults and Source maps can be added, and one of each made the default`() {
        press("save", mapOf(
            "vaults[0].name" to "Work", "vaults[0].path" to "~/vault",
            "vaults[1].name" to "Side", "vaults[1].path" to "/tmp/side",
            "default-vault" to "1",
            "source-maps[0].name" to "Stacc", "source-maps[0].path" to "/tmp/source-map.md",
            "default-source-map" to "0",
        ))
        assertEquals(mapOf("Work" to "~/vault", "Side" to "/tmp/side"), yaml()["vaults"])
        assertEquals("Side", yaml()["default-vault"])
        assertEquals(mapOf("Stacc" to "/tmp/source-map.md"), yaml()["source-maps"])
        assertEquals("Stacc", yaml()["default-source-map"])
        val page = browser.get("/settings").body
        assertContains(page, """name="default-vault" value="1" checked""")
        assertContains(page, """name="vaults[2].name" value=""""") // an empty row adds the next one
    }

    @Test
    fun `Profiles pair a Vault with a Source map by name, one the default, and are renamed and removed on the page`() {
        val lists = mapOf(
            "vaults[0].name" to "work", "vaults[0].path" to "/tmp/work", "vaults[1].name" to "private", "vaults[1].path" to "/tmp/private",
            "source-maps[0].name" to "work", "source-maps[0].path" to "/tmp/work.md", "source-maps[1].name" to "private", "source-maps[1].path" to "/tmp/private.md",
        )
        press("save", lists + mapOf(
            "profiles[0].name" to "work", "profiles[0].vault" to "work", "profiles[0].source-map" to "work",
            "profiles[1].name" to "private", "profiles[1].vault" to "private", "profiles[1].source-map" to "private",
            "default-profile" to "1",
        ))
        assertEquals(mapOf("work" to mapOf("vault" to "work", "source-map" to "work"), "private" to mapOf("vault" to "private", "source-map" to "private")), yaml()["profiles"])
        assertEquals("private", yaml()["default-profile"])
        val page = browser.get("/settings").body
        assertContains(page, """name="profiles[1].name" value="private"""")
        assertContains(page, """name="default-profile" value="1" checked""")
        assertContains(page, """name="profiles[2].name" value=""""") // an empty row adds the next one

        // Renamed, and the other removed by emptying its row.
        press("save", lists + mapOf("profiles[0].name" to "", "profiles[1].name" to "home", "profiles[1].vault" to "private", "profiles[1].source-map" to "private", "default-profile" to "1"))
        assertEquals(mapOf("home" to mapOf("vault" to "private", "source-map" to "private")), yaml()["profiles"])
        assertEquals("home", yaml()["default-profile"])

        val refused = press("save", lists + mapOf("profiles[0].name" to "odd", "profiles[0].vault" to "nowhere", "profiles[0].source-map" to "work"))
        assertContains(refused, "The Profile odd needs a Vault and a Source map from the lists above.")
        assertEquals(mapOf("home" to mapOf("vault" to "private", "source-map" to "private")), yaml()["profiles"])
    }

    @Test
    fun `a Profile's Verbosity is set in its instructions, kept by Save, and normal when missing or unknown`() {
        val lists = mapOf("vaults[0].name" to "work", "vaults[0].path" to "/tmp/work", "source-maps[0].name" to "work", "source-maps[0].path" to "/tmp/work.md")
        press("save", lists + mapOf("profiles[0].name" to "work", "profiles[0].vault" to "work", "profiles[0].source-map" to "work"))
        fun work() = (yaml()["profiles"] as Map<*, *>)["work"]
        fun checked() = Regex("""<input type="radio" name="verbosity" value="(\w+)" checked>""").find(browser.get("/settings").body)!!.groupValues[1]
        assertEquals("normal", checked())

        browser.post("/settings/instructions", mapOf("name" to "work", "text" to "", "verbosity" to "brief"))
        assertEquals(mapOf("vault" to "work", "source-map" to "work", "verbosity" to "brief"), work())
        assertEquals("brief", checked())
        assertContains(browser.get("/settings").body, """<input type="hidden" name="profiles[0].verbosity" value="brief">""")

        press("save", lists + mapOf("profiles[0].name" to "work", "profiles[0].vault" to "work", "profiles[0].source-map" to "work", "profiles[0].verbosity" to "brief"))
        assertEquals("brief", (work() as Map<*, *>)["verbosity"])

        browser.post("/settings/instructions", mapOf("name" to "work", "text" to "", "verbosity" to "normal"))
        assertEquals(mapOf("vault" to "work", "source-map" to "work"), work())

        settings(null, "source-maps:\n  work: /tmp/work.md\nprofiles:\n  work: {vault: notes, source-map: work, verbosity: loud}\n")
        assertEquals("normal", checked())
    }

    @Test
    fun `a saved Source map is edited in its editor, which shows an example while it's empty`() {
        val map = Files.createTempDirectory("source-map").resolve("work.md")
        press("save", mapOf("source-maps[0].name" to "work", "source-maps[0].path" to "$map"))
        val page = browser.get("/settings").body
        assertContains(page, """<button type="button" data-edit="source-map-0">Edit</button>""")
        assertContains(page, """placeholder="e.g. - ants: ~/code/ants (git@github.com:oyvij/ants.git)""")
        assertEquals(1, Regex("data-edit=").findAll(page).count()) // the empty row, unsaved, has no editor

        browser.post("/settings/source-map", mapOf("name" to "work", "text" to "# Work\r\n- api: ~/code/api (git@github.com:acme/api.git)\r\n"))
        assertEquals("# Work\n- api: ~/code/api (git@github.com:acme/api.git)\n", map.readText())
        assertContains(browser.get("/settings").body, "- api: ~/code/api (git@github.com:acme/api.git)\n</textarea>")
        assertEquals(404, browser.post("/settings/source-map", mapOf("name" to "nowhere", "text" to "x")).status)
    }

    @Test
    fun `a saved Profile's instructions are edited in their editor, saved to its AGENTS md beside settings yaml`() {
        val lists = mapOf("vaults[0].name" to "work", "vaults[0].path" to "/tmp/work", "source-maps[0].name" to "work", "source-maps[0].path" to "/tmp/work.md")
        press("save", lists + mapOf(
            "profiles[0].name" to "job", "profiles[0].vault" to "work", "profiles[0].source-map" to "work",
            "profiles[1].name" to "hobby", "profiles[1].vault" to "work", "profiles[1].source-map" to "work",
        ))
        assertFalse(home.resolve("profiles").exists())
        var page = browser.get("/settings").body
        assertContains(page, """<button type="button" data-edit="instructions-0">Add instructions</button>""")
        assertContains(page, """<button type="button" data-edit="instructions-1">Add instructions</button>""")
        assertEquals(2, Regex("data-edit=\"instructions-").findAll(page).count())
        assertContains(page, """<label for="instructions-text-0">Optional instructions</label><span class="pill p-quiet" title="Profile">""")
        assertContains(page, "<div class=\"help\">Every Agent in this Profile's Runs gets this as its <code>AGENTS.md</code>. Plain markdown only")
        assertContains(page, """placeholder="e.g. # Commits""")

        val settings = file.readText()
        browser.post("/settings/instructions", mapOf("name" to "job", "text" to "# Commits\r\nUse conventional commits.\r\n"))
        assertEquals("# Commits\nUse conventional commits.\n", home.resolve("profiles/job/AGENTS.md").readText())
        assertEquals(settings, file.readText())
        assertFalse(home.resolve("profiles/hobby").exists())
        page = browser.get("/settings").body
        assertContains(page, """<button type="button" data-edit="instructions-0">Instructions</button>""")
        assertContains(page, "Use conventional commits.\n</textarea>")

        browser.post("/settings/instructions", mapOf("name" to "job", "text" to "  \r\n"))
        assertContains(browser.get("/settings").body, """<button type="button" data-edit="instructions-0">Add instructions</button>""")
        assertEquals(404, browser.post("/settings/instructions", mapOf("name" to "nobody", "text" to "x")).status)
        assertFalse(home.resolve("profiles/nobody").exists())
    }

    @Test
    fun `renaming a Profile moves its instructions, and one without instructions gets no folder`() {
        val lists = mapOf("vaults[0].name" to "work", "vaults[0].path" to "/tmp/work", "source-maps[0].name" to "work", "source-maps[0].path" to "/tmp/work.md")
        press("save", lists + mapOf(
            "profiles[0].name" to "job", "profiles[0].vault" to "work", "profiles[0].source-map" to "work",
            "profiles[1].name" to "hobby", "profiles[1].vault" to "work", "profiles[1].source-map" to "work",
        ))
        assertContains(browser.get("/settings").body, """<input type="hidden" name="profiles[0].was" value="job">""")
        browser.post("/settings/instructions", mapOf("name" to "job", "text" to "Use conventional commits.\n"))

        press("save", lists + mapOf(
            "profiles[0].name" to "work", "profiles[0].was" to "job", "profiles[0].vault" to "work", "profiles[0].source-map" to "work",
            "profiles[1].name" to "fun", "profiles[1].was" to "hobby", "profiles[1].vault" to "work", "profiles[1].source-map" to "work",
        ))
        assertEquals("Use conventional commits.\n", home.resolve("profiles/work/AGENTS.md").readText())
        assertFalse(home.resolve("profiles/job").exists())
        assertFalse(home.resolve("profiles/hobby").exists())
        assertFalse(home.resolve("profiles/fun").exists())
        val page = browser.get("/settings").body
        assertContains(page, """<button type="button" data-edit="instructions-0">Instructions</button>""")
        assertContains(page, """<input type="hidden" name="name" value="work">""")
        assertContains(page, "Use conventional commits.\n</textarea>")

        browser.post("/settings/instructions", mapOf("name" to "fun", "text" to "Have fun.\n"))
        press("save", lists + mapOf(
            "profiles[0].name" to "fun", "profiles[0].was" to "work", "profiles[0].vault" to "work", "profiles[0].source-map" to "work",
            "profiles[1].name" to "work", "profiles[1].was" to "fun", "profiles[1].vault" to "work", "profiles[1].source-map" to "work",
        ))
        assertEquals("Use conventional commits.\n", home.resolve("profiles/fun/AGENTS.md").readText())
        assertEquals("Have fun.\n", home.resolve("profiles/work/AGENTS.md").readText())
    }

    @Test
    fun `removing a Profile with instructions asks first, then deletes them, and one without instructions is removed with no question`() {
        val lists = mapOf("vaults[0].name" to "work", "vaults[0].path" to "/tmp/work", "source-maps[0].name" to "work", "source-maps[0].path" to "/tmp/work.md")
        val both = lists + mapOf(
            "profiles[0].name" to "job", "profiles[0].was" to "job", "profiles[0].vault" to "work", "profiles[0].source-map" to "work",
            "profiles[1].name" to "hobby", "profiles[1].was" to "hobby", "profiles[1].vault" to "work", "profiles[1].source-map" to "work",
        )
        press("save", both)
        browser.post("/settings/instructions", mapOf("name" to "job", "text" to "Use conventional commits.\n"))
        val profiles = yaml()["profiles"]

        val withoutJob = lists + mapOf("profiles[0].name" to "", "profiles[0].was" to "job", "profiles[1].name" to "hobby", "profiles[1].was" to "hobby", "profiles[1].vault" to "work", "profiles[1].source-map" to "work")
        val asked = press("save", withoutJob)
        assertContains(asked, "Delete the Profile job and its instructions?")
        assertContains(asked, """<input type="hidden" name="confirm" value="on">""")
        assertEquals(profiles, yaml()["profiles"])
        assertTrue(home.resolve("profiles/job/AGENTS.md").exists())

        press("save", withoutJob + ("confirm" to "on"))
        assertEquals(mapOf("hobby" to mapOf("vault" to "work", "source-map" to "work")), yaml()["profiles"])
        assertFalse(home.resolve("profiles/job").exists())

        browser.post("/settings/instructions", mapOf("name" to "hobby", "text" to "Have fun.\n"))
        press("save", both)
        browser.post("/settings/instructions", mapOf("name" to "job", "text" to "Use conventional commits.\n"))
        val renamedOntoJob = lists + mapOf("profiles[0].name" to "", "profiles[0].was" to "job", "profiles[1].name" to "job", "profiles[1].was" to "hobby", "profiles[1].vault" to "work", "profiles[1].source-map" to "work")
        assertContains(press("save", renamedOntoJob), "Delete the Profile job and its instructions?")
        press("save", renamedOntoJob + ("confirm" to "on"))
        assertEquals("Have fun.\n", home.resolve("profiles/job/AGENTS.md").readText())
        assertFalse(home.resolve("profiles/hobby").exists())

        browser.post("/settings/instructions", mapOf("name" to "job", "text" to ""))
        val removed = press("save", lists)
        assertFalse("Delete the Profile" in removed)
        assertEquals(null, yaml()["profiles"])
    }

    @Test
    fun `a Profile name that can't be a folder name is refused`() {
        val lists = mapOf("vaults[0].name" to "work", "vaults[0].path" to "/tmp/work", "source-maps[0].name" to "work", "source-maps[0].path" to "/tmp/work.md")
        for (name in listOf("work/job", ".", "..")) {
            val refused = press("save", lists + mapOf("profiles[0].name" to name, "profiles[0].vault" to "work", "profiles[0].source-map" to "work"))
            assertContains(refused, "A Profile's name is a folder name, so it can't hold a / or be . or ..")
            assertEquals(before, file.readText())
        }
    }

    @Test
    fun `each Vault a Profile pairs runs Set up Vault with that Profile, and with no Profiles only the default Vault does`() {
        val lists = mapOf(
            "vaults[0].name" to "work", "vaults[0].path" to "/tmp/work", "vaults[1].name" to "spare", "vaults[1].path" to "/tmp/spare",
            "source-maps[0].name" to "work", "source-maps[0].path" to "/tmp/work.md",
        )
        press("save", lists + mapOf("profiles[0].name" to "job", "profiles[0].vault" to "work", "profiles[0].source-map" to "work"))
        var page = browser.get("/settings").body
        assertContains(page, """<button formaction="/processes/set_up_vault/runs" name="ants.profile" value="job"""")
        assertEquals(1, Regex("""name="ants.profile"""").findAll(page).count()) // spare is in no Profile

        press("save", lists)
        page = browser.get("/settings").body
        assertContains(page, """<button formaction="/processes/set_up_vault/runs" name="ants.profile" value=""""")
        assertEquals(1, Regex("""name="ants.profile"""").findAll(page).count())
    }

    @Test
    fun `Secrets keep their values in the Safe, never on the page or in settings yaml, and Protected Commands link them by label`() {
        try {
            fun save(vararg form: Pair<String, String>): String {
                browser.get("/settings")
                return browser.post("/settings", form.toList() + ("action" to "save")).body.replace("&#34;", "\"")
            }
            save(
                "secrets[0].label" to "npm", "secrets[0].value" to "tok-9f3a", "secrets[0].names" to "YARN_NPM_AUTH_TOKEN, NPM_TOKEN", "secrets[0].was" to "",
                "secrets[1].label" to "maven", "secrets[1].value" to "tok-77mv", "secrets[1].names" to "MAVEN_TOKEN", "secrets[1].was" to "",
                "protected-commands[0].prefix" to "yarn", "protected-commands[0].secrets" to "npm",
                "protected-commands[1].prefix" to "mvn deploy", "protected-commands[1].secrets" to "npm", "protected-commands[1].secrets" to "maven",
            )
            assertEquals(mapOf("npm" to listOf("YARN_NPM_AUTH_TOKEN", "NPM_TOKEN"), "maven" to listOf("MAVEN_TOKEN")), yaml()["secrets"])
            assertEquals(mapOf("yarn" to listOf("npm"), "mvn deploy" to listOf("npm", "maven")), yaml()["protected-commands"])
            assertFalse("tok-" in file.readText())
            assertFalse("tok-" in secretStore.file.readText())
            assertEquals(mapOf("npm" to "tok-9f3a", "maven" to "tok-77mv"), secretStore.settingsValues())
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(secretStore.file)))
            val page = browser.get("/settings").body.replace("&#34;", "\"")
            assertFalse("tok-" in page)
            assertContains(page, """name="secrets[0].label" value="npm"""")
            assertContains(page, """name="secrets[0].names" value="YARN_NPM_AUTH_TOKEN, NPM_TOKEN"""")
            assertContains(page, """name="secrets[0].value" placeholder="••••"""")
            assertContains(page, "A Protected Command is a command that needs Secrets. Agents run it only through Ants, never through Bash,")
            assertContains(page, """name="protected-commands[1].prefix" value="mvn deploy"""")
            assertContains(page, """<option selected>maven</option>""")

            // Renamed with the value left blank, it keeps its value; the one removed loses its value.
            save(
                "secrets[0].label" to "registry", "secrets[0].value" to "", "secrets[0].names" to "NPM_TOKEN", "secrets[0].was" to "npm",
                "secrets[1].label" to "", "secrets[1].value" to "", "secrets[1].names" to "", "secrets[1].was" to "maven",
                "protected-commands[0].prefix" to "yarn", "protected-commands[0].secrets" to "registry",
            )
            assertEquals(mapOf("registry" to "tok-9f3a"), secretStore.settingsValues())
            assertEquals(mapOf("yarn" to listOf("registry")), yaml()["protected-commands"])

            val refused = listOf(
                save("secrets[0].label" to "registry", "secrets[0].names" to "npm-token", "secrets[0].was" to "registry") to
                    "A variable name is capitals, digits and underscores, such as NPM_TOKEN: the variable the command reads the Secret from.",
                save("secrets[0].label" to "new", "secrets[0].names" to "NEW_TOKEN", "secrets[0].was" to "") to "Every Secret needs a label, a value and a variable name.",
                save("protected-commands[0].prefix" to "yarn", "protected-commands[0].secrets" to "gone") to "The Protected Command yarn needs Secrets from the list above.",
            )
            for ((page, alert) in refused) assertContains(page, alert)
            assertEquals(mapOf("registry" to "tok-9f3a"), secretStore.settingsValues())
        } finally {
            secretStore.saveSettingsValues(emptyMap())
        }
    }

    @Test
    fun `a Lookup keeps its pointer in settings yaml and on the page, and a Secret Provider runs with Kept Secrets only`() {
        try {
            fun save(vararg form: Pair<String, String>): String {
                browser.get("/settings")
                return browser.post("/settings", form.toList() + ("action" to "save")).body.replace("&#34;", "\"")
            }
            val secrets = arrayOf(
                "secrets[0].label" to "op", "secrets[0].kind" to "kept", "secrets[0].value" to "tok-op", "secrets[0].names" to "OP_SERVICE_ACCOUNT_TOKEN", "secrets[0].was" to "",
                "secrets[1].label" to "npm", "secrets[1].kind" to "lookup", "secrets[1].value" to "", "secrets[1].lookup" to "op://Dev/npm/token",
                "secrets[1].names" to "NPM_TOKEN", "secrets[1].was" to "",
            )
            save(*secrets, "secret-providers[0].scheme" to "op", "secret-providers[0].command" to "op read {ref}", "secret-providers[0].secrets" to "op")
            assertEquals(mapOf("op" to listOf("OP_SERVICE_ACCOUNT_TOKEN"), "npm" to listOf("NPM_TOKEN")), yaml()["secrets"])
            assertEquals(mapOf("npm" to "op://Dev/npm/token"), yaml()["lookups"])
            assertEquals(mapOf("op" to mapOf("command" to listOf("op", "read", "{ref}"), "secrets" to listOf("op"))), yaml()["secret-providers"])
            assertEquals(mapOf("op" to "tok-op"), secretStore.settingsValues())
            val page = browser.get("/settings").body.replace("&#34;", "\"")
            assertFalse("tok-" in page)
            assertContains(page, """name="secrets[1].lookup" value="op://Dev/npm/token"""")
            assertContains(page, """<option value="lookup" selected>Lookup</option>""")
            assertContains(page, """name="secret-providers[0].command" value="op read {ref}"""")
            assertContains(page, "1Password service account")

            val refused = listOf(
                save(*secrets, "secret-providers[0].scheme" to "op", "secret-providers[0].command" to "op read {ref}", "secret-providers[0].secrets" to "npm") to
                    "The Secret Provider op needs Kept Secrets from the list above.",
                save(*secrets, "secret-providers[0].scheme" to "op", "secret-providers[0].command" to "op read") to
                    "A Secret Provider's command needs {ref}, where the pointer goes, such as op read {ref}.",
                save("secrets[0].label" to "npm", "secrets[0].kind" to "lookup", "secrets[0].lookup" to "Dev/npm", "secrets[0].names" to "NPM_TOKEN", "secrets[0].was" to "npm") to
                    "A Lookup is a pointer with a scheme, such as op://Dev/npm/token.",
            )
            for ((page, alert) in refused) assertContains(page, alert)
            assertEquals(mapOf("npm" to "op://Dev/npm/token"), yaml()["lookups"])
        } finally {
            secretStore.saveSettingsValues(emptyMap())
        }
    }

    @Test
    fun `changing the password takes effect at the next login`() {
        press("save", mapOf("password" to "s3cret"))
        assertTrue(yaml()["password"].toString().startsWith("{bcrypt}"))
        assertEquals("/login", browser().login("admin").path)
        assertEquals("/", browser().login("s3cret").path)
    }

    @Autowired
    lateinit var settings: Settings

    @Test
    fun `so-far is off, a time, or the default 2 minutes, also for a value that isn't a time`() {
        for ((value, every) in listOf("false" to null, "90s" to Duration.ofSeconds(90), "5m" to Duration.ofMinutes(5), "often" to Duration.ofMinutes(2))) {
            file.writeText("so-far: $value\n")
            assertEquals(every, settings.soFar(), value)
        }
    }

    @Test
    fun `a plain password written by hand logs in`() {
        file.writeText("password: by-hand\n")
        assertEquals("/", browser().login("by-hand").path)
    }

    /** A fake Claude with independent status in Ants' config folder. */
    private fun fakeClaude(status: String? = null) = FakeClaude().also { claude ->
        file.writeText("claude:\n  command: [${claude.command}]\n$vault")
        val folder = home.resolve("claude").createDirectories()
        folder.resolve("auth-status.json").run {
            if (status == null) deleteIfExists()
            else writeText(status.dropLast(1) + ""","configDirectory":"$folder"}""")
        }
    }

    @Test
    fun `each provider reports installation capability and login independently`() {
        val claude = fakeClaude()
        val codex = FakeCodex()
        val prefix = executable("wrap-cli").apply { writeText("#!/bin/sh\nexec \"\$@\"\n") }
        file.writeText("""
            claude:
              path: ${claude.command}
            codex:
              path: ${codex.command}
              command: [$prefix, ${codex.command}]
              env: [PATH, HOME, OPENAI_API_KEY]
        """.trimIndent() + "\n" + vault)
        fun card(page: String, cli: String) = page.substringAfter("id=\"subscription-$cli\"").substringBefore("name=\"action\" value=\"login-$cli\"")
        fun page() = browser.get("/settings").body
        val initial = page()
        assertContains(card(initial, "claude"), "Not logged in")
        assertContains(card(initial, "codex"), "Logged in")
        assertContains(card(initial, "codex"), "0.180.0")
        assertContains(card(initial, "codex"), "CODEX_HOME=${home.resolve("codex")} $prefix ${codex.command} login --device-auth")
        assertFalse("OPENAI_API_KEY" in card(initial, "codex").substringAfter("<div class=\"cmd\""))
        assertContains(card(initial, "claude"), "CLAUDE_CONFIG_DIR=${home.resolve("claude")} ${claude.command} auth login --claudeai")

        claude.dir.resolve("version").writeText("2.1.0 (Claude Code)\n")
        assertContains(card(page(), "claude"), "Requires Claude Code 2.1.358")
        claude.dir.resolve("version").deleteIfExists()
        val claudeStatus = home.resolve("claude/auth-status.json")
        claudeStatus.writeText("""{"loggedIn":true,"authMethod":"claude.ai","subscriptionType":"max","configDirectory":"${home.resolve("claude")}"}""")
        val codexStatus = home.resolve("codex/account-status.json")
        codexStatus.writeText("""{"account":{"type":"chatgpt","planType":"plus"},"requiresOpenaiAuth":false}""")
        val repaired = press("login-claude", mapOf("agent-tasks" to "9"))
        assertContains(repaired, toastMarkup(Toast.Kind.SUCCESS, "Claude Code: Logged in", "max"))
        assertContains(repaired, """name="agent-tasks" value="9"""")
        assertContains(card(repaired, "codex"), "Unsupported billing or authentication")
        codexStatus.writeText("""{"account":{"type":"apiKey","apiKey":"fixture-secret"},"requiresOpenaiAuth":true}""")
        val unsupported = press("login-codex", emptyMap())
        assertContains(card(unsupported, "codex"), "Unsupported billing or authentication")
        assertFalse("fixture-secret" in unsupported)
        assertContains(card(unsupported, "claude"), "Logged in")

        codexStatus.writeText("null")
        assertContains(card(page(), "codex"), "App Server account status unavailable")
        codex.dir.resolve("version").writeText("codex-cli 0.100.0\n")
        assertContains(card(page(), "codex"), "Requires Codex 0.180.0")
        codex.dir.resolve("version").deleteIfExists()
        codexStatus.writeText("""{"account":{"type":"chatgpt","planType":"plus"},"requiresOpenaiAuth":true}""")
        val otherChecks = claude.dir.resolve("status-homes").readText()
        val rechecked = browser.post("/settings/check-login", mapOf("cli" to "codex")).body
        assertContains(rechecked, "Logged in")
        assertEquals(otherChecks, claude.dir.resolve("status-homes").readText())

        val codexFolder = home.resolve("codex")
        val parkedFolder = home.resolve("codex-test-parked")
        Files.move(codexFolder, parkedFolder)
        try {
            codexFolder.writeText("Former directory")
            val failedHome = page()
            assertContains(card(failedHome, "codex"), "App Server account status unavailable")
            assertContains(card(failedHome, "claude"), "Logged in")
        } finally {
            codexFolder.deleteIfExists()
            Files.move(parkedFolder, codexFolder)
        }

        claude.command.deleteIfExists()
        assertContains(card(page(), "claude"), "CLI not found")
        assertContains(card(page(), "codex"), "Logged in")
        codex.command.deleteIfExists()
        assertContains(card(page(), "codex"), "CLI not found")
        assertContains(page(), "Set up a CLI")
        assertEquals(emptyList(), claude.launchLog())
        assertTrue(codex.dir.resolve("status-requests").readText().lineSequence().filter(String::isNotEmpty).all {
            listOf("initialize", "initialized", "account/read").any { method -> "\"method\":\"$method\"" in it }
        })
    }

    @Test
    fun `a personal or expired Claude login and an API key cannot make Ants ready`() {
        val folder = home.resolve("claude")
        fakeClaude("""{"loggedIn":true,"authMethod":"api_key","apiKeySource":"fixture-secret"}""")
        var page = browser.get("/settings").body
        assertContains(page, "Unsupported billing or authentication")
        assertFalse("fixture-secret" in page)
        val status = folder.resolve("auth-status.json")
        status.writeText("""{"loggedIn":true,"authMethod":"claude.ai","subscriptionType":"max","configDirectory":"${System.getProperty("user.home")}/.claude"}""")
        assertContains(browser.get("/settings").body, "Login status unknown")
        status.writeText("""{"loggedIn":true,"authMethod":"claude.ai","subscriptionType":"max","configDirectory":"$folder","loginExpiresAt":null}""")
        val credentials = folder.resolve(".credentials.json")
        try {
            credentials.writeText("""{"claudeAiOauth":{"accessToken":"fixture-secret","expiresAt":1577836800000}}""")
            page = browser.get("/settings").body
            assertContains(page, "Login expired")
            assertFalse("fixture-secret" in page)
        } finally {
            credentials.deleteIfExists()
        }
    }

    @Test
    fun `the latest 5-hour and 7-day usage shows next to the login`() {
        val claude = fakeClaude("""{"loggedIn":true,"authMethod":"claude.ai","subscriptionType":"max"}""")
        home.resolve("agents").createDirectories().resolve("writer.md").writeText("---\nskills: draft\n---\nWrite plainly.\n")
        home.resolve("skills/draft").createDirectories().resolve("SKILL.md").writeText("---\nname: draft\ndescription: Drafts.\n---\nDraft.\n")
        home.resolve("skills/draft/result.schema.json").deleteIfExists()
        val reset5h = clock.instant().minusSeconds(60).epochSecond
        val reset7d = clock.instant().plusSeconds(3600).epochSecond
        fun limit(fiveHour: Double) = """{"type":"rate_limit_event","rate_limit_info":{"status":"allowed","rateLimitType":"five_hour",""" +
            """"unifiedWindows":{"five_hour":{"utilization":$fiveHour,"resetsAt":$reset5h},"seven_day":{"utilization":0.07,"resetsAt":$reset7d}}}}"""
        claude.session("draft", limit(0.01), limit(0.04),
            """{"type":"result","subtype":"success","structured_output":{"outcome":"done","summary":"Drafted.","output":{}}}""")
        browser.import("agent-task.bpmn")
        val run = browser.post("/processes/agent-task/runs", mapOf("prompt" to "Say hello")).path
        eventually { assertContains(browser.get(run).body, """id="state">Completed<""") }
        val page = browser.get("/settings").body
        assertContains(page, """<span>5-hour</span><div class="track"><div class="fill" style="width:4%"></div></div><b>4%</b>""")
        assertContains(page, """<span>7-day</span><div class="track"><div class="fill" style="width:7%"></div></div><b>7%</b>""")
        assertContains(page, "Previous window · reset ${local(reset5h)}")
        assertContains(page, "Current window · reset ${local(reset7d)}")
    }

    private fun local(epochSecond: Long) =
        DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.ENGLISH).format(Instant.ofEpochSecond(epochSecond).atZone(ZoneId.systemDefault()))

    @Test
    fun `dark mode follows the system until a choice is saved, through the color-scheme ants css reads`() {
        assertContains(browser.get("/").body, """<meta name="color-scheme" content="light dark">""")
        assertContains(browser.get("/").body, """<link rel="stylesheet" href="/ants.css">""")
        val css = browser.get("/ants.css")
        assertEquals(200, css.status)
        assertContains(css.body, "light-dark(")
        press("save", mapOf("theme" to "dark"))
        assertContains(browser.get("/").body, """<meta name="color-scheme" content="dark">""")
        assertContains(browser.get("/settings").body, """name="theme" value="dark" checked""")
    }

    @Test
    fun `ticking Hide shipped writes hide-shipped, unticking removes it, and a hand-written one shows ticked`() {
        press("save", mapOf("hide-shipped" to "on"))
        assertEquals(true, yaml()["hide-shipped"])
        press("save", emptyMap())
        assertFalse("hide-shipped" in yaml())
        assertContains(browser.get("/settings").body, """<input type="checkbox" name="hide-shipped"> Hide""")

        file.writeText("hide-shipped: true\n")
        assertContains(browser.get("/settings").body, """<input type="checkbox" name="hide-shipped" checked> Hide""")
    }
}

fun toastMarkup(kind: Toast.Kind, title: String, text: String, numbered: Boolean = false) = Regex(
    """<div class="toast" role="status" data-kind="${kind.name.lowercase()}"${if (numbered) """ data-seq="(\d+)"""" else ""}><svg class="i" viewBox="0 0 24 24">.*?</svg>""" +
        """<b>${Regex.escape(title)}</b><span>${Regex.escape(text)}</span><button [^>]*aria-label="Close"[^>]*>✕</button></div>"""
)
