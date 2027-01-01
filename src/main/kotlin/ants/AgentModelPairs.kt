package ants

import java.nio.file.Path

internal const val MODEL_PAIRS = "model-pairs"
private const val LEVEL_LADDER = "level-ladder"
private const val CURRENT_CLAUDE_LADDER = "claude-12"

data class AgentModelPair(val choice: Level, val seeded: Boolean)

internal fun Agent.modelPairs(legacy: Level = legacyLaunchLevel): Map<String, AgentModelPair> {
    val stored = meta[MODEL_PAIRS] as? Map<*, *>
    return AgentForm.CLIS.associateWith { provider ->
        val pair = stored?.get(provider) as? Map<*, *>
        val model = pair?.get("model")?.toString()
        val effort = pair?.get("effort")?.toString()
        val fallback = when (provider) {
            cli -> legacy
            "claude" -> Level("sonnet", "medium")
            else -> Level("gpt-6.2-sol", "medium")
        }
        AgentModelPair(
            Level(model ?: fallback.model, effort ?: fallback.effort),
            pair?.get("seeded") == true || (provider != cli && (model == null || effort == null)),
        )
    }
}

internal fun withAgentModelPairs(text: String, beforeClaudeRemap: Boolean = false): String {
    val agent = Agent(Path.of("agent.md"), text)
    val meta = agent.meta
    val updated = LinkedHashMap<Any?, Any?>(meta)
    if (agent.cli !in AgentForm.CLIS) return text
    val oldClaudeLevel = agent.level?.takeIf {
        beforeClaudeRemap && agent.cli == "claude" && meta[LEVEL_LADDER] != CURRENT_CLAUDE_LADDER
    }
    val legacy = if (oldClaudeLevel != null) {
        val level = newClaudeLevel(oldClaudeLevel.coerceAtMost(5))
        updated["level"] = level
        updated[LEVEL_LADDER] = CURRENT_CLAUDE_LADDER
        agent.ladder.at(level)
    } else agent.legacyLaunchLevel
    val stored = meta[MODEL_PAIRS] as? Map<*, *>
    val pairs = LinkedHashMap<Any?, Any?>(stored.orEmpty())
    for ((provider, pair) in agent.modelPairs(legacy)) {
        val original = stored?.get(provider) as? Map<*, *>
        pairs[provider] = LinkedHashMap<Any?, Any?>(original.orEmpty()).apply {
            putIfAbsent("model", pair.choice.model)
            putIfAbsent("effort", pair.choice.effort)
            if (pair.seeded) put("seeded", true)
        }
    }
    updated[MODEL_PAIRS] = pairs
    return if (updated == meta) text else "---\n" + yaml.dump(updated) + "---\n" + frontmatter(text).second
}
