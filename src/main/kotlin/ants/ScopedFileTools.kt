package ants

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** File operations for isolated Assignments. Paths resolve relative to directory handles without following links. */
internal class ScopedFileTools(cwd: Path, workspace: Path, enabled: List<String>, protectedPaths: List<Path>) : McpTools {
    private val roots = mapOf("task" to cwd.toAbsolutePath().normalize(), "run" to workspace.toAbsolutePath().normalize())
    private val writes = documentLimits(enabled, "Write")
    private val edits = documentLimits(enabled, "Edit")
    private val protected = protectedPaths.map { it.toAbsolutePath().normalize() }
    private val operations = listOf(
        Operation("Read", "read_file", "Read a UTF-8 text file.", "path", "Relative file path") { root, dir, value ->
            read(root, dir, value)
        },
        Operation("Glob", "find_files", "Find files by name.", "pattern", "File name glob") { root, dir, value ->
            val glob = FileSystems.getDefault().getPathMatcher("glob:$value")
            search(root, dir) { path, _, _ -> glob.matches(if ('/' in value) path else path.fileName) }
        },
        Operation("Grep", "search_files", "Find files containing literal text.", "text", "Case-sensitive literal text") { root, dir, value ->
            search(root, dir) { _, parent, file -> contains(parent, file, value) }
        },
    ).filter { it.permission in enabled }.associateBy { it.name }

    override val tools = operations.values.map { operation ->
        Mcp.tool(operation.name, operation.description, mapOf(
            operation.argument to operation.hint,
            "root" to mapOf("type" to "string", "enum" to roots.keys.toList(), "description" to "Task directory by default, or the shared Run directory."),
        ), optional = setOf("root"))
    } + listOfNotNull(
        documentTool("create_file", "Create a new document within your Write Limits.", writes),
        documentTool("edit_file", "Replace the text of an existing document within your Edit Limits.", edits),
    )

    init {
        try {
            roots.values.distinct().forEach { root -> inRoot(root) {} }
        } catch (_: IOException) {
            throw AgentLauncher.Failed("Ants cannot enforce file tools in this Task directory. Check its location and filesystem, or deselect the file tools on the Agent.")
        }
    }

    override fun call(name: String, arguments: Map<*, *>): Pair<String, Boolean> {
        if (name in setOf("create_file", "edit_file")) return document(name, arguments)
        val operation = operations[name] ?: return "This tool is unavailable for the Assignment." to true
        val argument = arguments[operation.argument] as? String
        if (arguments.keys.any { it != operation.argument && it != "root" } || argument.isNullOrEmpty() || argument.length > 512)
            return "Supply a non-empty ${operation.argument} of at most 512 characters." to true
        val scope = arguments["root"] ?: "task"
        val root = (scope as? String)?.let(roots::get) ?: return "Choose the task or run root." to true
        return try {
            inRoot(root) { dir -> operation.execute(root, dir, argument) } to false
        } catch (_: IllegalArgumentException) {
            "Use a valid relative path or file name glob." to true
        } catch (error: ScopeRefusal) {
            error.message.orEmpty() to true
        } catch (_: IOException) {
            "The requested files could not be read in this Assignment's directory." to true
        }
    }

