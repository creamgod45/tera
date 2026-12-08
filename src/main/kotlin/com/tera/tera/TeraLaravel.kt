package com.tera.tera

import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.impl.FileTypeOverrider
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * [Laravel for Rust](https://laravel.com/rust/docs/templates) applications: where their views are, how a view name
 * (`layouts.app`, `billing::invoice`, `users/index.html`) finds its file, and what the application's Rust code tells
 * the templates (functions it registers with `add_function`, the data handlers pass to `view(..)`, its routes).
 *
 * Everything here reads files as text, so it works with or without a Rust plugin in the IDE.
 */
object TeraLaravel {

    /** The crate of a Laravel for Rust application (or package): its directory, `Cargo.toml` and how it depends on Laravel. */
    class App(val root: VirtualFile, val manifest: VirtualFile, val dependency: String) {
        /** `resources/views`, where `view("users.index")` looks. */
        val views: VirtualFile? get() = root.findFileByRelativePath("resources/views")?.takeIf { it.isDirectory }

        /** A template of this application: an `.html` file under `resources/` or under a namespace's directory. */
        fun isView(file: VirtualFile): Boolean {
            if (file.isDirectory || file.extension != "html" || !root.isValid) return false
            val resources = root.findChild("resources") ?: return false
            return VfsUtilCore.isAncestor(resources, file, true)
        }

        override fun equals(other: Any?) = other is App && other.root == root
        override fun hashCode() = root.hashCode()
    }

    private val DEPENDENCY = Regex("""(?m)^\s*(?:laravel-rust\s*[.=]|\[(?:[\w.\-]+\.)?dependencies\.laravel-rust]|[\w\-]+\s*=\s*\{[^}\n]*package\s*=\s*"laravel-rust")""")

    /** Manifest path → (modification stamp, Laravel dependency or null). Cheap enough for the file type overrider. */
    private val manifests = ConcurrentHashMap<String, Pair<Long, String?>>()

    /** How [manifest] depends on Laravel for Rust (`laravel-rust = "0.1"`), or null. */
    fun dependencyOf(manifest: VirtualFile): String? {
        val stamp = manifest.modificationStamp
        manifests[manifest.path]?.let { (s, dep) -> if (s == stamp) return dep }
        val text = try { VfsUtilCore.loadText(manifest) } catch (e: IOException) { "" }
        val dep = DEPENDENCY.find(text)?.value?.trim()?.removePrefix("[")?.substringBefore('\n')?.take(60)
        manifests[manifest.path] = stamp to dep
        return dep
    }

    /** The nearest crate above [file] that depends on Laravel for Rust. */
    fun appOf(file: VirtualFile): App? {
        if (!file.isValid) return null
        var dir = if (file.isDirectory) file else file.parent
        while (dir != null && dir.isValid) {
            dir.findChild("Cargo.toml")?.takeIf { !it.isDirectory }?.let { manifest ->
                dependencyOf(manifest)?.let { return App(dir!!, manifest, it) }
            }
            dir = dir.parent
        }
        return null
    }

    /** For a mode forced in Settings: the nearest crate, Laravel dependency or not. */
    fun looseApp(file: VirtualFile): App? {
        var dir = file.parent
        while (dir != null) {
            dir.findChild("Cargo.toml")?.takeIf { !it.isDirectory }?.let { return App(dir!!, it, "Settings → Tera") }
            dir = dir.parent
        }
        return null
    }

    // ── view names ───────────────────────────────────────────────────────────

    /** `users.index` → `users/index.html`; a name that already ends in `.html` is a path. */
    fun relativePath(name: String): String? {
        val n = name.trim()
        if (n.isEmpty() || n.startsWith("/") || n.split('/').any { it == ".." }) return null
        if (n.endsWith(".html")) return n
        if (n.split('.').any { it.isEmpty() }) return null
        return n.replace('.', '/') + ".html"
    }

    /** The directories a namespace's views are in: the application's override (`resources/views/vendor/<ns>`) first. */
    fun namespaceDirs(project: Project?, app: App, namespace: String): List<VirtualFile> = buildList {
        app.views?.findFileByRelativePath("vendor/$namespace")?.takeIf { it.isDirectory }?.let(::add)
        if (project != null) index(project).namespaces[namespace].orEmpty().forEach { if (it !in this) add(it) }
    }

    /** The file a view name refers to, read from the view [from] (or any file of the application). */
    fun resolve(project: Project?, app: App, name: String): List<VirtualFile> {
        val ns = name.substringBefore("::", "")
        val rest = name.substringAfter("::")
        val rel = relativePath(rest) ?: return emptyList()
        val dirs = if (ns.isNotEmpty()) namespaceDirs(project, app, ns) else listOfNotNull(app.views)
        return dirs.mapNotNull { it.findFileByRelativePath(rel)?.takeIf { f -> !f.isDirectory } }.distinct()
    }

    fun resolve(from: VirtualFile, name: String): List<VirtualFile> {
        val app = appOf(from) ?: return emptyList()
        val project = com.intellij.openapi.project.ProjectLocator.getInstance().guessProjectForFile(from)
        return resolve(project, app, name)
    }

    /** Where a view would be created: the file [relative] to the existing directory [base] (directories on the way are made). */
    class ViewPlace(val base: VirtualFile, val relative: String) {
        val path: String get() = "${base.path}/$relative"
    }

    /** The place for a view that does not exist yet, or null when the name is not one (or its namespace is unknown). */
    fun placeFor(project: Project?, app: App, name: String): ViewPlace? {
        val ns = name.substringBefore("::", "")
        val relative = relativePath(name.substringAfter("::")) ?: return null
        if (ns.isNotEmpty()) return namespaceDirs(project, app, ns).firstOrNull()?.let { ViewPlace(it, relative) }
        return app.views?.let { ViewPlace(it, relative) } ?: ViewPlace(app.root, "resources/views/$relative")
    }

    /** The name `view(..)` uses for [file]: `layouts.site`, or `ns::name` for a namespace's view. */
    fun nameOf(project: Project?, app: App, file: VirtualFile): String? {
        if (file.extension != "html") return null
        app.views?.let { views ->
            VfsUtilCore.getRelativePath(file, views, '/')?.let { rel ->
                if (rel.startsWith("vendor/")) {
                    val ns = rel.removePrefix("vendor/").substringBefore('/')
                    return "$ns::" + rel.removePrefix("vendor/$ns/").removeSuffix(".html").replace('/', '.')
                }
                return rel.removeSuffix(".html").replace('/', '.')
            }
        }
        if (project != null) for ((ns, dirs) in index(project).namespaces) for (dir in dirs) {
            VfsUtilCore.getRelativePath(file, dir, '/')?.let { return "$ns::" + it.removeSuffix(".html").replace('/', '.') }
        }
        return null
    }

    /** Every view name of [app], for completion. */
    fun viewNames(project: Project?, app: App, limit: Int = 500): List<Pair<String, VirtualFile>> {
        val out = mutableListOf<Pair<String, VirtualFile>>()
        fun walk(dir: VirtualFile, prefix: String) {
            for (child in dir.children.sortedBy { it.name }) {
                if (out.size >= limit) return
                if (child.isDirectory) walk(child, "$prefix${child.name}.")
                else if (child.extension == "html") out.add(prefix + child.nameWithoutExtension to child)
            }
        }
        app.views?.let { views ->
            for (child in views.children.sortedBy { it.name }) {
                if (child.isDirectory && child.name == "vendor") {
                    child.children.filter { it.isDirectory }.forEach { walk(it, "${it.name}::") }
                } else if (child.isDirectory) walk(child, "${child.name}.")
                else if (child.extension == "html") out.add(child.nameWithoutExtension to child)
            }
        }
        if (project != null) for ((ns, dirs) in index(project).namespaces) dirs.forEach { walk(it, "$ns::") }
        return out.distinctBy { it.first }
    }

    // ── what the Rust code says ──────────────────────────────────────────────

    /** A handler a template can link to with `route("posts::show", ..)`. */
    class Route(val name: String, val file: VirtualFile, val offset: Int, val params: List<String>)

    /** Keys of the data a handler passes to a view: `view("showcase", data! { selected => .. }).with_html("x", ..)`. */
    class ViewData(val view: String, val fields: List<TeraField>, val file: VirtualFile, val site: ViewSite? = null)

    /**
     * Where code can be put into a `view("..", ..)` call, as offsets in its file: [callEnd] is just after the closing
     * parenthesis (a `.with_html(..)` goes there), [slot] is the data argument when it is `data! { .. }` or `()`.
     */
    class ViewSite(val callEnd: Int, val slot: Slot?)

    sealed interface Slot {
        /** `data! { .. }`: [close] is the offset of the closing bracket. */
        class Data(val close: Int, val empty: Boolean) : Slot

        /** `()`, which passes nothing. */
        class Nothing(val start: Int, val end: Int) : Slot
    }

    class Index(
        val registered: List<TeraCustomBuiltin>,
        val namespaces: Map<String, List<VirtualFile>>,
        val viewData: List<ViewData>,
        val routes: List<Route>,
        /** Variables shared with every view: `view::share("menu", ..)` in a middleware, `views.share(..)` in `with_views`. */
        val shared: List<TeraField> = emptyList(),
    ) {
        companion object { val EMPTY = Index(emptyList(), emptyMap(), emptyList(), emptyList()) }
    }

    fun index(project: Project): Index = CachedValuesManager.getManager(project).getCachedValue(project) {
        // Also when indexing ends: types of shared values cannot be read while it runs.
        CachedValueProvider.Result.create(buildIndex(project), PsiModificationTracker.MODIFICATION_COUNT,
            com.intellij.openapi.project.DumbService.getInstance(project).modificationTracker)
    }

    /** A PSI leaf longer than this is not a precise place to open (plain text is one leaf for the whole file). */
    private const val MAX_LEAF = 200

    private val REGISTER = Regex("""\.add_(function|filter|test)\(\s*"([A-Za-z_]\w*)"\s*,\s*""")
    private val NAMESPACE = Regex("""\.namespace\(\s*"([\w\-]+)"\s*,\s*(?:(?:laravel::)?embed!\(\s*)?"([^"]+)"""")
    private val VIEW_CALL = Regex("""\bview\(\s*"([^"]+)"\s*,\s*""")
    private val SHARE = Regex("""(?:\bview::share|\.share)\(\s*"([A-Za-z_]\w*)"\s*,""")
    private val WITH_HTML = Regex("""\.with_html\(\s*"([A-Za-z_]\w*)"""")
    private val HANDLER_FN = Regex("""(?m)^\s*pub\s+(?:async\s+)?fn\s+([a-z_]\w*)\s*(?:<[^>]*>)?\(([^)]*)\)""")

    private fun buildIndex(project: Project): Index {
        val sources = TeraFiles.projectFiles(project, "rs").filter { "/target/" !in it.path && appOf(it) != null }
        if (sources.isEmpty()) return Index.EMPTY
        val registered = mutableListOf<TeraCustomBuiltin>()
        val namespaces = linkedMapOf<String, MutableList<VirtualFile>>()
        val viewData = mutableListOf<ViewData>()
        val routes = mutableListOf<Route>()
        val shared = linkedMapOf<String, TeraField>()
        val psi = PsiManager.getInstance(project)
        for (file in sources) {
            val text = TeraFiles.textOf(file)
            if (text.isEmpty()) continue
            val app = appOf(file) ?: continue
            for (m in REGISTER.findAll(text)) {
                val kind = m.groupValues[1]
                val name = m.groupValues[2]
                val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                val (def, at) = registeredDef(kind, name, text, m.range.last + 1, "${file.name}:$line")
                val target = psi.findFile(file)?.findElementAt(at ?: m.range.first)
                registered.add(TeraCustomBuiltin(kind, def, target))
            }
            for (m in NAMESPACE.findAll(text)) {
                val dir = m.groupValues[2]
                val embedded = m.value.contains("embed!")
                // `embed!` paths are relative to the crate that embeds them; a directory to the application's base path.
                val base = if (embedded) crateRoot(file) ?: app.root else app.root
                base.findFileByRelativePath(dir)?.takeIf { it.isDirectory }?.let { namespaces.getOrPut(m.groupValues[1]) { mutableListOf() }.add(it) }
            }
            val rustFile by lazy { psi.findFile(file) }
            for (m in SHARE.findAll(text)) {
                val k = m.groupValues[1]
                val rust = rustFile
                val at = m.groups[1]!!.range.first
                val target = rust?.let { r -> r.findElementAt(at)?.takeIf { it.textLength <= MAX_LEAF } ?: TeraRustLocation(r, at, k) }
                val value = (m.range.last + 1 until text.length).firstOrNull { !text[it].isWhitespace() }
                val typed = if (rust != null && value != null && k !in shared) TeraContexts.expressionType(rust, value) else null
                shared.putIfAbsent(k, TeraField(k, typed?.type ?: TeraType.Unknown, typed?.rustType,
                    "shared with every view by `share(\"$k\", ..)` in ${file.name}", target))
            }
            for (m in VIEW_CALL.findAll(text)) {
                // Every place that passes a name is kept, so Go to Declaration can offer them all; the first one is what hover shows.
                val fields = mutableListOf<TeraField>()
                val rest = text.substring(m.range.last + 1).take(4000)
                val statement = rest.substring(0, statementEnd(rest))
                val statementBase = m.range.last + 1
                fun target(offset: Int, label: String): PsiElement? {
                    val rust = rustFile ?: return null
                    // The Rust plugin's own leaf when there is one; else (plain text) a target that opens the file at the offset.
                    return rust.findElementAt(offset)?.takeIf { it.textLength <= MAX_LEAF } ?: TeraRustLocation(rust, offset, label)
                }
                dataKeyEntries(statement).forEach { (k, at) ->
                    fields.add(TeraField(k, TeraType.Unknown, null, "passed by `view(\"${m.groupValues[1]}\", ..)` in ${file.name}", target(statementBase + at, k)))
                }
                fun html(slice: String, base: Int) = WITH_HTML.findAll(slice).forEach {
                    val k = it.groupValues[1]
                    fields.add(TeraField(k, TeraType.Scalar("html"), "Html", "trusted markup passed with `with_html(\"$k\", ..)` in ${file.name}",
                        target(base + it.groups[1]!!.range.first, k)))
                }
                html(statement, statementBase)
                // `let mut page = view(..); if .. { page = page.with_html("x", ..); }`: markup added to the view later on.
                boundVariable(text, m.range.first)?.let { variable ->
                    val afterBase = m.range.last + 1 + statement.length
                    val after = text.substring(afterBase).take(8000)
                    val body = after.substring(0, functionEnd(after))
                    val use = Regex("""\b${Regex.escape(variable)}\b\s*(?:=\s*${Regex.escape(variable)}\b\s*)?\.with_html\(""")
                    for (u in use.findAll(body)) {
                        val slice = body.substring(u.range.first)
                        html(slice.substring(0, statementEnd(slice, startDepth = 0)), afterBase + u.range.first)
                    }
                }
                viewData.add(ViewData(m.groupValues[1], fields, file, siteOf(text, m)))
            }
            handlersDir(app)?.let { dir ->
                val rel = VfsUtilCore.getRelativePath(file, dir, '/') ?: return@let
                val module = rel.removeSuffix(".rs").removeSuffix("/mod").removeSuffix("mod").trimEnd('/').replace('/', ':').replace(":", "::")
                for (h in HANDLER_FN.findAll(text)) {
                    val name = if (module.isEmpty()) h.groupValues[1] else "$module::${h.groupValues[1]}"
                    routes.add(Route(name, file, h.range.first + h.value.indexOf("fn ") + 3, emptyList()))
                }
            }
        }
        return Index(registered, namespaces, viewData, routes, shared.values.toList())
    }

    private fun handlersDir(app: App): VirtualFile? = app.root.findFileByRelativePath("src/http/handlers")?.takeIf { it.isDirectory }

    private fun crateRoot(file: VirtualFile): VirtualFile? {
        var dir = file.parent
        while (dir != null) {
            if (dir.findChild("Cargo.toml") != null) return dir
            dir = dir.parent
        }
        return null
    }

    /** The offset of the bracket that closes the one at [open], skipping strings; -1 when it is not closed. */
    internal fun matchingClose(text: String, open: Int): Int {
        var depth = 0
        var i = open
        var inString = false
        while (i < text.length) {
            val c = text[i]
            when {
                inString -> if (c == '\\') i++ else if (c == '"') inString = false
                c == '"' -> inString = true
                c == '(' || c == '{' || c == '[' -> depth++
                c == ')' || c == '}' || c == ']' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        return -1
    }

    /** Where code can be inserted into the `view(` call matched by [m] (see [ViewSite]); null when its end is not found. */
    private fun siteOf(text: String, m: MatchResult): ViewSite? {
        val close = matchingClose(text, m.range.first + "view".length).takeIf { it >= 0 } ?: return null
        val argument = m.range.last + 1
        val slot: Slot? = when {
            text.startsWith("()", argument) -> Slot.Nothing(argument, argument + 2)
            text.startsWith("data!", argument) -> {
                val open = text.indexOfAny(charArrayOf('{', '(', '['), argument).takeIf { it in argument..close }
                val end = open?.let { matchingClose(text, it) }?.takeIf { it in 0..close }
                if (open != null && end != null) Slot.Data(end, text.substring(open + 1, end).isBlank()) else null
            }
            else -> null
        }
        return ViewSite(close + 1, slot)
    }

    /** The variable `let mut page = view(..)` or `page = view(..)` binds, for the `view(` at [at]; null when it is not bound. */
    internal fun boundVariable(text: String, at: Int): String? {
        val lineStart = text.lastIndexOf('\n', at - 1) + 1
        return Regex("""(?:let\s+(?:mut\s+)?)?([a-z_]\w*)\s*(?::\s*[\w:<>]+\s*)?=\s*$""").find(text.substring(lineStart, at))?.groupValues?.get(1)
    }

    /** Where the function whose body starts [text] ends: the next closing brace in the first column, else the end. */
    internal fun functionEnd(text: String): Int = Regex("""\n\}""").find(text)?.range?.first ?: text.length

    /**
     * Where the statement around a `view(` call ends, [text] starting inside its parentheses: the first `;`, an unmatched
     * closing bracket, or a line break not followed by a `.method(..)` chain.
     */
    private fun statementEnd(text: String, startDepth: Int = 1): Int {
        var depth = startDepth
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            when {
                inString -> if (c == '\\') i++ else if (c == '"') inString = false
                c == '"' -> inString = true
                c == '(' || c == '{' || c == '[' -> depth++
                c == ')' || c == '}' || c == ']' -> { depth--; if (depth < 0) return i }
                c == ';' && depth == 0 -> return i
                c == '\n' && depth == 0 && text.substring(i).trimStart().let { !it.startsWith(".") } -> return i
            }
            i++
        }
        return text.length
    }

    /** The keys of the first `data! { a => .., b, c => .. }` in [statement]. */
    internal fun dataKeys(statement: String): List<String> = dataKeyEntries(statement).map { it.first }

    /** The keys of the first `data! { .. }` in [statement], each with its offset in [statement]. */
    internal fun dataKeyEntries(statement: String): List<Pair<String, Int>> {
        val start = statement.indexOf("data!").takeIf { it >= 0 } ?: return emptyList()
        val open = statement.indexOfAny(charArrayOf('{', '(', '['), start).takeIf { it >= 0 } ?: return emptyList()
        val keys = mutableListOf<Pair<String, Int>>()
        var depth = 0
        var segment = StringBuilder()
        var segmentStart = open + 1
        var inString = false
        fun flush(next: Int) {
            val raw = segment.toString()
            segment = StringBuilder()
            val key = raw.substringBefore("=>").trim()
            if (Regex("""[A-Za-z_]\w*""").matches(key)) keys.add(key to segmentStart + (raw.length - raw.trimStart().length))
            segmentStart = next
        }
        var i = open + 1
        while (i < statement.length) {
            val c = statement[i]
            if (inString) {
                segment.append(c)
                when {
                    // An escape keeps the character after it, so `\"` does not end the string.
                    c == '\\' -> { statement.getOrNull(i + 1)?.let(segment::append); i++ }
                    c == '"' -> inString = false
                }
                i++
                continue
            }
            when (c) {
                '"' -> { inString = true; segment.append(c) }
                '(', '{', '[' -> { depth++; segment.append(c) }
                ')', '}', ']' -> { if (depth == 0) { flush(i + 1); return keys }; depth--; segment.append(c) }
                ',' -> if (depth == 0) flush(i + 1) else segment.append(c)
                else -> segment.append(c)
            }
            i++
        }
        return keys
    }

    // ── functions registered with add_function / add_filter / add_test ───────

    private val DOC_SIGNATURE = Regex("""`([A-Za-z_]\w*)\(([^`]*)\)`""")

    /**
     * The definition of a function registered at [argStart] (just after `add_function("name", `): the function it names
     * (`badge`, `filters::money`) is read for its doc comment and parameters, a closure for its parameters.
     */
    private fun registeredDef(kind: String, name: String, text: String, argStart: Int, source: String): Pair<BuiltinDef, Int?> {
        val arg = text.substring(argStart).take(400)
        if (arg.startsWith("|") || arg.startsWith("move")) {
            val params = arg.removePrefix("move").trimStart().removePrefix("|").substringBefore('|')
            return BuiltinDef(name, "registered in $source", rustParams(params, kind), positional = true, source = source) to null
        }
        val ident = Regex("""^(?:[\w]+::)*([A-Za-z_]\w*)""").find(arg)?.groupValues?.get(1)
            ?: return BuiltinDef(name, "registered in $source", source = source) to null
        val fn = Regex("""(?m)^([ \t]*(?:///[^\n]*\n[ \t]*)*)(?:#\[[^\n]*\n[ \t]*)*(?:pub(?:\([^)]*\))?\s+)?fn\s+${Regex.escape(ident)}\s*(?:<[^>]*>)?\(([^)]*)\)""")
            .find(text) ?: return BuiltinDef(name, "registered in $source", source = source) to null
        val doc = fn.groupValues[1].lines().map { it.trim() }.filter { it.startsWith("///") }
            .joinToString("\n") { it.removePrefix("///").removePrefix(" ") }.trim()
        val fnOffset = fn.range.first + fn.value.indexOf("fn ") + 3
        val fromDoc = DOC_SIGNATURE.find(doc)?.takeIf { it.groupValues[1] == name }?.let { docParams(it.groupValues[2]) }
        val body = text.indexOf('{', fn.range.last).takeIf { it >= 0 }?.let { open ->
            matchingClose(text, open).takeIf { it > open }?.let { text.substring(open, it + 1) }
        }.orEmpty()
        val types = argumentTypes(fn.groupValues[2], body)
        val params = (fromDoc ?: rustParams(fn.groupValues[2], kind)).map { p ->
            types[p.name]?.let { BuiltinParam(p.name, p.required, p.default, p.doc, it, p.keyword) } ?: p
        }
        val summary = doc.lines().firstOrNull { it.isNotBlank() && !DOC_SIGNATURE.matches(it.trim()) }?.trim()
        return BuiltinDef(
            name, summary?.removeSuffix(".") ?: "registered in $source", params,
            positional = true, source = source, details = doc.ifBlank { null },
        ) to fnOffset
    }

    /** `label, color=, size=, attrs={}` → `label` required, the rest keyword arguments. */
    private fun docParams(list: String): List<BuiltinParam> = splitTop(list).mapNotNull { raw ->
        val p = raw.trim()
        if (p.isEmpty() || p == "..") return@mapNotNull null
        val name = p.substringBefore('=').trim().removePrefix("*")
        if (!Regex("""[A-Za-z_]\w*""").matches(name)) return@mapNotNull null
        if ('=' in p) BuiltinParam(name, false, p.substringAfter('=').trim().ifEmpty { null }, "", keyword = true)
        else BuiltinParam(name, true, null, "", keyword = false)
    }

    private val KWARG = Regex("""(?:Some\(\s*(\w+)\s*\)\s*=\s*|let\s+(?:mut\s+)?(\w+)\s*(?::[^=]+)?=\s*)?kwargs\s*\.\s*get::<(.+?)>\(\s*"(\w+)"\s*\)""")

    /** Helpers of cg-component's `jinja.rs` that say more about an argument than its Rust type does. */
    private val HELPERS = mapOf("html_seq" to "list<html>", "string_seq" to "list<str>", "seq_items" to "list", "content" to "str | html", "attributes" to "map")

    /**
     * What a template passes for each argument of a registered function: from the Rust type of a parameter
     * (`url: &str`) or of `kwargs.get::<Option<&str>>("color")`, refined by the helper it goes to (`html_seq(&items)`).
     */
    private fun argumentTypes(params: String, body: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        fun refined(binding: String?, rust: String): String? {
            if (binding != null) HELPERS.entries.firstOrNull { (helper, _) -> Regex("""\b$helper\(\s*&?\s*${Regex.escape(binding)}\b""").containsMatchIn(body) }?.let { return it.value }
            return templateType(rust)
        }
        for (raw in splitTop(params)) {
            val name = raw.substringBefore(':').trim().removePrefix("mut ").trim().trimStart('_')
            val rust = raw.substringAfter(':', "").trim()
            if (name.isEmpty() || rust.isEmpty() || "Kwargs" in rust || "State" in rust) continue
            refined(name, rust)?.let { out[name] = it }
        }
        for (m in KWARG.findAll(body)) {
            val binding = m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { null }
            val name = m.groupValues[4]
            // `attributes(kwargs.get::<Option<Value>>("attrs")?)`: the value goes straight into the helper.
            val direct = HELPERS.entries.firstOrNull { (helper, _) -> body.substring(0, m.range.first).trimEnd().endsWith("$helper(") }?.value
            (direct ?: refined(binding, m.groupValues[3]))?.let { out.putIfAbsent(name, it) }
        }
        return out
    }

    /** `Option<&str>` → `str`, `bool` → `bool`, `Value` → `any`: a Rust argument type as a template sees it. */
    private fun templateType(rust: String): String? {
        var t = rust.trim()
        while (true) {
            t = when {
                t.startsWith("Option<") && t.endsWith(">") -> t.removePrefix("Option<").removeSuffix(">").trim()
                t.startsWith("&") -> t.removePrefix("&").removePrefix("'_").removePrefix("mut ").trim()
                else -> break
            }
        }
        return when {
            t == "str" || t == "String" || t.startsWith("Cow<") -> "str"
            t == "bool" -> "bool"
            Regex("""[iu](8|16|32|64|128|size)|f32|f64""").matches(t) -> "number"
            t == "Value" -> "any"
            t.startsWith("Vec<") -> templateType(t.removePrefix("Vec<").removeSuffix(">"))?.let { "list<$it>" } ?: "list"
            else -> null
        }
    }

    /** Parameters of a Rust function or closure, without what MiniJinja passes itself (`&State`, `Kwargs`). */
    private fun rustParams(list: String, kind: String): List<BuiltinParam> {
        val params = splitTop(list).mapNotNull { raw ->
            val p = raw.trim()
            val name = p.substringBefore(':').trim().removePrefix("mut ").trim()
            val type = p.substringAfter(':', "").trim()
            when {
                name.isEmpty() || name == "self" || name == "&self" -> null
                type.contains("State") || type.contains("Kwargs") -> null
                type.startsWith("Rest<") -> BuiltinParam("${name.trimStart('_')}…", false, null, "any number of arguments ($type)")
                else -> BuiltinParam(name.trimStart('_'), !type.startsWith("Option<"), null, type.ifEmpty { "argument" })
            }
        }
        // A filter's or test's first argument is the value it is applied to.
        return if (kind == "function") params else params.drop(1)
    }

    private fun splitTop(list: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        val cur = StringBuilder()
        for (c in list) {
            when (c) {
                '<', '(', '[', '{' -> { depth++; cur.append(c) }
                '>', ')', ']', '}' -> { depth--; cur.append(c) }
                ',' -> if (depth == 0) { out.add(cur.toString()); cur.clear() } else cur.append(c)
                else -> cur.append(c)
            }
        }
        if (cur.isNotBlank()) out.add(cur.toString())
        return out
    }

    // ── variables of a view ──────────────────────────────────────────────────

    /** What the handlers pass to the view [file] (by its name), as an incomplete context. */
    fun viewData(project: Project, app: App, file: VirtualFile): List<ViewData> {
        val name = nameOf(project, app, file) ?: return emptyList()
        return index(project).viewData.filter { it.view == name || it.view == name.replace('.', '/') + ".html" }
    }

    fun viewContext(project: Project, app: App, file: VirtualFile): TeraContextResult? {
        val data = viewData(project, app, file)
        val shared = index(project).shared
        if (data.isEmpty() && shared.isEmpty()) return null
        val byName = linkedMapOf<String, TeraField>()
        data.forEach { d -> d.fields.forEach { byName.putIfAbsent(it.name, it) } }
        shared.forEach { byName.putIfAbsent(it.name, it) }
        return TeraContextResult(byName.values.toList(), complete = false, sources = (data.map { it.file.name } + shared.mapNotNull { it.target?.containingFile?.name }).distinct())
    }
}

/** An `.html` file under `resources/` of a Laravel for Rust crate is a template, so it opens as one. */
class TeraLaravelFileTypeOverrider : FileTypeOverrider {
    override fun getOverriddenFileType(file: VirtualFile): FileType? {
        if (!file.isValid || file.isDirectory || file.extension != "html" || "/resources/" !in file.path) return null
        val app = TeraLaravel.appOf(file) ?: return null
        return if (app.isView(file)) TeraFileType else null
    }
}

/** A place in a Rust file for Go to Declaration to open: [label] at [offset], when the IDE has no finer element for it. */
class TeraRustLocation(private val rustFile: com.intellij.psi.PsiFile, private val offset: Int, private val label: String) :
    com.intellij.psi.impl.FakePsiElement() {
    override fun getParent(): PsiElement = rustFile
    override fun getContainingFile(): com.intellij.psi.PsiFile = rustFile
    override fun getName(): String = label
    override fun getText(): String = label
    override fun getTextOffset(): Int = offset
    override fun getTextRange(): com.intellij.openapi.util.TextRange = com.intellij.openapi.util.TextRange(offset, offset + label.length)
    override fun canNavigate(): Boolean = rustFile.virtualFile != null
    override fun navigate(requestFocus: Boolean) {
        val file = rustFile.virtualFile ?: return
        com.intellij.openapi.fileEditor.OpenFileDescriptor(rustFile.project, file, offset).navigate(requestFocus)
    }
}
