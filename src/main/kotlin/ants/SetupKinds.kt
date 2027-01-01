package ants

import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.io.path.writeBytes

/** The user's own Agents in a Setup: `agents/<name>.md`, each agent file as it is, its id in its frontmatter. */
@Component
@Order(1)
class AgentsInSetup(private val catalogue: Catalogue, private val drafted: DraftedItems) : SetupKind<Nothing> {
    override val noun = "Agent"
    override val folder = FOLDER

    private fun own() = catalogue.agents(withHidden = true).filter { it.file.parent == catalogue.yourAgents }

    override fun giveIds() = own().filter { it.id == null }.forEach { agent -> agent.file.writeAtomically(withId(agent.file.readText(), catalogue.unusedId(AGENT_ID))) }

    override fun export() = own().associate { agent -> "$folder/${agent.file.fileName}" to agent.file.readBytes() }

    override fun read(files: Map<String, ByteArray>, settings: Map<*, *>) = inFolder(files, ".md").map { (path, bytes) ->
        readOr(path, mapOf(path to bytes), Path.of(path).nameWithoutExtension, "its frontmatter is broken") {
            Agent(Path.of(path), bytes.decodeToString()).let { SetupItem(this, path, it.id.orEmpty(), it.name, mapOf(path to bytes)) }
        }
    }

    /** Its own Skills (not every Skill, `*`) and Scripts, which a Task without Skills of its own inherits. */
    override fun uses(item: SetupItem<Nothing>): List<SetupUse> = runCatching { Agent(Path.of(item.key), item.files.values.single().decodeToString()) }.getOrNull()
        ?.let { agent -> agent.skills.filter { it != "*" }.map { SetupUse(SkillsInSetup.FOLDER, it) } + agent.scripts.map { SetupUse(ScriptsInSetup.FOLDER, it) } }.orEmpty()

    override fun has(id: String) = own().any { it.id == id }

    override fun taken(name: String, id: String) = drafted.agents.taken(name, id)

    override fun land(item: SetupItem<Nothing>, name: String) {
        nameError("An Agent", name)?.let { throw IllegalArgumentException(it) }
        val text = item.files.values.single().decodeToString().let { if (name == item.name) it else withField(it, "name", name) }
        val agent = Agent(catalogue.yourAgents.resolve("$name.md"), text)
        require(agent.cli in AgentForm.CLIS) { "It runs cli ${agent.cli}, and Ants runs only ${AgentForm.CLIS.joinToString(" or ")}." }
        Agent.sandboxError(agent.cli, agent.sandbox)?.let { throw IllegalArgumentException(it) }
        val replaced = own().filter { it.id == item.id }
        require(replaced.all { it.cli == agent.cli }) { "Changing an existing Agent's AI provider is unavailable." }
        agent.file.also { it.parent.createDirectories() }.writeAtomically(text)
        replaced.filter { it.file != agent.file }.forEach { it.file.deleteIfExists() }
    }

    companion object {
        const val FOLDER = "agents"
    }
}

/** The user's own Skills in a Setup: `skills/<name>/`, each `SKILL.md` with its References and `ants.yaml`, its id. */
@Component
@Order(2)
class SkillsInSetup(private val catalogue: Catalogue, private val drafted: DraftedItems) : SetupKind<Nothing> {
    override val noun = "Skill"
    override val folder = FOLDER

    private fun own() = catalogue.skills(withHidden = true).filter { it.file.startsWith(catalogue.yourSkills) }

    override fun giveIds() = own().filter { it.id == null }.forEach { catalogue.giveSkillId(it.folder) }

    override fun export() = own().flatMap { skill ->
        val root = "$folder/${skill.folder.relativeTo(catalogue.yourSkills).invariantSeparatorsPathString}"
        besideFiles(skill.folder).filterNot { it.toString().endsWith(".old") }.map { "$root/${it.relativeTo(skill.folder).invariantSeparatorsPathString}" to it.readBytes() }
    }.toMap()

    override fun read(files: Map<String, ByteArray>, settings: Map<*, *>): List<SetupItem<Nothing>> {
        val roots = files.keys.filter { it.endsWith("/SKILL.md") }.map { it.removeSuffix("/SKILL.md") }
        return roots.map { root ->
            // A Skill's files are those under its folder that no deeper Skill's folder holds.
            val own = files.filterKeys { path -> path.startsWith("$root/") && roots.none { it != root && it.startsWith("$root/") && path.startsWith("$it/") } }
            val id = runCatching { (yaml.load<Any?>(own["$root/$SKILL_ID_FILE"]?.decodeToString().orEmpty()) as? Map<*, *>)?.get("id")?.toString() }.getOrNull().orEmpty()
            readOr(root, own, root.substringAfterLast('/'), null, id) { SetupItem(this, root, id, Skills.named(own.getValue("$root/SKILL.md").decodeToString()), own) }
        }
    }

    override fun has(id: String) = own().any { it.id == id }

    override fun taken(name: String, id: String) = drafted.skills.taken(name, id)

