package com.tera.tera

/**
 * A view that imports macros of the view being analysed: its [name] (for messages), [text], the data it gets
 * ([context]) and the strings in its `import`/`from` tags that name the analysed view ([paths]).
 */
class TeraMacroCaller(
    val name: String,
    val text: String,
    val context: TeraContextResult?,
    val paths: Set<String>,
    val file: com.intellij.openapi.vfs.VirtualFile? = null,
)

/**
 * Types of the names a Laravel view binds itself, which MiniJinja leaves untyped: macro parameters (from what the calls
 * in this view and in the views that import it pass), `for` loop variables (an element of what they loop over) and
 * `{% set x = .. %}`. A name is looked up in the macro it is used in, then at the top level of the view.
 */
object TeraMiniJinjaTypes {

    /** The typed names, and [html]: the names whose call renders HTML (macros, `alias.` of an imported macro file). */
    class Types(private val fields: Map<Pair<String?, String>, TeraField>, val html: Set<String> = emptySet()) {
        fun of(macro: String?, name: String): TeraField? = fields[macro to name] ?: fields[null to name]
    }

    private fun isOp(t: TeraTok?, s: String) = t != null && t.type == TeraTokenTypes.OPERATOR && t.text == s
    private fun isIdent(t: TeraTok?) = t != null && t.type == TeraTokenTypes.IDENTIFIER

    /** For each block, the macro it is in (the `{% macro %}` tag itself included), or null at the top level. */
    fun scopes(blocks: List<TeraBlock>): List<String?> {
        var current: String? = null
        return blocks.map { b ->
            val first = b.tokens.firstOrNull()?.text.takeIf { b.kind == '%' }
            when (first) {
                "macro" -> { current = TeraSymbolScanner.macroOf(b.tokens)?.name; current }
                "endmacro" -> current.also { current = null }
                else -> current
            }
        }
    }

    /** A call of a macro: which one, the macro it is made from, its arguments and a short text for documentation. */
    private class Call(val macro: String, val scope: String?, val args: List<List<TeraTok>>, val label: String)

    /** Calls in [blocks] whose callee [target] maps to a macro name of the analysed view (null: not one of them). */
    private fun calls(blocks: List<TeraBlock>, where: String?, target: (List<TeraTok>, Int) -> String?): List<Call> {
        val scopes = scopes(blocks)
        val out = mutableListOf<Call>()
        for ((bi, b) in blocks.withIndex()) {
            val t = b.tokens
            for (j in t.indices) {
                if (!isIdent(t[j]) || !isOp(t.getOrNull(j + 1), "(")) continue
                if (b.kind == '%' && t[0].text == "macro" && j == 1) continue
                val macro = target(t, j) ?: continue
                val args = TeraSymbolScanner.splitArgs(t, j + 1)
                val end = if (args.closeIndex >= 0) args.closeIndex else t.size - 1
                val start = if (isOp(t.getOrNull(j - 1), ".")) j - 2 else j
                val text = t.subList(start, end + 1).joinToString("") { if (it.text == ",") ", " else it.text }
                out.add(Call(macro, scopes[bi], args.groups, "`$text`" + (where?.let { " in $it" } ?: "")))
            }
        }
        return out
    }

    /** What the arguments of [call] pass for the parameter [index] named [name] of its macro. */
    private fun argument(call: Call, index: Int, name: String): List<TeraTok>? {
        call.args.firstOrNull { isIdent(it.firstOrNull()) && it.firstOrNull()?.text == name && isOp(it.getOrNull(1), "=") }?.let { return it.drop(2) }
        val positional = call.args.filterNot { isIdent(it.firstOrNull()) && isOp(it.getOrNull(1), "=") }
        return positional.getOrNull(index)
    }

    fun infer(text: String, context: TeraContextResult?, callers: List<TeraMacroCaller>): Types =
        infer(TeraMiniJinjaAnalysis.liveBlocks(text), context, callers)

