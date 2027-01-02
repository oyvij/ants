package ants

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes

/** Read operations for isolated Assignments. Every file is opened relative to a directory handle without following links. */
internal class ReadOnlyTools(cwd: Path, enabled: List<String>, protectedPaths: List<Path>) : McpTools {
    private val root = cwd.toAbsolutePath().normalize()
    private val protected = protectedPaths.map { it.toAbsolutePath().normalize() }

    override val tools = listOfNotNull(
        Mcp.tool("read_file", "Read a UTF-8 text file in this Assignment's directory.", mapOf("path" to "Relative file path"))
            .takeIf { "Read" in enabled },
        Mcp.tool("find_files", "Find files by name in this Assignment's directory.", mapOf("pattern" to "File name glob"))
            .takeIf { "Glob" in enabled },
        Mcp.tool("search_files", "Find files containing literal text in this Assignment's directory.", mapOf("text" to "Case-sensitive literal text"))
            .takeIf { "Grep" in enabled },
    )

    init {
        try {
            inRoot {}
        } catch (_: IOException) {
            throw AgentLauncher.Failed("Ants cannot enforce read-only tools in this Task directory. Check its location and filesystem, or deselect the file tools on the Agent.")
        }
    }

    override fun call(name: String, arguments: Map<*, *>): Pair<String, Boolean> {
        if (tools.none { it["name"] == name }) return "This tool is unavailable for the Assignment." to true
        val key = when (name) {
            "read_file" -> "path"
            "find_files" -> "pattern"
            else -> "text"
        }
        val argument = arguments[key] as? String
        if (arguments.keys != setOf(key) || argument.isNullOrEmpty() || argument.length > 512)
            return "Supply a non-empty $key of at most 512 characters." to true
        return try {
            inRoot { dir ->
                val result = when (name) {
                    "read_file" -> read(dir, argument)
                    "find_files" -> {
                        val glob = FileSystems.getDefault().getPathMatcher("glob:$argument")
                        search(dir) { path, _, _ -> glob.matches(if ('/' in argument) path else path.fileName) }
                    }
                    else -> search(dir) { _, parent, file ->
                        try {
                            contents(parent, file).contains(argument)
                        } catch (_: ScopeRefusal) {
                            false
                        }
                    }
                }
                result to false
            }
        } catch (_: IllegalArgumentException) {
            "Use a valid relative path or file name glob." to true
        } catch (error: ScopeRefusal) {
            error.message.orEmpty() to true
        } catch (_: IOException) {
            "The requested files could not be read in this Assignment's directory." to true
        }
    }

    private fun <T> inRoot(block: (SecureDirectoryStream<Path>) -> T): T =
        Files.newDirectoryStream(root.root).use { stream ->
            val secure = stream as? SecureDirectoryStream<Path> ?: throw IOException("Secure directory access unavailable")
            inside(secure, root, 0, block)
        }

    private fun <T> inside(directory: SecureDirectoryStream<Path>, path: Path, index: Int, block: (SecureDirectoryStream<Path>) -> T): T {
        if (index == path.nameCount) return block(directory)
        return directory.newDirectoryStream(path.getName(index), NOFOLLOW_LINKS).use { inside(it, path, index + 1, block) }
    }

    private fun read(directory: SecureDirectoryStream<Path>, argument: String): String {
        val path = Path.of(argument)
        if (path.isAbsolute || path.any { it.toString() in setOf(".", "..", "") } || !visible(path))
            throw ScopeRefusal("This path is outside the Assignment's readable files.")
        val parents = path.parent
        return if (parents == null) contents(directory, path)
        else inside(directory, parents, 0) { contents(it, path.fileName) }
    }

    private fun visible(path: Path): Boolean = path.none { it.toString().startsWith(".") || it.toString() in PRIVATE_NAMES } &&
        path.getName(0).toString() !in INTERNAL_FOLDERS && protected.none { root.resolve(path).startsWith(it) }

    private fun attributes(directory: SecureDirectoryStream<Path>, file: Path): BasicFileAttributes =
        directory.getFileAttributeView(file, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()

    private fun contents(directory: SecureDirectoryStream<Path>, file: Path): String {
        val attrs = attributes(directory, file)
        if (!attrs.isRegularFile || attrs.size() > MAX_BYTES)
            throw ScopeRefusal("Only regular text files up to 64 KiB are readable.")
        return directory.newByteChannel(file, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            val buffer = ByteBuffer.allocate(MAX_BYTES + 1)
            while (buffer.hasRemaining() && channel.read(buffer) != -1) Unit
            if (buffer.position() > MAX_BYTES) throw ScopeRefusal("Only regular text files up to 64 KiB are readable.")
            buffer.flip()
            Charsets.UTF_8.newDecoder().decode(buffer).toString()
        }
    }

    private fun search(
        directory: SecureDirectoryStream<Path>, match: (Path, SecureDirectoryStream<Path>, Path) -> Boolean,
    ): String {
        val matches = mutableListOf<String>()
        var remaining = 2_000
        fun visit(parent: SecureDirectoryStream<Path>, folder: Path, depth: Int) {
            for (entry in parent) {
                if (remaining-- <= 0 || matches.size == 50) break
                val file = entry.fileName
                val path = folder.resolve(file)
                if (!visible(path)) continue
                try {
                    val attrs = attributes(parent, file)
                    if (attrs.isDirectory && depth < 12) {
                        parent.newDirectoryStream(file, NOFOLLOW_LINKS).use { visit(it, path, depth + 1) }
                    }
                    if (attrs.isRegularFile && match(path, parent, file)) matches += path.toString()
                } catch (_: IOException) {
                    // A changing or unreadable entry contributes no results.
                }
            }
        }
        visit(directory, Path.of(""), 0)
        return (matches.sorted() + listOfNotNull("Search limit reached.".takeIf { remaining <= 0 || matches.size == 50 }))
            .joinToString("\n").ifEmpty { "No matching files." }
    }

    private class ScopeRefusal(message: String) : RuntimeException(message)

    private companion object {
        const val MAX_BYTES = 64 * 1024
        val PRIVATE_NAMES = setOf("secrets.yaml", "safe.yaml", "settings.yaml")
        val INTERNAL_FOLDERS = setOf("tasks", "instances")
    }
}
