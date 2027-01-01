package ants

data class Level(val model: String, val effort: String?) {
    val flags: List<String> get() = listOf("--model", model) + (effort?.let { listOf("--effort", it) } ?: emptyList())
    val codexFlags: List<String> get() = listOf("-m", model) + (effort?.let { listOf("-c", "model_reasoning_effort=\"$it\"") } ?: emptyList())

    val label: String get() = listOfNotNull(model, effort).joinToString(" ")

    fun problem(provider: String): String? {
        val supported = when (provider) {
            "claude" -> setOf("low", "medium", "high", "xhigh", "max")
            "codex" -> setOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent")
            else -> return null
        }
        return when {
            model.isBlank() -> "Choose a model for $provider."
            effort != null && effort !in supported -> "Unsupported $provider effort '$effort' for $model."
            else -> null
        }
    }

    fun option(level: Int): String = "$level · $label"

    companion object {
        private const val CODEX_MINI = "gpt-5.1-codex-mini"
        private const val CODEX_MAIN = "gpt-5.2-codex"

        val CLAUDE: Ladder = Ladder(
            levels = listOf(
                Level("haiku", "low"),
                Level("haiku", "medium"),
                Level("haiku", "high"),
                Level("sonnet", "low"),
                Level("sonnet", "medium"),
                Level("sonnet", "high"),
                Level("sonnet", "max"),
                Level("opus", "low"),
                Level("opus", "medium"),
                Level("opus", "high"),
                Level("opus", "xhigh"),
                Level("opus", "max"),
            ),
            start = 5,
            families = linkedMapOf("haiku" to 2, "sonnet" to 5, "opus" to 9),
        )

        val CODEX: Ladder = Ladder(
            levels = listOf(
                Level(CODEX_MINI, "low"),
                Level(CODEX_MAIN, "low"),
                Level(CODEX_MAIN, "medium"),
                Level(CODEX_MAIN, "high"),
                Level(CODEX_MAIN, "xhigh"),
            ),
            start = 2,
        )

        val LADDERS: Map<String, Ladder> = mapOf("claude" to CLAUDE, "codex" to CODEX)

        fun ladder(cli: String): Ladder = LADDERS[cli] ?: CLAUDE

        fun of(text: String?): Int? = text?.toIntOrNull()?.takeIf { it >= 1 }

        fun familyName(model: String): String = CLAUDE.families.keys.firstOrNull { it in model } ?: model
    }
}

class Ladder(val levels: List<Level>, val start: Int, val families: Map<String, Int> = emptyMap()) {
    val top: Int get() = levels.size

    val range: IntRange get() = 1..top

    val labels: Map<Int, String> get() = range.associateWith { at(it).label }

    fun option(level: Int): String = at(level).option(level)

    fun clamp(level: Int): Int = level.coerceIn(range)

    fun at(level: Int): Level = levels[clamp(level) - 1]

    fun above(level: Int): Int {
        val on = clamp(level)
        val nextFamily = families.values.firstOrNull { it > on && at(it).model != at(on).model }
        return clamp(nextFamily ?: (on + 1))
    }

    fun family(model: String): Int? = families.entries.firstOrNull { it.key in model }?.value
}