    fun infer(blocks: List<TeraBlock>, context: TeraContextResult?, callers: List<TeraMacroCaller>): Types {
        val macros = TeraSymbolScanner.symbols(blocks).macros
        val names = macros.map { it.name }.toSet()
        val html = names + TeraMiniJinjaAnalysis.fromImportedNames(blocks) + TeraMiniJinjaAnalysis.aliases(blocks).keys.map { "$it." }
        val local = calls(blocks, null) { t, j -> t[j].text.takeIf { it in names && !isOp(t.getOrNull(j - 1), ".") } }
        // A caller's own names are typed once, without its callers: a view rarely passes a macro's own parameter on.
        val remote = callers.flatMap { caller ->
            val callerBlocks = TeraMiniJinjaAnalysis.liveBlocks(caller.text)
            val froms = callerBlocks.filter { it.kind == '%' && it.tokens.firstOrNull()?.text == "from" }.flatMap { b ->
                val path = b.tokens.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING }?.let { TeraSymbolScanner.unquote(it.text) }
                if (path !in caller.paths) emptyList() else TeraMiniJinjaAnalysis.importedNames(b.tokens).map { (n, bound) -> bound.text to n.text }
            }.toMap()
            val aliases = TeraMiniJinjaAnalysis.aliases(callerBlocks).filterValues { it in caller.paths }.keys
            val found = calls(callerBlocks, caller.name) { t, j ->
                when {
                    isOp(t.getOrNull(j - 1), ".") -> t[j].text.takeIf { t.getOrNull(j - 2)?.text in aliases && !isOp(t.getOrNull(j - 3), ".") && it in names }
                    else -> froms[t[j].text]?.takeIf { it in names }
                }
            }
            val callerTypes = infer(callerBlocks, caller.context, emptyList())
            found.map { it to { tokens: List<TeraTok> -> typeOf(tokens, it.scope, callerTypes, caller.context) } }
        }

