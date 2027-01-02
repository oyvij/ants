package ants

import java.nio.file.Path

internal const val SHARED_TOOL_POLICY = "tool-policy"
internal const val LEGACY_TOOL_ACCESS = "legacy-tool-access"
internal const val INACTIVE_TOOLS = "inactive-tools"

/** The interpretation is shared by local files, external Agents, imports and Drafts. */
internal class AgentAccess(agent: Agent) {
    private val shared = agent.meta[SHARED_TOOL_POLICY] == "shared"
    private val saved = agent.meta[LEGACY_TOOL_ACCESS] as? Map<*, *>
    private val legacyCodex = agent.cli == "codex" && !shared
    private val legacyReadOnly = !shared && agent.sandbox == "read-only" && "sandbox" in agent.meta
    private val legacy = legacyCodex || legacyReadOnly
    private val original = agent.tools ?: emptyList<String>().takeIf { "tools" in agent.meta }
    private val configured = original ?: AgentLauncher.DEFAULT_TOOLS
    private val storedRules = configured.filter(::supported)
    val reviewRequired = saved?.get("review-required") == true || legacy && (
        legacyCodex && agent.sandbox !in listOf("workspace-write", "read-only") ||
            original != null && storedRules.any { it !in READ_TOOLS }
        )
    val selected = when {
        shared -> original.orEmpty().filter(::supported)
        reviewRequired -> emptyList()
        legacy -> if (original == null) READ_TOOLS else storedRules
        else -> storedRules
    }.distinct()
    val active = if (reviewRequired) emptyList() else selected
    val inactive = (rulesFrom(agent.meta[INACTIVE_TOOLS]) + if (legacy) original.orEmpty().filterNot(::supported)
        else configured.filterNot(::supported)).distinct()
    val history = saved ?: if (legacy) buildMap {
        put("sandbox", agent.sandbox)
        original?.let { put("tools", it) }
        if (reviewRequired) put("review-required", true)
    } else null
    // The pre-parity exec path remains for existing, implicit Codex Skill definitions.
    val isolated = shared && agent.cli == "codex" || legacyReadOnly ||
        legacyCodex && ("sandbox" in agent.meta || original != null) || agent.cli == "claude" && saved != null

    companion object {
        val READ_TOOLS = listOf("Glob", "Grep", "Read")

        fun supported(rule: String) = rule.substringBefore('(').trim() in AgentForm.TOOLS
        fun rulesFrom(value: Any?) = if (value is List<*>) value.filterIsInstance<String>() else rules(value?.toString().orEmpty())
    }
}

/** Materialize explicit legacy access and retired rules. Implicit Codex Skill definitions stay on their staged path. */
internal fun withSharedAgentTools(text: String): String {
    val agent = Agent(Path.of("agent.md"), text)
    if (Agent.sandboxError(agent.cli, agent.sandbox) != null) return text
    val access = AgentAccess(agent)
    val legacy = SHARED_TOOL_POLICY !in agent.meta && access.isolated
    val retired = agent.tools.orEmpty().any { !AgentAccess.supported(it) }
    if (!legacy && !retired) return text
    val (meta, body) = frontmatter(text)
    val next = LinkedHashMap(meta)
    next["tools"] = access.selected.joinToString(", ")
    if (access.inactive.isNotEmpty()) next[INACTIVE_TOOLS] = access.inactive
    if (legacy) {
        next.remove("sandbox")
        next[SHARED_TOOL_POLICY] = "shared"
        access.history?.let { next[LEGACY_TOOL_ACCESS] = it }
    }
    return "---\n" + yaml.dump(next) + "---\n" + body
}
