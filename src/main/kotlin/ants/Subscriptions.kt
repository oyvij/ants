package ants

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.math.roundToInt

/** Local CLI metadata for Settings and Pre-Run. Each request gets fresh status for the providers it needs. */
@Component
class Subscriptions(
    private val launcher: AgentLauncher,
    private val settings: Settings,
    private val json: JsonMapper,
    private val clock: Clock,
    @Value("\${ants.home}") private val home: Path,
) {
    fun once(): (String) -> Subscription {
        val checked = ConcurrentHashMap<String, Subscription>()
        return { cli -> checked.computeIfAbsent(cli, ::check) }
    }

    fun check(cli: String): Subscription {
        val codex = cli == "codex"
        val folder = launcher.cliHome(cli)
        val name = if (codex) "Codex" else "Claude Code"
        val minimum = if (codex) listOf(0, 180, 0) else listOf(2, 1, 358)
        val versionProbe = launcher.cli(cli, home, listOf("--version"), createCliHome = false)
        val entry = versionProbe.command().first()
        val path = System.getenv("PATH")
        val cliCommand = versionProbe.command().dropLast(1)
        val binary = cliCommand.firstOrNull { it.substringAfterLast('/') == cli || it == settings.path(cli) } ?: entry
        val commandPath = resolve(entry, path)
        val executable = resolve(binary, path)
        val version = probe(versionProbe) { process ->
            process.outputStream.close()
            val output = process.inputReader().readText().trim()
            if (process.waitFor() != 0) null else version(output, codex)
        }
        val compatible = version?.let { found ->
            found.zip(minimum).firstOrNull { (actual, required) -> actual != required }
                ?.let { (actual, required) -> actual > required } ?: true
        } == true
        val metadata = if (!compatible) null else runCatching {
            if (codex) codexAccount(folder) else claudeAccount(folder)
        }.getOrNull()
        val installation = when {
            version != null -> "Installed"
            commandPath == null || executable == null -> "CLI not found"
            else -> "CLI version unavailable"
        }
        val features = when {
            !compatible -> "Requires $name ${minimum.joinToString(".")} or later"
            metadata == null -> if (codex) "App Server account status unavailable" else "CLI authentication status unavailable"
            else -> metadata.feature
        }
        val auth = metadata?.auth ?: SubscriptionAuth.UNKNOWN
        val usage = if (!codex && auth == SubscriptionAuth.SUBSCRIPTION) claudeUsage() else emptyList()
        val required = when {
            version == null && commandPath == null -> "$cli: $entry isn't an executable."
            version == null && executable == null -> "$cli: $binary isn't an executable."
            version == null -> "$cli: $entry didn't report a version. See Settings."
            !compatible || metadata == null -> "$name: $features. See Settings."
            auth == SubscriptionAuth.SIGNED_OUT && !codex -> "${AgentLauncher.LOST_LOGIN}."
            auth != SubscriptionAuth.SUBSCRIPTION -> "$name: ${auth.label}. See Settings."
            else -> null
        }
        return Subscription(cli, name, folder, executable?.toString() ?: binary, installation,
            version?.joinToString("."), features, auth, metadata?.plan, usage, launcher.pauses()[cli], required)
    }

    /** The saved command, with the same isolation as a launch. Environment values stay in the terminal. */
    fun repair(cli: String, container: String?): String {
        val codex = cli == "codex"
        val variable = if (codex) "CODEX_HOME" else "CLAUDE_CONFIG_DIR"
        val folder = launcher.cliHome(cli)
        val args = if (codex) listOf("login", "--device-auth") else listOf("auth", "login", "--claudeai")
        val configured = launcher.cliCommand(cli)
        val command = configured.firstOrNull()?.let { entry ->
            val executable = resolve(entry, System.getenv("PATH"))?.toString() ?: entry
            listOf(executable) + configured.drop(1) + args
        }.orEmpty()
        val env = settings.env(cli).distinct().filter { it !in AgentLauncher.AUTH_ENV && ENV_NAME.matches(it) }
        val invocation = (listOf("env", "-i") + env.map { "$it=\"\${$it-}\"" } +
            shellQuoted("$variable=$folder") + command.map(::shellQuoted)).joinToString(" ")
        val script = "cd ${shellQuoted(home.toAbsolutePath().toString())} && mkdir -p ${shellQuoted(folder.toString())} && $invocation"
        val shell = "sh -c ${shellQuoted(script)}"
        return if (container == null) shell else "docker exec -it ${shellQuoted(container)} $shell"
    }

    private fun claudeAccount(folder: Path): Account? =
        probe(launcher.cli("claude", home, listOf("auth", "status", "--json")).apply {
            environment()["CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"] = "1"
        }) { process ->
            process.outputStream.close()
            val status = json.readTree(process.inputReader().readText())
            val exit = process.waitFor()
            if (!matchesHome(status.path("configDirectory"), folder)) return@probe null
            val method = status.path("authMethod").stringValue("")
            val plan = status.path("subscriptionType").stringValue("")
            val provider = status.path("apiProvider").stringValue("")
            val auth = when {
                status.path("apiKeySource").stringValue("") !in setOf("", "none") -> SubscriptionAuth.UNSUPPORTED
                exit == 1 && status.path("loggedIn").isBoolean && !status.path("loggedIn").asBoolean() && method == "none" -> SubscriptionAuth.SIGNED_OUT
                exit != 0 || !status.path("loggedIn").isBoolean || !status.path("loggedIn").asBoolean() -> SubscriptionAuth.UNKNOWN
                method in setOf("api_key", "api_key_helper", "oauth_token", "third_party") ||
                    provider !in setOf("", "firstParty") -> SubscriptionAuth.UNSUPPORTED
                method != "claude.ai" -> SubscriptionAuth.UNKNOWN
                plan in setOf("free", "none", "api") -> SubscriptionAuth.UNSUPPORTED
                plan !in CLAUDE_PLANS -> SubscriptionAuth.UNKNOWN
                expired(status.path("loginExpiresAt")) || expired(claudeStoredExpiry(folder)) -> SubscriptionAuth.EXPIRED
                else -> SubscriptionAuth.SUBSCRIPTION
            }
            Account(auth, plan.takeIf { auth == SubscriptionAuth.SUBSCRIPTION }, "Streaming JSON · CLI authentication status")
        }

    private fun codexAccount(folder: Path): Account? {
        // The standalone command identifies API-key billing before the server can start background work.
        val usesKey = probe(launcher.cli("codex", home, listOf("login", "status")).redirectErrorStream(true)) { process ->
            process.outputStream.close()
            val apiKey = process.inputReader().readLines().any { it.startsWith("API key configured") }
            process.waitFor() == 0 && apiKey
        }
        if (usesKey == true) return Account(SubscriptionAuth.UNSUPPORTED, null, "CLI authentication status")

        return probe(launcher.cli("codex", home, APP_SERVER_ARGS)) { process ->
            val output = process.inputReader()
            val input = process.outputWriter()
            fun send(message: Map<String, Any>) {
                input.write(json.writeValueAsString(message))
                input.newLine()
                input.flush()
            }
            fun response(id: Int): JsonNode? = generateSequence(output::readLine)
                .map(json::readTree).firstOrNull { it.path("id").isInt && it.path("id").asInt() == id }
                ?.path("result")?.takeIf { it.isObject }

            send(mapOf("id" to 1, "method" to "initialize", "params" to mapOf("clientInfo" to mapOf("name" to "ants", "version" to "1"))))
            val init = response(1) ?: return@probe null
            if (!matchesHome(init.path("codexHome"), folder)) return@probe null
            send(mapOf("method" to "initialized"))
            send(mapOf("id" to 2, "method" to "account/read", "params" to mapOf("refreshToken" to false)))
            val status = response(2) ?: return@probe null
            val plan = status.path("account").path("planType").stringValue("")
            val auth = codexSubscriptionAuth(status)
            Account(auth, plan.takeIf { auth == SubscriptionAuth.SUBSCRIPTION }, "App Server · account status")
        }
    }

    /** Claude's Linux credential store has the expiry even when auth status leaves loginExpiresAt null. */
    private fun claudeStoredExpiry(folder: Path): JsonNode? {
        val credentials = folder.resolve(".credentials.json")
        if (Files.notExists(credentials, NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(credentials, NOFOLLOW_LINKS) && Files.size(credentials) <= 1024 * 1024)
        return Files.newInputStream(credentials, NOFOLLOW_LINKS).use {
            json.readTree(it).path("claudeAiOauth").path("expiresAt")
        }
    }

    private fun expired(value: JsonNode?): Boolean = when {
        value == null || value.isNull || value.isMissingNode -> false
        value.isNumber -> value.asLong() <= if (value.asLong() > 10_000_000_000L) clock.millis() else clock.instant().epochSecond
        value.isString -> runCatching { !Instant.parse(value.stringValue()).isAfter(clock.instant()) }.getOrDefault(true)
        else -> true
    }

    private fun matchesHome(value: JsonNode, folder: Path): Boolean =
        value.isString && runCatching { Files.isSameFile(Path.of(value.stringValue()), folder) }.getOrDefault(false)

    private fun claudeUsage(): List<SubscriptionUsage> {
        val usage = launcher.usage()
        return listOf("five_hour" to "5-hour", "seven_day" to "7-day").mapNotNull { (key, label) ->
            val window = usage[key] as? Map<*, *> ?: return@mapNotNull null
            val utilization = (window["utilization"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 } ?: return@mapNotNull null
            val reset = (window["resetsAt"] as? Number)?.toLong()?.let { runCatching { Instant.ofEpochSecond(it) }.getOrNull() }
            SubscriptionUsage(label, (utilization * 100).coerceAtMost(100.0).roundToInt(), reset,
                reset?.isAfter(clock.instant()) != true)
        }
    }

    /** A prefix can start a child and leave stdout open. Bound the whole exchange and clean up the process tree. */
    private fun <T> probe(builder: ProcessBuilder, read: (Process) -> T): T? {
        builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        val process = runCatching { builder.start() }.getOrNull() ?: return null
        val reader = FutureTask { read(process) }
        Thread.ofVirtual().start(reader)
        return try {
            reader.get(5, SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            if (process.isAlive) launcher.kill(process)
            reader.cancel(true)
        }
    }

    private fun resolve(command: String, path: String?): Path? {
        val candidates = if ('/' in command) listOf(home.resolve(command)) else
            (path ?: "/usr/bin:/bin").split(File.pathSeparatorChar).filter(String::isNotEmpty).map { home.resolve(it).resolve(command) }
        return candidates.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
            ?.let { it.toAbsolutePath().normalize() }
    }

    private fun version(output: String, codex: Boolean): List<Int>? {
        val pattern = if (codex) CODEX_VERSION else CLAUDE_VERSION
        return output.lineSequence().mapNotNull { line ->
            pattern.matchEntire(line.trim())?.groupValues?.drop(1)?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 3 }
        }.singleOrNull()
    }

    private fun shellQuoted(word: String) =
        if (Regex("""^[\w/.,:@%+=-]+$""").matches(word)) word else "'" + word.replace("'", "'\\''") + "'"

    private data class Account(val auth: SubscriptionAuth, val plan: String?, val feature: String)

    private companion object {
        val CODEX_VERSION = Regex("""codex-cli (\d+)\.(\d+)\.(\d+)""")
        val CLAUDE_VERSION = Regex("""(\d+)\.(\d+)\.(\d+) \(Claude Code\)""")
        val CLAUDE_PLANS = setOf("pro", "max", "ultra", "team", "enterprise")
        val ENV_NAME = Regex("[A-Za-z_][A-Za-z_0-9]*")
    }
}

internal val APP_SERVER_ARGS = listOf("-c", "check_for_update_on_startup=false", "-c", "features.plugins=false",
    "-c", "features.daemon_updates=false", "-c", "features.daemon_auto_start=false", "-c", "features.remote_plugin=false",
    "-c", "analytics.enabled=false", "-c", "feedback.enabled=false", "app-server", "--listen", "stdio://")

internal fun codexSubscriptionAuth(status: JsonNode): SubscriptionAuth {
    val account = status.path("account")
    val plan = account.path("planType").stringValue("")
    val requiresAuth = status.path("requiresOpenaiAuth")
    return when {
        !requiresAuth.isBoolean -> SubscriptionAuth.UNKNOWN
        !requiresAuth.asBoolean() -> SubscriptionAuth.UNSUPPORTED
        account.isNull -> SubscriptionAuth.SIGNED_OUT
        !account.path("type").isString -> SubscriptionAuth.UNKNOWN
        account.path("type").stringValue() != "chatgpt" || plan == "free" -> SubscriptionAuth.UNSUPPORTED
        plan !in CODEX_PLANS -> SubscriptionAuth.UNKNOWN
        else -> SubscriptionAuth.SUBSCRIPTION
    }
}

private val CODEX_PLANS = setOf("go", "plus", "pro", "prolite", "promax", "team", "business", "enterprise", "edu", "edu_plus", "edu_pro")

enum class SubscriptionAuth(val label: String) {
    SUBSCRIPTION("Logged in"),
    SIGNED_OUT("Not logged in"),
    EXPIRED("Login expired"),
    UNKNOWN("Login status unknown"),
    UNSUPPORTED("Unsupported billing or authentication"),
}

data class Subscription(
    val cli: String,
    val name: String,
    val folder: Path,
    val executable: String,
    val installation: String,
    val version: String?,
    val features: String,
    val auth: SubscriptionAuth,
    val plan: String?,
    val usage: List<SubscriptionUsage>,
    val pausedUntil: Instant?,
    val startProblem: String?,
)

data class SubscriptionUsage(val window: String, val percent: Int, val reset: Instant?, val stale: Boolean) {
    val resets: String? get() = reset?.let(TIME::format)

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.ENGLISH).withZone(ZoneId.systemDefault())
    }
}