        var fields: Map<Pair<String?, String>, TeraField> = emptyMap()
        repeat(MAX_ROUNDS) {
            val next = linkedMapOf<Pair<String?, String>, TeraField>()
            val current = Types(fields, html)
            for (m in macros) {
                m.params.forEachIndexed { k, p ->
                    var found: TeraField? = null
                    val sources = mutableListOf<String>()
                    for (c in local.filter { it.macro == m.name }) {
                        val arg = argument(c, k, p.name) ?: continue
                        sources.add(c.label)
                        if (found == null) typeOf(arg, c.scope, current, context)?.takeIf { it.type != TeraType.Unknown }?.let { found = it }
                    }
                    for ((c, type) in remote.filter { it.first.macro == m.name }) {
                        val arg = argument(c, k, p.name) ?: continue
                        sources.add(c.label)
                        if (found == null) type(arg)?.takeIf { it.type != TeraType.Unknown }?.let { found = it }
                    }
                    val doc = "Parameter of macro `${m.name}`." + when {
                        sources.isEmpty() -> " No call passes it."
                        found == null -> " No call passes a known type: " + sources.take(MAX_SOURCES).joinToString(", ") + "."
                        else -> " Type from " + sources.take(MAX_SOURCES).joinToString(", ") + "."
                    }
                    next[m.name to p.name] = TeraField(p.name, found?.type ?: TeraType.Unknown, found?.rustType, doc)
                }
            }
            val scopes = scopes(blocks)
            for ((bi, b) in blocks.withIndex()) {
                if (b.kind != '%') continue
                val t = b.tokens
                val scope = scopes[bi]
                val sofar = Types(fields + next, html)
                when (t.firstOrNull()?.text) {
                    "for" -> {
                        val inAt = t.indexOfFirst { it.text == "in" && it.type != TeraTokenTypes.STRING }
                        if (inAt != 2 || !isIdent(t.getOrNull(1))) continue
                        val iterable = t.subList(inAt + 1, t.size).takeWhile { !(it.text == "if" || it.text == "recursive") }
                        val of = typeOf(iterable, scope, sofar, context)
                        val element = of?.let(::elementOf)
                        val name = t[1].text
                        next[scope to name] = TeraField(name, element?.type ?: TeraType.Unknown, element?.rustType,
                            "Loop variable: each element of `${iterable.joinToString("") { it.text }}`.")
                    }
                    "set" -> {
                        val eq = t.indexOfFirst { isOp(it, "=") }
                        if (eq == 4 && isIdent(t.getOrNull(1)) && isOp(t[2], ".") && isIdent(t[3])) {
                            // `{% set ns.links = .. %}`: the attribute of a namespace takes the type of what is set.
                            val key = (if ((scope to t[1].text) in next) scope else null) to t[1].text
                            val ns = next[key] ?: continue
                            val struct = ns.type as? TeraType.Struct ?: continue
                            val value = typeOf(t.subList(eq + 1, t.size), scope, sofar, context) ?: continue
                            val field = attribute(t[3].text, value)
                            next[key] = TeraField(ns.name, TeraType.Struct(struct.name, struct.fields.filter { it.name != field.name } + field), ns.rustType, ns.doc)
                            continue
                        }
                        if (eq != 2 || !isIdent(t.getOrNull(1))) continue
                        val value = t.subList(eq + 1, t.size)
                        val name = t[1].text
                        val type = typeOf(value, scope, sofar, context)
                        val doc = if (type?.type is TeraType.Struct && (type.type as TeraType.Struct).name == "namespace") NAMESPACE_DOC else "Set in this view."
                        next[scope to name] = TeraField(name, type?.type ?: TeraType.Unknown, type?.rustType, doc)
                    }
                }
            }
            if (same(fields, next)) return Types(next)
            fields = next
        }
        return Types(fields)
    }

    private const val NAMESPACE_DOC = "A namespace: the one value whose attributes `{% set ns.x = .. %}` can change inside a loop " +
        "and still have afterwards (a plain `{% set %}` in a loop only lasts until the loop ends)."

    /** An attribute of a namespace; one built with `+` is an iterator, which gets a word on how to make it a list. */
    private fun attribute(name: String, value: TeraField): TeraField {
        val doc = if (value.type is TeraType.IteratorOf) "Built with `+`, which joins lazily: this is an iterator, not a list. " +
            "A loop can go over it; where a list is needed, pass `| list`." else "Attribute of a namespace."
        return TeraField(name, value.type, value.rustType, doc)
    }

    private const val MAX_ROUNDS = 8
    private const val MAX_SOURCES = 3

    private fun same(a: Map<Pair<String?, String>, TeraField>, b: Map<Pair<String?, String>, TeraField>) =
        a.keys == b.keys && a.all { (k, v) -> b[k]?.let { sig(it.type) == sig(v.type) && it.rustType == v.rustType && it.doc == v.doc } == true }

    /** [t] with the fields of a namespace spelled out, which [TeraType.display] leaves out. */
    private fun sig(t: TeraType, depth: Int = 0): String = when {
        depth < 2 && t is TeraType.Struct -> t.name + t.fields.joinToString(",", "{", "}") { it.name + ":" + sig(it.type, depth + 1) }
        else -> t.display()
    }

    /**
     * The type of an expression: `name`, `name.field.field` or a view variable; a literal; `[a, b]`; `a + b`;
     * `namespace(k=v)`; a macro call (HTML); and any of these with filters (`| list` makes a list of an iterator, a
     * filter that keeps the elements keeps the type). Null when it is something else.
     */
    fun typeOf(tokens: List<TeraTok>, scope: String?, types: Types, context: TeraContextResult?): TeraField? {
        val t = tokens
        if (t.isEmpty()) return null
        lastTopLevel(t, "|")?.let { bar ->
            val base = typeOf(t.subList(0, bar), scope, types, context)
            val filter = t.getOrNull(bar + 1)?.text ?: return null
            return when {
                filter == "list" -> base?.let(::elementOf)?.let { TeraField("", TeraType.ArrayOf(it.type), it.rustType?.let { r -> "Vec<$r>" }) }
                    ?: TeraField("", TeraType.ArrayOf(TeraType.Unknown), null)
                filter in KEEPS_ELEMENTS -> base
                filter == "safe" -> TeraField("", TeraType.Scalar("html"), null)
                filter in setOf("length", "count") -> TeraField("", TeraType.Scalar("number"), null)
                filter in setOf("join", "string", "upper", "lower", "trim", "title", "capitalize") -> TeraField("", TeraType.Scalar("string"), null)
                else -> null
            }
        }
        lastTopLevel(t, "+")?.let { plus ->
            val left = typeOf(t.subList(0, plus), scope, types, context)?.type
            val right = typeOf(t.subList(plus + 1, t.size), scope, types, context)?.type
            val sequences = listOf(left, right).filter { it is TeraType.ArrayOf || it is TeraType.IteratorOf }
            if (sequences.isNotEmpty()) {
                val element = sequences.map { elementType(it!!) }.firstOrNull { it != TeraType.Unknown } ?: TeraType.Unknown
                return TeraField("", TeraType.IteratorOf(element), null)
            }
            if (left == TeraType.Scalar("string") || right == TeraType.Scalar("string")) return TeraField("", TeraType.Scalar("string"), null)
            return null
        }
        if (t.size == 1) when (t[0].type) {
            TeraTokenTypes.STRING -> return TeraField("", TeraType.Scalar("string"), null)
            TeraTokenTypes.NUMBER -> return TeraField("", TeraType.Scalar("number"), null)
            else -> if (t[0].text in setOf("true", "false")) return TeraField("", TeraType.Scalar("bool"), null)
        }
        if (isOp(t[0], "[") && closes(t, 0) == t.size - 1) {
            val items = TeraSymbolScanner.splitArgs(listOf(TeraTok(TeraTokenTypes.OPERATOR, "(", t[0].range)) + t.subList(1, t.size - 1) +
                TeraTok(TeraTokenTypes.OPERATOR, ")", t.last().range), 0).groups
            val element = items.asSequence().mapNotNull { typeOf(it, scope, types, context)?.type }.firstOrNull { it != TeraType.Unknown }
            return TeraField("", TeraType.ArrayOf(element ?: TeraType.Unknown), null)
        }
        // A call: `name(..)` or `alias.name(..)`.
        val open = when {
            isIdent(t[0]) && isOp(t.getOrNull(1), "(") -> 1
            isIdent(t[0]) && isOp(t.getOrNull(1), ".") && isIdent(t.getOrNull(2)) && isOp(t.getOrNull(3), "(") -> 3
            else -> -1
        }
        if (open > 0 && closes(t, open) == t.size - 1) {
            if (open == 1 && t[0].text == "namespace") {
                val args = TeraSymbolScanner.splitArgs(t, 1).groups.filter { isIdent(it.firstOrNull()) && isOp(it.getOrNull(1), "=") }
                val fields = args.map { a -> typeOf(a.drop(2), scope, types, context).let { TeraField(a[0].text, it?.type ?: TeraType.Unknown, it?.rustType, "Attribute of a namespace.") } }
                return TeraField("", TeraType.Struct("namespace", fields), null)
            }
            val callee = if (open == 1) t[0].text else "${t[0].text}."
            return if (callee in types.html) TeraField("", TeraType.Scalar("html"), null) else null
        }
        // `name.field.field`.
        if (!isIdent(t[0]) || t.size % 2 == 0) return null
        for (k in 1 until t.size step 2) if (!isOp(t[k], ".") || !isIdent(t[k + 1])) return null
        var field = types.of(scope, t[0].text)
            ?: (context?.variables.orEmpty() + TeraMiniJinja.GLOBALS).firstOrNull { it.name == t[0].text }
            ?: return null
        for (k in 2 until t.size step 2) {
            field = (field.type as? TeraType.Struct)?.fields?.firstOrNull { it.name == t[k].text } ?: return null
        }
        return field
    }

    /** Index of the last [op] outside brackets, or null. */
    private fun lastTopLevel(t: List<TeraTok>, op: String): Int? {
        var depth = 0
        var found: Int? = null
        for ((i, tok) in t.withIndex()) {
            if (tok.type != TeraTokenTypes.OPERATOR) continue
            when (tok.text) {
                "(", "[", "{" -> depth++
                ")", "]", "}" -> depth--
                op -> if (depth == 0 && i > 0) found = i
            }
        }
        return found
    }

    /** Index of the bracket that closes the one at [open], or -1. */
    private fun closes(t: List<TeraTok>, open: Int): Int {
        var depth = 0
        for (i in open until t.size) {
            val tok = t[i]
            if (tok.type != TeraTokenTypes.OPERATOR) continue
            if (tok.text in setOf("(", "[", "{")) depth++
            if (tok.text in setOf(")", "]", "}")) { depth--; if (depth == 0) return i }
        }
        return -1
    }

    private fun elementType(t: TeraType): TeraType = when (t) {
        is TeraType.ArrayOf -> t.element
        is TeraType.IteratorOf -> t.element
        else -> TeraType.Unknown
    }

    private val KEEPS_ELEMENTS = setOf("sort", "reverse", "unique")

    private val COLLECTION = Regex("""^&?\s*(?:Vec|VecDeque|HashSet|BTreeSet|IndexSet|LinkedList|BinaryHeap)<(.+)>$""")
    private val SLICE = Regex("""^&?\s*\[(.+?)(?:;\s*\w+)?]$""")

    /** What a `for` loop over [field] gets for each element. */
    fun elementOf(field: TeraField): TeraField? {
        val written = field.rustType?.trim()?.let { r -> (COLLECTION.find(r) ?: SLICE.find(r))?.groupValues?.get(1)?.trim() }
        return when (val type = field.type) {
            is TeraType.ArrayOf -> TeraField(field.name, type.element, written ?: (type.element as? TeraType.Struct)?.name)
            is TeraType.IteratorOf -> TeraField(field.name, type.element, written ?: (type.element as? TeraType.Struct)?.name)
            // A loop over a map gets its keys.
            is TeraType.MapOf -> TeraField(field.name, TeraType.Scalar("string"), null)
            else -> null
        }
    }
}
