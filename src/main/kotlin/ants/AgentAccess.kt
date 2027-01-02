package ants

import java.nio.file.Path

internal const val SHARED_TOOL_POLICY = "tool-policy"
internal const val LEGACY_TOOL_ACCESS = "legacy-tool-access"
internal const val INACTIVE_TOOLS = "inactive-tools"

/** Preserved sandbox and dormant rules, with any required review recorded separately from active tools. */
class LegacyToolAccess(val sandbox: String, val tools: List<String>?, val reviewRequired: Boolean) {
    fun confirmed() = LegacyToolAccess(sandbox, tools, false)

    internal fun metadata() = buildMap {
        put("sandbox", sandbox)
        tools?.let { put("tools", it) }
        if (reviewRequired) put("review-required", true)
    }

    internal companion object {
        fun from(value: Any?): LegacyToolAccess? {
            val metadata = value as? Map<*, *> ?: return null
            val sandbox = metadata["sandbox"] as? String ?: return null
            val tools = AgentAccess.rulesFrom(metadata["tools"]).takeIf { "tools" in metadata }
            return LegacyToolAccess(sandbox, tools, metadata["review-required"] == true)
        }
    }
}

/** The interpretation is shared by local files, external Agents, imports and Drafts. */
internal class AgentAccess(agent: Agent) {
    private val shared = agent.meta[SHARED_TOOL_POLICY] == "shared"
    private val saved = LegacyToolAccess.from(agent.meta[LEGACY_TOOL_ACCESS])
    private val legacyCodex = agent.cli == "codex" && !shared
    private val legacyReadOnly = !shared && agent.sandbox == "read-only" && "sandbox" in agent.meta
    private val legacy = legacyCodex || legacyReadOnly
    private val original = agent.tools ?: emptyList<String>().takeIf { "tools" in agent.meta }
    private val configured = original ?: AgentLauncher.DEFAULT_TOOLS
    private val storedRules = configured.map(::sharedRule).filter(::supported)
    val reviewRequired = saved?.reviewRequired == true || legacy && (
        legacyCodex && agent.sandbox !in listOf("workspace-write", "read-only") ||
            original != null && storedRules.any { it !in READ_TOOLS }
        )
    val selected = when {
        shared -> original.orEmpty().map(::sharedRule).filter(::supported)
        reviewRequired -> emptyList()
        legacy -> if (original == null) READ_TOOLS else storedRules
        else -> storedRules
    }.distinct()
    val active = if (reviewRequired) emptyList() else selected
    val inactive = (rulesFrom(agent.meta[INACTIVE_TOOLS]) + if (legacy) original.orEmpty().filterNot(::supported)
        else configured.filterNot(::supported)).distinct()
    val history = saved ?: LegacyToolAccess(agent.sandbox, original, reviewRequired).takeIf { legacy }
    // The staged exec route remains for existing implicit Codex Skill Tasks.
    val isolated = shared && agent.cli == "codex" || legacyReadOnly ||
        legacyCodex && ("sandbox" in agent.meta || original != null) || agent.cli == "claude" && saved != null
    val needsMigration = !shared && legacy && (isolated || agent.skills.isEmpty())

    companion object {
        val READ_TOOLS = listOf("Glob", "Grep", "Read")

        fun sharedRule(rule: String): String {
            val tool = rule.substringBefore('(').trim()
            return if (tool == "Task") "Agent" + rule.removePrefix(rule.substringBefore('(')) else rule
        }

        fun supported(rule: String) = sharedRule(rule).substringBefore('(').trim() in AgentForm.TOOLS
        fun rulesFrom(value: Any?) = if (value is List<*>) value.filterIsInstance<String>() else rules(value?.toString().orEmpty())
    }
}

/** Materialize legacy access and retired rules in a portable Agent file. */
internal fun withSharedAgentTools(text: String): String {
    val agent = Agent(Path.of("agent.md"), text)
    if (Agent.sandboxError(agent.cli, agent.sandbox) != null) return text
    val access = AgentAccess(agent)
    val legacy = access.needsMigration
    val changedRules = agent.tools.orEmpty().any { !AgentAccess.supported(it) || AgentAccess.sharedRule(it) != it }
    if (!legacy && !changedRules) return text
    val (meta, body) = frontmatter(text)
    val next = LinkedHashMap(meta)
    next["tools"] = access.selected.joinToString(", ")
    if (access.inactive.isNotEmpty()) next[INACTIVE_TOOLS] = access.inactive
    if (legacy) {
        next.remove("sandbox")
        next[SHARED_TOOL_POLICY] = "shared"
        access.history?.let { next[LEGACY_TOOL_ACCESS] = it.metadata() }
    }
    return "---\n" + yaml.dump(next) + "---\n" + body
}