    private fun document(name: String, arguments: Map<*, *>): Pair<String, Boolean> {
        val edit = name == "edit_file"
        val limits = if (edit) edits else writes
        if (limits.isEmpty()) return "This tool is unavailable for the Assignment." to true
        val value = arguments["path"] as? String
        val content = arguments["content"] as? String
        if (arguments.keys.any { it !in setOf("path", "content", "root") } || value.isNullOrEmpty() || value.length > 512 ||
            content == null || content.length > MAX_BYTES)
            return "Supply a relative document path and up to 64 KiB of UTF-8 text." to true

        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return "Supply up to 64 KiB of UTF-8 text." to true
        val scope = arguments["root"] ?: "task"
        val root = (scope as? String)?.let(roots::get) ?: return "Choose the task or run root." to true
        return try {
            val path = Path.of(value)
            if (!relative(path) || !visible(root, path) || path.getName(0).toString() == "repos" ||
                limits.none { roots.getValue(it.scope) == root && it.pattern.matches(path) })
                return "This path is outside the Assignment's document Limits." to true
            inRoot(root) { directory ->
                val parent = path.parent
                if (parent == null) change(directory, path, bytes, edit)
                else if (edit) inside(directory, parent, 0) { change(it, path.fileName, bytes, true) }
                else inside(directory, parent, 0, { target, name ->
                    createDirectory(root, directory, target, name)
                }) { change(it, path.fileName, bytes, false) }
            }
            (if (edit) "Updated the document." else "Created the document.") to false
        } catch (_: IllegalArgumentException) {
            "Supply a valid relative document path." to true
        } catch (_: IOException) {
            "The document could not be changed within the Task directory." to true
        } catch (error: ScopeRefusal) {
            error.message.orEmpty() to true
        }
    }

