package ants

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.TimeUnit.SECONDS

/** A checked Git argv in a network-isolated namespace containing one read-only clone. */
internal class ScopedGitTools(
    cwd: Path,
    workspace: Path,
    rules: List<String>,
    private val isProtected: (List<String>) -> Boolean,
    protectedPaths: List<Path>,
    gitCommand: String,
) : McpTools {
    private val taskRoot = cwd.toAbsolutePath().normalize()
    private val runRoot = workspace.toAbsolutePath().normalize()
    private val inInstance = taskRoot.parent == runRoot.resolve("instances")
    private val limits = rules.mapNotNull(::limit)
    private val protected = protectedPaths.map { it.toAbsolutePath().normalize() }
    private val sandbox = executable("bwrap")
    private val git = executable(gitCommand)

    init {
        val available = sandbox != null && git != null && runCatching {
            execute(sandboxArgs() + listOf("--", GIT, "--version")).second == false
        }.getOrDefault(false)
        if (!available) throw AgentLauncher.Failed(
            "Ants cannot enforce read-only Git in this Task. Enable Bubblewrap with unprivileged namespaces and a compatible Git, or remove the Git Limits on the Agent.",
        )
    }

    override val tools = listOf(Mcp.tool(
        "inspect_git",
        "Run an allowed read-only git log, diff, show or merge-base on a clone in the Task directory." +
            if (inInstance) " Use HEAD or its ancestors to inspect an instance's own history." else "",
        mapOf(
            "repository" to "Clone name directly under repos/",
            "args" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "description" to "Git subcommand followed by its arguments"),
        ),
    ))

    override fun call(name: String, arguments: Map<*, *>): Pair<String, Boolean> {
        if (name != "inspect_git") return "This tool is unavailable for the Assignment." to true
        val repo = arguments["repository"] as? String
        val args = (arguments["args"] as? List<*>)?.filterIsInstance<String>()
        if (arguments.keys != setOf("repository", "args") || repo.isNullOrBlank() || !REPO.matches(repo) || repo.startsWith('.') ||
            args.isNullOrEmpty() || args.size != (arguments["args"] as List<*>).size || args.size > 32 ||
            args.drop(1).any { !safeArgument(it) })
            return "Choose a clone by name and supply a plain read-only Git subcommand and arguments." to true
        val command = listOf("git") + args
        if (isProtected(command) || limits.none { it.matches(args) })
            return "This Git command is outside the Assignment's command Limits." to true
        if (inInstance && !ownHistory(args))
            return "Git inspection in a parallel instance is limited to its HEAD and ancestors." to true

        val clone = taskRoot.resolve("repos").resolve(repo)
        return try {
            if (!physicalDirectory(clone)) return "Choose a physical Git clone in this Task's repos directory." to true
            val metadata = metadataArgs(clone, repo) ?: return "Ants could not verify this Task's Git metadata." to true
            val flags = if (args.first() in setOf("diff", "show", "log"))
                listOf("--no-ext-diff", "--no-textconv", "--ignore-submodules=all") else emptyList()
            execute(sandboxArgs() + listOf(
                "--ro-bind", clone.toString(), "/clone", "--chdir", "/clone",
                "--setenv", "GIT_WORK_TREE", "/clone",
            ) + metadata + listOf(
                "--", GIT, "--no-pager", "--literal-pathspecs", "-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null", "-c", "safe.directory=/clone",
            ) + (if (inInstance) listOf("-c", "log.decorate=no") else emptyList()) + args.first() + flags + args.drop(1))
        } catch (_: IOException) {
            "The requested Git inspection could not run inside the clone sandbox." to true
        }
    }

    private fun physicalDirectory(path: Path) =
        protected.none { path.startsWith(it) || it.startsWith(path) } &&
            Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path

    private fun metadataArgs(clone: Path, repo: String): List<String>? {
        val marker = clone.resolve(".git")
        if (physicalDirectory(marker)) return listOf("--setenv", "GIT_DIR", "/clone/.git")
        if (!inInstance) return null
        val common = runRoot.resolve("repos").resolve(repo).resolve(".git")
        if (!physicalDirectory(common)) return null
        val instance = gitPointer(marker, "gitdir: ") ?: return null
        if (instance.parent != common.resolve("worktrees") || !physicalDirectory(instance) ||
            gitPointer(instance.resolve("gitdir"), "") != marker || gitMetadata(instance.resolve("commondir")) != "../..") return null

        // Hide sibling administration directories. ownHistory also rejects ref enumeration and arbitrary object IDs
        // because worktrees share a refs and object database.
        return listOf(
            "--ro-bind", common.toString(), "/shared-git", "--tmpfs", "/shared-git/worktrees",
            "--ro-bind", instance.toString(), "/shared-git/worktrees/current",
            "--setenv", "GIT_DIR", "/shared-git/worktrees/current", "--setenv", "GIT_COMMON_DIR", "/shared-git",
        )
    }

    private fun ownHistory(args: List<String>): Boolean {
        val command = args.first()
        val operands = args.drop(1)
        if (command == "merge-base" && "--" in operands) return false
        return operands.takeWhile { it != "--" }.all { it in INSTANCE_FLAGS || COUNT.matches(it) || INSTANCE_REVISION.matches(it) }
    }

    private fun gitPointer(file: Path, prefix: String): Path? {
        val text = gitMetadata(file)?.takeIf { it.startsWith(prefix) } ?: return null
        return runCatching { Path.of(text.removePrefix(prefix)).normalize() }.getOrNull()?.takeIf { it.isAbsolute }
    }

    private fun gitMetadata(file: Path): String? {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(4097) }
        return bytes.takeIf { it.size <= 4096 }?.toString(Charsets.UTF_8)?.trimEnd()
    }

    private fun sandboxArgs() = listOf(
        sandbox!!, "--unshare-all", "--die-with-parent", "--clearenv", "--dev", "/dev",
        "--ro-bind", git!!, GIT,
        "--ro-bind-try", "/usr/lib", "/usr/lib", "--ro-bind-try", "/lib", "/lib", "--ro-bind-try", "/lib64", "/lib64",
        "--setenv", "GIT_CONFIG_NOSYSTEM", "1", "--setenv", "GIT_CONFIG_GLOBAL", "/dev/null",
        "--setenv", "GIT_OPTIONAL_LOCKS", "0", "--setenv", "GIT_NO_LAZY_FETCH", "1",
        "--setenv", "GIT_ALLOW_PROTOCOL", "", "--setenv", "GIT_TERMINAL_PROMPT", "0",
    )

    private fun execute(command: List<String>): Pair<String, Boolean> {
        val process = ProcessBuilder(command).redirectInput(File("/dev/null")).redirectErrorStream(true).start()
        val output = CompletableFuture.supplyAsync({
            process.inputStream.use { it.readNBytes(MAX_OUTPUT + 1) }
        }) { Thread.ofVirtual().start(it) }
        try {
            val bytes = output.get(10, SECONDS)
            if (bytes.size > MAX_OUTPUT) return "Git output exceeded 256 KiB. Ask for a smaller range." to true
            if (!process.waitFor(1, SECONDS)) return "Git inspection timed out." to true
            return bytes.toString(Charsets.UTF_8).trim() to (process.exitValue() != 0)
        } catch (_: TimeoutException) {
            return "Git inspection timed out." to true
        } catch (_: ExecutionException) {
            return "Git inspection output could not be read." to true
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private class GitLimit(private val prefix: List<String>, private val allowTrailingArguments: Boolean) {
        fun matches(args: List<String>) = args == prefix || allowTrailingArguments && args.take(prefix.size) == prefix
    }

    companion object {
        private const val GIT = "/usr/bin/git"
        private const val MAX_OUTPUT = 256 * 1024
        private val REPO = Regex("""[^/\\\x00-\x1f]{1,255}""")
        private val ARG = Regex("[A-Za-z0-9_@][A-Za-z0-9._/@^~:{}+-]{0,255}")
        private val COUNT = Regex("(?:-[0-9]{1,3}|--max-count=[0-9]{1,3})")
        private val ARG_FLAGS = setOf(
            "--", "--all", "--oneline", "--stat", "--no-stat", "--name-only", "--name-status", "--no-patch",
            "--patch", "-p", "--cached", "--no-color", "--decorate", "--abbrev-commit", "--is-ancestor", "--first-parent",
        )
        private val INSTANCE_FLAGS = ARG_FLAGS - setOf("--all", "--decorate")
        private const val ANCESTOR = "HEAD(?:[~^][0-9]{0,3})*"
        private val INSTANCE_REVISION = Regex("$ANCESTOR(?:(?:[.]{2,3}$ANCESTOR)|(?::[A-Za-z0-9_./-]+))?")
        private val SUBCOMMANDS = setOf("log", "diff", "show", "merge-base")

        fun supports(rule: String) = limit(rule) != null

        private fun limit(rule: String): GitLimit? {
            if (!rule.startsWith("Bash(git ") || !rule.endsWith(')')) return null
            val args = rule.removePrefix("Bash(git ").dropLast(1).split(' ')
            val allowTrailingArguments = args.last() == "*"
            val prefix = if (allowTrailingArguments) args.dropLast(1) else args
            if (prefix.firstOrNull() !in SUBCOMMANDS || prefix.drop(1).any { !safeArgument(it) }) return null
            return GitLimit(prefix, allowTrailingArguments)
        }

        private fun safeArgument(arg: String) = arg in ARG_FLAGS || COUNT.matches(arg) ||
            ARG.matches(arg) && arg.split('/').none { it == ".." || it == "." }

        private fun executable(command: String): String? {
            val paths = if ('/' in command) listOf(Path.of(command)) else
                System.getenv("PATH").orEmpty().split(File.pathSeparator).filter(String::isNotEmpty).map { Path.of(it).resolve(command) }
            return paths.firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
                ?.let { runCatching { it.toRealPath().toString() }.getOrNull() }
        }
    }
}