    override fun land(item: SetupItem<Nothing>, name: String) {
        nameError("A Skill", name)?.let { throw IllegalArgumentException(it) }
        val folder = catalogue.yourSkills.resolve(name)
        val replaced = own().firstOrNull { it.id == item.id }
        require(!folder.exists() || folder == replaced?.folder) { "$folder already exists." }
        replaced?.let { old ->
            val beside = besideFiles(old.folder).toList()
            if (beside.size == old.folder.walk().count()) old.folder.toFile().deleteRecursively() else beside.forEach { it.deleteIfExists() }
        }
        val skill = item.files.getValue("${item.key}/SKILL.md").decodeToString().let { if (name == item.name) it else Skills.renamed(it, name) }
        for ((path, bytes) in item.files) {
            val relative = path.removePrefix("${item.key}/")
            if (relative != "SKILL.md" && relative != SKILL_ID_FILE) folder.resolve(relative).also { it.parent.createDirectories() }.writeBytes(bytes)
        }
        folder.createDirectories()
        catalogue.giveSkillId(folder, item.id)
        folder.resolve("SKILL.md").writeAtomically(skill) // last, so a launch finds the Skill only once it is whole
    }

    companion object {
        const val FOLDER = "skills"
    }
}

/**
 * The user's own Scripts in a Setup: `scripts/<id>/`, each `script.yaml` and `script.mjs`, never a Secret's value, and
 * in `setup.yaml` its own Lookups under `script-lookups`, as `settings.yaml` keeps them, and the names of its own Kept
 * Secrets under `script-kept`, whose values travel only with the Kept values.
 */
@Component
@Order(3)
class ScriptsInSetup(private val scripts: Scripts, private val drafted: DraftedItems, private val settings: Settings, private val store: SecretStore) : SetupKind<ScriptsInSetup.Own> {
    override val noun = "Script"
    override val folder = FOLDER

    /** A Script's own Secrets: its [lookups], each name to its pointer, and the names of its [kept] ones. */
    data class Own(val lookups: Map<String, String>, val kept: List<String>)

    override fun export() = scripts.all().flatMap { script ->
        val dir = scripts.where(script)
        listOf("script.yaml", "script.mjs").filter { dir.resolve(it).exists() }.map { "$folder/${script.id}/$it" to dir.resolve(it).readBytes() }
    }.toMap()

    override fun exportSettings(ticked: (String) -> Boolean): Map<String, Any> {
        val ids = scripts.all().map { it.id }.filter(ticked)
        val lookups = ids.associateWith(scripts::ownLookups).filterValues { it.isNotEmpty() }
        val kept = ids.associateWith { (scripts.ownNames(it) - lookups[it].orEmpty().keys).toList() }.filterValues { it.isNotEmpty() }
        return listOf(LOOKUPS to lookups, KEPT to kept).filter { it.second.isNotEmpty() }.toMap()
    }

    override fun read(files: Map<String, ByteArray>, settings: Map<*, *>) = files.keys.filter { Regex("$folder/[^/]+/script\\.yaml").matches(it) }.map { definition ->
        val root = definition.removeSuffix("/script.yaml")
        val own = files.filterKeys { it.startsWith("$root/") }
        readOr(root, own, root.substringAfterLast('/'), "its script.yaml is broken") {
            val given = yaml.load<Map<*, *>>(own.getValue(definition).decodeToString())
            val id = given["id"]?.toString().orEmpty()
            val lookups = ((settings[LOOKUPS] as? Map<*, *>)?.get(id) as? Map<*, *>).orEmpty().entries.associate { (name, pointer) -> "$name" to "$pointer" }
            SetupItem(this, root, id, Script.of(given).name, own, setting = Own(lookups, Settings.strings((settings[KEPT] as? Map<*, *>)?.get(id)).orEmpty()))
        }
    }

    /** A Script lists its Secrets in `script.yaml`: those it would take from this Ants' Settings, not having them as its own, are the user's. */
    override fun warning(item: SetupItem<Own>, keptValues: Boolean) = item.files["${item.key}/script.yaml"]
        ?.let { runCatching { Script.of(yaml.load<Map<*, *>>(it.decodeToString())) }.getOrNull() }
        ?.let { script ->
            val own = item.setting?.lookups.orEmpty().keys + if (keptValues) item.setting?.kept.orEmpty() else emptyList()
            Setup.reaches(settings, script.secrets - own)
        }

    override fun has(id: String) = scripts.withId(id) != null

    override fun taken(name: String, id: String) = drafted.scripts.taken(name, id)

    override fun land(item: SetupItem<Own>, name: String) {
        nameError("A Script", name)?.let { throw IllegalArgumentException(it) }
        val script = Script.of(yaml.load<Map<*, *>>(item.files.getValue("${item.key}/script.yaml").decodeToString())).copy(name = name)
        scripts.withId(item.id)?.let(scripts::where)?.takeIf { it.fileName.toString() != item.id }?.toFile()?.deleteRecursively()
        scripts.save(script, item.files["${item.key}/script.mjs"]?.decodeToString().orEmpty(), null)
        scripts.saveLookups(item.id, item.setting?.lookups.orEmpty())
    }

    override fun keptValues(items: List<SetupItem<Own>>) = items.associate { it.id to store.scriptValues(it.id) }.filterValues { it.isNotEmpty() }

    override fun landKept(item: SetupItem<Own>, value: Any) = store.saveScriptValues(item.id, (value as Map<*, *>).entries.associate { (name, kept) -> "$name" to "$kept" })

    companion object {
        const val FOLDER = "scripts"
        private const val LOOKUPS = "script-lookups"
        private const val KEPT = "script-kept"
    }
}