    private fun createDirectory(
        root: Path, directory: SecureDirectoryStream<Path>, target: SecureDirectoryStream<Path>, name: Path,
    ) {
        // SecureDirectoryStream has no mkdir operation. Move a freshly made empty directory through open handles.
        val staging = Files.createTempDirectory(root, ".ants-document-").fileName
        try {
            directory.move(staging, target, name)
        } catch (error: IOException) {
            runCatching { directory.deleteDirectory(staging) }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun change(directory: SecureDirectoryStream<Path>, file: Path, bytes: ByteArray, edit: Boolean) {
        if (edit && !attributes(directory, file).isRegularFile)
            throw ScopeRefusal("Only an existing regular document can be edited.")
        val destination = if (edit) Path.of(".ants-document-${UUID.randomUUID()}") else file
        val channel = directory.newByteChannel(destination, setOf(WRITE, CREATE_NEW, NOFOLLOW_LINKS), PRIVATE_DOCUMENT)
        try {
            channel.use {
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) it.write(buffer)
            }
            // Replacing the directory entry keeps other hard links to the original inode untouched.
            if (edit) directory.move(destination, directory, file)
        } catch (error: IOException) {
            runCatching { directory.deleteFile(destination) }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private class Operation(
        val permission: String, val name: String, val description: String, val argument: String, val hint: String,
        val execute: (Path, SecureDirectoryStream<Path>, String) -> String,
    )

    private fun <T> inRoot(root: Path, block: (SecureDirectoryStream<Path>) -> T): T =
        Files.newDirectoryStream(root.root).use { stream ->
            val secure = stream as? SecureDirectoryStream<Path> ?: throw IOException("Secure directory access unavailable")
            inside(secure, root, 0, block = block)
        }

    private fun <T> inside(
        directory: SecureDirectoryStream<Path>, path: Path, index: Int,
        create: ((SecureDirectoryStream<Path>, Path) -> Unit)? = null, block: (SecureDirectoryStream<Path>) -> T,
    ): T {
        if (index == path.nameCount) return block(directory)
        val name = path.getName(index)
        val child = try {
            directory.newDirectoryStream(name, NOFOLLOW_LINKS)
        } catch (missing: NoSuchFileException) {
            if (create == null) throw missing
            create(directory, name)
            directory.newDirectoryStream(name, NOFOLLOW_LINKS)
        }
        return child.use { inside(it, path, index + 1, create, block) }
    }

    private fun read(root: Path, directory: SecureDirectoryStream<Path>, argument: String): String {
        val path = Path.of(argument)
        if (!relative(path) || !visible(root, path))
            throw ScopeRefusal("This path is outside the Assignment's readable files.")
        val parents = path.parent
        return if (parents == null) contents(directory, path)
        else inside(directory, parents, 0) { contents(it, path.fileName) }
    }

    private fun relative(path: Path) =
        !path.isAbsolute && path.none { it.toString() in setOf(".", "..", "") }

    private fun visible(root: Path, path: Path): Boolean = path.none { it.toString().startsWith(".") || it.toString() in PRIVATE_NAMES } &&
        path.getName(0).toString() !in INTERNAL_FOLDERS && protected.none { root.resolve(path).startsWith(it) }

    private fun attributes(directory: SecureDirectoryStream<Path>, file: Path): BasicFileAttributes =
        directory.getFileAttributeView(file, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()

    private fun contents(directory: SecureDirectoryStream<Path>, file: Path): String {
        val attrs = attributes(directory, file)
        if (!attrs.isRegularFile || attrs.size() > MAX_BYTES)
            throw ScopeRefusal("Only regular text files up to 64 KiB are readable.")
        return directory.newByteChannel(file, setOf(READ, NOFOLLOW_LINKS)).use { channel ->
            val buffer = ByteBuffer.allocate(MAX_BYTES + 1)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) == -1) break
            }
            if (buffer.position() > MAX_BYTES) throw ScopeRefusal("Only regular text files up to 64 KiB are readable.")
            buffer.flip()
            Charsets.UTF_8.newDecoder().decode(buffer).toString()
        }
    }

    private fun contains(directory: SecureDirectoryStream<Path>, file: Path, text: String) = try {
        contents(directory, file).contains(text)
    } catch (_: ScopeRefusal) {
        false
    }

    private fun search(
        root: Path, directory: SecureDirectoryStream<Path>, match: (Path, SecureDirectoryStream<Path>, Path) -> Boolean,
    ): String {
        val matches = mutableListOf<String>()
        var remaining = 2_000
        fun visit(parent: SecureDirectoryStream<Path>, folder: Path, depth: Int) {
            for (entry in parent) {
                if (remaining-- <= 0 || matches.size == 50) break
                val file = entry.fileName
                val path = folder.resolve(file)
                if (!visible(root, path)) continue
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

    private class DocumentLimit(val scope: String, val pattern: PathMatcher)

    companion object {
        fun supports(rule: String) = rule in AgentAccess.READ_TOOLS || documentLimit(rule) != null

        private fun documentLimits(enabled: List<String>, permission: String): List<DocumentLimit> =
            enabled.filter { it.startsWith("$permission(") }.mapNotNull(::documentLimit)

        private fun documentLimit(rule: String): DocumentLimit? {
            if (!rule.endsWith(')') || rule.substringBefore('(') !in setOf("Write", "Edit")) return null
            val target = rule.substringAfter('(', "").dropLast(1)
            val scope = if (target.startsWith('/')) "run" else "task"
            val pattern = target.removePrefix("/").removePrefix("./")
            if (pattern.isBlank() || pattern.startsWith('/') || pattern.startsWith('~') ||
                pattern.split('/').any { it in setOf("", ".", "..") } || '\\' in pattern) return null
            val matcher = runCatching { FileSystems.getDefault().getPathMatcher("glob:$pattern") }.getOrNull() ?: return null
            return DocumentLimit(scope, matcher)
        }

        private fun documentTool(name: String, description: String, limits: List<DocumentLimit>) =
            limits.takeIf { it.isNotEmpty() }?.let {
                Mcp.tool(name, description, mapOf(
                    "path" to "Relative document path",
                    "content" to "Complete UTF-8 document text",
                    "root" to mapOf("type" to "string", "enum" to listOf("task", "run"),
                        "description" to "Task directory by default. Select run for a Limit anchored to the shared Run directory."),
                ), optional = setOf("root"))
            }

        private val PRIVATE_DOCUMENT = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        const val MAX_BYTES = 64 * 1024
        val PRIVATE_NAMES = setOf("secrets.yaml", "safe.yaml", "settings.yaml")
        val INTERNAL_FOLDERS = setOf("tasks", "instances")
    }
}
