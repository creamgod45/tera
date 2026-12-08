package com.tera.tera

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile

/**
 * What the MiniJinja analysis of a Laravel view needs from the IDE, as plain functions so the analysis stays pure text
 * in, results out (and testable without a project).
 */
class TeraMiniJinjaEnv(
    /** Functions, filters and tests the application registers (`add_function` and friends). */
    val custom: List<TeraCustomBuiltin> = emptyList(),
    /** Data handlers pass to this view; never complete, so it only feeds completion and hover. */
    val context: TeraContextResult? = null,
    /** The files a view name refers to; empty when it does not exist, null when that cannot be known. */
    val templates: (String) -> List<Pair<VirtualFile, List<MacroDef>>>? = { null },
    val viewNames: () -> List<String> = { emptyList() },
    val routes: () -> List<TeraLaravel.Route> = { emptyList() },
    val assets: () -> List<String> = { emptyList() },
    /** Where the Rust code passes the variable [name] to this view (`data! { name => .. }`, `.with_html("name", ..)`). */
    val variableTargets: (String) -> List<com.intellij.psi.PsiElement> = { emptyList() },
    /** Where the view [name] would be created, for a quick fix; null when it cannot be (or is not known to be). */
    val viewPlace: (String) -> TeraLaravel.ViewPlace? = { null },
    /** Views that import macros of this view, whose calls give its macro parameters their types. */
    val callers: () -> List<TeraMacroCaller> = { emptyList() },
) {
    fun macrosOf(path: String): List<MacroDef>? = templates(path)?.takeIf { it.isNotEmpty() }?.flatMap { it.second }
}

object TeraMiniJinjaAnalysis {

    private fun isOp(t: TeraTok?, s: String) = t != null && t.type == TeraTokenTypes.OPERATOR && t.text == s
    private fun isWord(t: TeraTok?) = t != null && (t.type == TeraTokenTypes.IDENTIFIER || t.type == TeraTokenTypes.KEYWORD)
    private fun word(t: TeraTok?, s: String) = isWord(t) && t!!.text == s

    // ── names a template binds ───────────────────────────────────────────────

    /** Every name the template binds anywhere: `set`, `for`, `with`, macro names and parameters, imports, `call(..)`. */
    fun boundNames(blocks: List<TeraBlock>): Set<String> {
        val names = mutableSetOf<String>()
        for (b in blocks) {
            if (b.kind != '%') continue
            val t = b.tokens
            when (t.firstOrNull()?.text) {
                "set" -> {
                    val eq = topLevelAssign(t)
                    val upto = if (eq < 0) t.size else eq
                    for (i in 1 until upto) if (t[i].type == TeraTokenTypes.IDENTIFIER && !isOp(t.getOrNull(i - 1), ".")) names.add(t[i].text)
                }
                "for" -> {
                    for (i in 1 until t.size) {
                        if (word(t[i], "in")) break
                        if (t[i].type == TeraTokenTypes.IDENTIFIER) names.add(t[i].text)
                    }
                }
                "with" -> keywordTargets(t, 1).forEach(names::add)
                "macro" -> TeraSymbolScanner.macroOf(t)?.let { m -> names.add(m.name); m.params.forEach { names.add(it.name) } }
                "import" -> t.lastOrNull()?.takeIf { it.type == TeraTokenTypes.IDENTIFIER }?.let { names.add(it.text) }
                "from" -> importedNames(t).forEach { names.add(it.second.text) }
                "call" -> if (isOp(t.getOrNull(1), "(")) {
                    TeraSymbolScanner.splitArgs(t, 1).groups.forEach { g -> g.firstOrNull()?.takeIf { it.type == TeraTokenTypes.IDENTIFIER }?.let { names.add(it.text) } }
                }
            }
        }
        return names
    }

    /** Index of the `=` of `{% set x = .. %}`, or -1 for the block form `{% set x %}`. */
    private fun topLevelAssign(t: List<TeraTok>): Int {
        var depth = 0
        for ((i, tok) in t.withIndex()) {
            if (tok.type != TeraTokenTypes.OPERATOR) continue
            when (tok.text) {
                "(", "[", "{" -> depth++
                ")", "]", "}" -> depth--
                "=" -> if (depth == 0) return i
            }
        }
        return -1
    }

    /** `a = 1, b = 2` from [from]: the names before each top-level `=`. */
    private fun keywordTargets(t: List<TeraTok>, from: Int): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        for (i in from until t.size) {
            val tok = t[i]
            if (tok.type == TeraTokenTypes.OPERATOR) when (tok.text) {
                "(", "[", "{" -> depth++
                ")", "]", "}" -> depth--
                "=" -> if (depth == 0) t.getOrNull(i - 1)?.takeIf { it.type == TeraTokenTypes.IDENTIFIER }?.let { out.add(it.text) }
            }
        }
        return out
    }

    /** `{% from "x" import a, b as c %}` → (imported name, bound token): (a, a), (b, c). */
    fun importedNames(t: List<TeraTok>): List<Pair<TeraTok, TeraTok>> {
        val at = t.indexOfFirst { word(it, "import") }.takeIf { it >= 0 } ?: return emptyList()
        val out = mutableListOf<Pair<TeraTok, TeraTok>>()
        var i = at + 1
        while (i < t.size) {
            val name = t[i]
            if (name.type == TeraTokenTypes.IDENTIFIER && name.text != "with" && name.text != "without" && name.text != "context") {
                if (word(t.getOrNull(i + 1), "as") && t.getOrNull(i + 2)?.type == TeraTokenTypes.IDENTIFIER) {
                    out.add(name to t[i + 2]); i += 3; continue
                }
                out.add(name to name)
            }
            i++
        }
        return out
    }

    /** Import aliases → template path. */
    fun aliases(blocks: List<TeraBlock>): Map<String, String> = blocks.filter { it.kind == '%' && it.tokens.firstOrNull()?.text == "import" }
        .mapNotNull { b ->
            val t = b.tokens
            val path = t.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING } ?: return@mapNotNull null
            val alias = t.lastOrNull()?.takeIf { it.type == TeraTokenTypes.IDENTIFIER && word(t.getOrNull(t.size - 2), "as") } ?: return@mapNotNull null
            alias.text to TeraSymbolScanner.unquote(path.text)
        }.toMap()

    /** The names `from .. import` binds. */
    fun fromImportedNames(blocks: List<TeraBlock>): Set<String> = fromImports(blocks).keys

    /** Names imported with `from` → template path and the name in that template. */
    private fun fromImports(blocks: List<TeraBlock>): Map<String, Pair<String, String>> {
        val out = mutableMapOf<String, Pair<String, String>>()
        for (b in blocks) {
            if (b.kind != '%' || b.tokens.firstOrNull()?.text != "from") continue
            val path = b.tokens.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING }?.let { TeraSymbolScanner.unquote(it.text) } ?: continue
            importedNames(b.tokens).forEach { (name, bound) -> out[bound.text] = path to name.text }
        }
        return out
    }

    /** Blocks outside `{% raw %}` regions (whose content MiniJinja does not parse). */
    fun liveBlocks(text: String): List<TeraBlock> {
        val out = mutableListOf<TeraBlock>()
        var inRaw = false
        for (b in TeraSymbolScanner.scanBlocks(text)) {
            val first = b.tokens.firstOrNull()?.text
            if (inRaw) {
                if (b.kind == '%' && first == "endraw") { inRaw = false; out.add(b) }
                continue
            }
            out.add(b)
            if (b.kind == '%' && first == "raw") inRaw = true
        }
        return out
    }

    // ── checks ───────────────────────────────────────────────────────────────

    fun check(text: String, env: TeraMiniJinjaEnv = TeraMiniJinjaEnv()): List<TeraError> {
        val blocks = liveBlocks(text)
        return structure(text, blocks) + names(blocks, env) + views(blocks, env) + iterators(blocks, env)
    }

    private class Open(val word: String, val range: TextRange)

    /** Tags that open, continue and close blocks, as MiniJinja's parser takes them. */
    fun structure(text: String, blocks: List<TeraBlock>): List<TeraError> {
        val errors = mutableListOf<TeraError>()
        val stack = ArrayDeque<Open>()
        for (b in blocks) {
            val delim = TextRange((b.contentStart - 2).coerceAtLeast(0), b.contentStart)
            if (!b.closed) {
                errors.add(TeraError(if (b.kind == '%') "Unclosed tag: '{%' without '%}'" else "Unclosed expression: '{{' without '}}'", delim, HighlightSeverity.ERROR))
                continue
            }
            if (b.kind != '%') {
                if (b.tokens.isEmpty()) errors.add(TeraError("Empty expression", TextRange(delim.startOffset, b.contentEnd + 2), HighlightSeverity.ERROR))
                continue
            }
            val first = b.tokens.firstOrNull()
            if (first == null) {
                errors.add(TeraError("Empty tag", TextRange(delim.startOffset, b.contentEnd + 2), HighlightSeverity.ERROR))
                continue
            }
            val w = first.text
            when {
                w in TeraMiniJinja.CLOSERS -> {
                    val opener = TeraMiniJinja.CLOSERS.getValue(w)
                    val top = stack.lastOrNull()
                    when {
                        top?.word == opener -> stack.removeLast()
                        stack.any { it.word == opener } -> {
                            errors.add(TeraError("'{% $w %}' closes '{% $opener %}' before '{% ${top!!.word} %}' is closed with '{% ${TeraMiniJinja.BLOCKS[top.word]} %}'", first.range, HighlightSeverity.ERROR))
                            while (stack.isNotEmpty() && stack.last().word != opener) stack.removeLast()
                            stack.removeLastOrNull()
                        }
                        else -> errors.add(TeraError("'{% $w %}' without an opening '{% $opener %}'", first.range, HighlightSeverity.ERROR))
                    }
                }
                w in TeraMiniJinja.MIDDLE -> {
                    val allowed = TeraMiniJinja.MIDDLE.getValue(w)
                    if (stack.lastOrNull()?.word !in allowed) {
                        errors.add(TeraError("'{% $w %}' outside ${allowed.joinToString(" or ") { "'{% $it %}'" }}", first.range, HighlightSeverity.ERROR))
                    }
                }
                w == "set" -> if (topLevelAssign(b.tokens) < 0) stack.addLast(Open(w, first.range))
                w in TeraMiniJinja.BLOCKS -> stack.addLast(Open(w, first.range))
                w == "break" || w == "continue" -> if (stack.none { it.word == "for" }) {
                    errors.add(TeraError("'{% $w %}' outside a '{% for %}' loop", first.range, HighlightSeverity.ERROR))
                }
                w in TeraMiniJinja.INLINE_TAGS -> Unit
                else -> errors.add(TeraError("Unknown tag '$w'", first.range, HighlightSeverity.ERROR))
            }
        }
        for (open in stack) {
            errors.add(TeraError("'{% ${open.word} %}' is not closed with '{% ${TeraMiniJinja.BLOCKS[open.word]} %}'", open.range, HighlightSeverity.ERROR))
        }
        return errors
    }

    private val NOT_CALLS = setOf("caller", "super", "loop", "self", "varargs", "kwargs")

    /** Filters, tests and functions that neither MiniJinja, Laravel, the application nor the template provides. */
    fun names(blocks: List<TeraBlock>, env: TeraMiniJinjaEnv): List<TeraError> {
        val errors = mutableListOf<TeraError>()
        val filters = TeraMiniJinja.byName("filter", env.custom)
        val tests = TeraMiniJinja.byName("test", env.custom)
        val functions = TeraMiniJinja.byName("function", env.custom)
        val bound = boundNames(blocks) + env.context?.variables.orEmpty().map { it.name } + TeraMiniJinja.GLOBALS.map { it.name }
        val aliases = aliases(blocks)
        val froms = fromImports(blocks)
        for (b in blocks) {
            val t = b.tokens
            val first = t.firstOrNull()?.text
            if (b.kind == '%' && first in setOf("endraw", "raw", "import", "extends", "include")) continue
            if (b.kind == '%' && first == "from") {
                val path = t.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING }?.let { TeraSymbolScanner.unquote(it.text) } ?: continue
                val macros = env.macrosOf(path) ?: continue
                for ((name, _) in importedNames(t)) if (macros.none { it.name == name.text }) {
                    errors.add(TeraError("'$path' defines no macro '${name.text}'", name.range, HighlightSeverity.WARNING))
                }
                continue
            }
            for ((i, tok) in t.withIndex()) {
                if (!isWord(tok)) continue
                val prev = t.getOrNull(i - 1)
                when {
                    isOp(prev, "|") || (b.kind == '%' && first == "filter" && i == 1) -> if (tok.text !in filters) {
                        errors.add(TeraError("Unknown filter '${tok.text}': not a MiniJinja or Laravel filter, nor registered with add_filter", tok.range, HighlightSeverity.WARNING))
                    }
                    word(prev, "is") || (word(prev, "not") && word(t.getOrNull(i - 2), "is")) -> if (tok.text !in tests && tok.text != "not") {
                        errors.add(TeraError("Unknown test '${tok.text}': not a MiniJinja test, nor registered with add_test", tok.range, HighlightSeverity.WARNING))
                    }
                    isOp(prev, ".") -> {
                        val owner = t.getOrNull(i - 2)
                        val path = owner?.takeIf { it.type == TeraTokenTypes.IDENTIFIER && !isOp(t.getOrNull(i - 3), ".") }?.let { aliases[it.text] }
                        if (path != null && isOp(t.getOrNull(i + 1), "(")) {
                            val macros = env.macrosOf(path)
                            if (macros != null && macros.none { it.name == tok.text }) {
                                errors.add(TeraError("'$path' defines no macro '${tok.text}'", tok.range, HighlightSeverity.WARNING))
                            }
                        }
                    }
                    isOp(t.getOrNull(i + 1), "(") && tok.type == TeraTokenTypes.IDENTIFIER -> {
                        if (b.kind == '%' && i == 0) continue
                        if (b.kind == '%' && first == "macro" && i == 1) continue
                        val name = tok.text
                        if (name in functions || name in bound || name in froms || name in NOT_CALLS) continue
                        errors.add(TeraError("Unknown function '$name': not a Laravel helper, a MiniJinja function, a macro of this view, nor registered with add_function", tok.range, HighlightSeverity.WARNING))
                    }
                }
            }
        }
        return errors
    }

    /**
     * An iterator (what `a + b` of two lists gives) passed for an argument that takes a list, which MiniJinja refuses
     * when rendering; the fix adds `| list`.
     */
    fun iterators(blocks: List<TeraBlock>, env: TeraMiniJinjaEnv): List<TeraError> {
        val errors = mutableListOf<TeraError>()
        val types by lazy { TeraMiniJinjaTypes.infer(blocks, env.context, env.callers()) }
        val scopes by lazy { TeraMiniJinjaTypes.scopes(blocks) }
        val bound by lazy { boundNames(blocks) }
        for ((bi, b) in blocks.withIndex()) {
            val t = b.tokens
            for (j in t.indices) {
                if (t[j].type != TeraTokenTypes.IDENTIFIER || !isOp(t.getOrNull(j + 1), "(") || isOp(t.getOrNull(j - 1), ".")) continue
                val kind = if (isOp(t.getOrNull(j - 1), "|")) "filter" else "function"
                if (kind == "function" && t[j].text in bound) continue
                val def = TeraMiniJinja.byName(kind, env.custom)[t[j].text] ?: continue
                if (def.params.none { it.type?.startsWith("list") == true }) continue
                val groups = TeraSymbolScanner.splitArgs(t, j + 1).groups
                var position = 0
                for (g in groups) {
                    val named = g.size > 2 && g[0].type == TeraTokenTypes.IDENTIFIER && isOp(g[1], "=")
                    val param = if (named) def.params.firstOrNull { it.name == g[0].text } else def.params.getOrNull(position++)
                    if (param?.type?.startsWith("list") != true) continue
                    val value = if (named) g.drop(2) else g
                    val type = TeraMiniJinjaTypes.typeOf(value, scopes[bi], types, env.context)?.type as? TeraType.IteratorOf ?: continue
                    val range = TextRange(value.first().range.startOffset, value.last().range.endOffset)
                    val text = value.joinToString("") { it.text }
                    errors.add(TeraError(
                        "'$text' is an ${type.display()} (what '+' of two lists gives), but '${param.name}' of ${def.name} takes a ${param.type}: add '| list'",
                        range, HighlightSeverity.WARNING,
                        fixes = listOf(TeraFix("Add '| list'", listOf(TeraEdit(TextRange(range.endOffset, range.endOffset), " | list")))),
                    ))
                }
            }
        }
        return errors
    }

    /** `extends`, `include`, `import` and `from` naming a view that does not exist. */
    fun views(blocks: List<TeraBlock>, env: TeraMiniJinjaEnv): List<TeraError> {
        val errors = mutableListOf<TeraError>()
        for (b in blocks) {
            if (b.kind != '%') continue
            val t = b.tokens
            if (t.firstOrNull()?.text !in setOf("extends", "include", "import", "from")) continue
            val str = t.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING } ?: continue
            if (t.windowed(2).any { word(it[0], "ignore") && word(it[1], "missing") }) continue
            val name = TeraSymbolScanner.unquote(str.text)
            val found = env.templates(name) ?: continue
            if (found.isEmpty()) {
                val where = TeraLaravel.relativePath(name.substringAfter("::"))?.let { " (resources/views/$it)" }.orEmpty()
                val create = env.viewPlace(name)?.let { listOf(TeraCreateViewIntention(name, it)) }.orEmpty()
                errors.add(TeraError("View '$name' not found$where", str.range, HighlightSeverity.ERROR, actions = create))
            }
        }
        return errors
    }

    // ── a variable nobody passes ─────────────────────────────────────────────

    private val NOT_VARIABLES = TeraMiniJinja.EXPRESSION_WORDS + setOf("macro", "endmacro", "block", "endblock", "set", "for", "endfor", "in")

    /**
     * The variable under [offset] that the view uses but nothing defines: not set, looped, imported or a macro of the
     * view, not a global, not passed by a handler. The name of a call (`f(..)`), a filter, a test, a field (`a.b`) and
     * an argument name (`name=`) are not variables.
     */
    fun unknownVariableAt(text: String, offset: Int, env: TeraMiniJinjaEnv): String? {
        val blocks = liveBlocks(text)
        val b = blocks.firstOrNull { offset >= it.contentStart && offset <= it.contentEnd } ?: return null
        val t = b.tokens
        val i = t.indexOfFirst { it.type == TeraTokenTypes.IDENTIFIER && offset in it.range.startOffset..it.range.endOffset }
        if (i < 0) return null
        val tok = t[i]
        val prev = t.getOrNull(i - 1)
        val next = t.getOrNull(i + 1)
        val first = t.firstOrNull()?.text
        if (b.kind == '%' && first in setOf("macro", "import", "from", "extends", "include", "block", "endblock", "endmacro", "raw") && i <= 1) return null
        if (isOp(prev, ".") || isOp(prev, "|") || isOp(next, "(") || isOp(next, "=") || word(prev, "is") ||
            (word(prev, "not") && word(t.getOrNull(i - 2), "is"))) return null
        val name = tok.text
        if (name in NOT_VARIABLES || name in boundNames(blocks)) return null
        if (name in TeraMiniJinja.GLOBALS.map { it.name } || env.context?.variables.orEmpty().any { it.name == name }) return null
        return name
    }

    // ── keyword highlighting ─────────────────────────────────────────────────

    /** Words MiniJinja reads as keywords that Tera's lexer leaves as identifiers (`call`, `with`, `none`, ...). */
    fun extraKeywords(text: String): List<TextRange> {
        val out = mutableListOf<TextRange>()
        for (b in liveBlocks(text)) {
            val t = b.tokens
            t.firstOrNull()?.takeIf { b.kind == '%' && it.type == TeraTokenTypes.IDENTIFIER && it.text in TeraMiniJinja.TAG_WORDS }?.let { out.add(it.range) }
            for ((i, tok) in t.withIndex()) {
                if (tok.type != TeraTokenTypes.IDENTIFIER || isOp(t.getOrNull(i - 1), ".")) continue
                if (tok.text in setOf("none", "None", "True", "False", "caller", "as", "ignore", "missing", "context", "without", "recursive") ||
                    (tok.text == "with" && i > 0) || (tok.text == "if" && i > 0) || (tok.text == "else" && i > 0)) out.add(tok.range)
            }
        }
        return out
    }

    // ── what is under the caret ──────────────────────────────────────────────

    sealed interface Ref {
        val token: TeraTok
        class Builtin(val ref: BuiltinRef) : Ref { override val token get() = ref.token }
        class Variable(override val token: TeraTok, val field: TeraField, val owner: String?) : Ref

        /**
         * A macro, at its definition, an import or a call. [where] is the view that defines it when that is another
         * one; [params] are its parameters, typed when it is a macro of this view.
         */
        class Macro(override val token: TeraTok, val def: MacroDef, val where: String?, val params: List<TeraField>) : Ref

        /**
         * The `name` of `name=` in a call: the parameter of the function, filter or macro [callee] it fills. [type] is
         * what to pass when known; [kind] says how it is passed (HTML, e.g. `optional, default <code>[]</code>, keyword`).
         */
        class Parameter(override val token: TeraTok, val callee: String, val calleeKind: String, val type: String?, val kind: String, val doc: String?) : Ref
    }

    fun refAt(text: String, offset: Int, env: TeraMiniJinjaEnv): Ref? {
        val blocks = liveBlocks(text)
        val bi = blocks.indexOfFirst { offset >= it.contentStart && offset <= it.contentEnd }.takeIf { it >= 0 } ?: return null
        val b = blocks[bi]
        val t = b.tokens
        val i = t.indexOfFirst { isWord(it) && offset in it.range.startOffset..it.range.endOffset }
        if (i < 0) return null
        val tok = t[i]
        val prev = t.getOrNull(i - 1)
        val first = t.firstOrNull()?.text
        val scope = TeraMiniJinjaTypes.scopes(blocks)[bi]
        val types by lazy { TeraMiniJinjaTypes.infer(blocks, env.context, env.callers()) }
        val macros by lazy { TeraSymbolScanner.symbols(blocks).macros }
        fun builtin(kind: String) = TeraMiniJinja.byName(kind, env.custom)[tok.text]?.let { Ref.Builtin(BuiltinRef(it, kind, tok)) }
        fun local(def: MacroDef) = Ref.Macro(tok, def, null, def.params.map { p -> types.of(def.name, p.name) ?: TeraField(p.name, TeraType.Unknown) })
        fun imported(path: String, name: String) =
            env.macrosOf(path)?.firstOrNull { it.name == name }?.let { def -> Ref.Macro(tok, def, path, def.params.map { TeraField(it.name, TeraType.Unknown) }) }

        if (b.kind == '%' && first == "macro") {
            val def = TeraSymbolScanner.macroOf(t)
            if (def != null && i == 1) return local(def)
            if (def != null && def.params.any { it.range == tok.range }) return types.of(def.name, tok.text)?.let { Ref.Variable(tok, it, null) }
        }
        if (b.kind == '%' && first == "from" && i > 1 && tok.type == TeraTokenTypes.IDENTIFIER) {
            val path = t.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING }?.let { TeraSymbolScanner.unquote(it.text) } ?: return null
            val name = importedNames(t).firstOrNull { it.first == tok || it.second == tok }?.first?.text ?: return null
            return imported(path, name)
        }
        if (b.kind == '%' && first in setOf("macro", "import", "from", "extends", "include", "block", "endblock", "endmacro") && i <= 1) return null
        return when {
            isOp(prev, "|") || (b.kind == '%' && first == "filter" && i == 1) -> builtin("filter")
            word(prev, "is") || (word(prev, "not") && word(t.getOrNull(i - 2), "is")) -> builtin("test")
            isOp(prev, ".") -> {
                val owner = t.getOrNull(i - 2)
                when {
                    word(owner, "loop") -> TeraMiniJinja.LOOP_FIELDS.firstOrNull { it.name == tok.text }?.let { Ref.Variable(tok, it, "loop") }
                    isOp(owner, ")") && calleeOfClose(t, i - 2)?.text == "attributes" ->
                        TeraMiniJinja.ATTRIBUTE_METHODS.firstOrNull { it.name == tok.text }?.let { Ref.Builtin(BuiltinRef(it, "method", tok)) }
                    owner?.type == TeraTokenTypes.IDENTIFIER && !isOp(t.getOrNull(i - 3), ".") && owner.text in aliases(blocks) && isOp(t.getOrNull(i + 1), "(") ->
                        imported(aliases(blocks).getValue(owner.text), tok.text)
                    owner?.type == TeraTokenTypes.IDENTIFIER -> ownerFields(t, i - 2, scope, types, env)?.firstOrNull { it.name == tok.text }
                        ?.let { Ref.Variable(tok, it, chainText(t, i - 2)) }
                    else -> null
                }
            }
            isOp(t.getOrNull(i + 1), "(") && tok.type == TeraTokenTypes.IDENTIFIER && tok.text !in boundNames(blocks) -> builtin("function")
            isOp(t.getOrNull(i + 1), "(") && tok.type == TeraTokenTypes.IDENTIFIER ->
                macros.firstOrNull { it.name == tok.text }?.let(::local)
                    ?: fromImports(blocks)[tok.text]?.let { (path, name) -> imported(path, name) }
            // `name=` in a call names an argument of the callee, not a variable.
            isOp(t.getOrNull(i + 1), "=") && first != "set" && first != "with" -> parameter(t, i, blocks, env, macros, types)
            tok.type == TeraTokenTypes.IDENTIFIER && tok.text in boundNames(blocks) -> types.of(scope, tok.text)?.let { Ref.Variable(tok, it, null) }
            tok.type == TeraTokenTypes.IDENTIFIER ->
                (env.context?.variables.orEmpty() + TeraMiniJinja.GLOBALS).firstOrNull { it.name == tok.text }?.let { Ref.Variable(tok, it, null) }
            else -> null
        }
    }

    /** The parameter that `name=` at [i] fills, in the call that is open there. */
    private fun parameter(
        t: List<TeraTok>, i: Int, blocks: List<TeraBlock>, env: TeraMiniJinjaEnv, macros: List<MacroDef>, types: TeraMiniJinjaTypes.Types,
    ): Ref.Parameter? {
        val tok = t[i]
        val callee = openCallee(t, i) ?: return null
        val at = t.indexOf(callee)
        val before = t.getOrNull(at - 1)
        fun ofMacro(def: MacroDef, typed: Boolean): Ref.Parameter? {
            val p = def.params.firstOrNull { it.name == tok.text } ?: return null
            val field = if (typed) types.of(def.name, p.name) else null
            val type = field?.takeIf { it.type != TeraType.Unknown }?.let { it.rustType ?: it.type.display() }
            val kind = if (p.hasDefault) "optional, default <code>${com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(p.defaultText.orEmpty())}</code>" else "required"
            return Ref.Parameter(tok, def.name, "macro", type, kind, field?.doc)
        }
        if (isOp(before, ".")) {
            val alias = t.getOrNull(at - 2)?.takeIf { it.type == TeraTokenTypes.IDENTIFIER && !isOp(t.getOrNull(at - 3), ".") } ?: return null
            val path = aliases(blocks)[alias.text] ?: return null
            return env.macrosOf(path)?.firstOrNull { it.name == callee.text }?.let { ofMacro(it, false) }
        }
        if (callee.text in boundNames(blocks)) {
            macros.firstOrNull { it.name == callee.text }?.let { return ofMacro(it, true) }
            val (path, name) = fromImports(blocks)[callee.text] ?: return null
            return env.macrosOf(path)?.firstOrNull { it.name == name }?.let { ofMacro(it, false) }
        }
        val kind = if (isOp(before, "|")) "filter" else "function"
        val def = TeraMiniJinja.byName(kind, env.custom)[callee.text] ?: return null
        val p = def.params.firstOrNull { it.name == tok.text } ?: return null
        return Ref.Parameter(tok, def.name, kind, p.type, TeraDocumentation.argumentKind(def, p, miniJinja = true), p.doc.ifBlank { null })
    }

    /** The start of the `a.b.c` chain that ends at [end] (an identifier). */
    private fun chainStart(t: List<TeraTok>, end: Int): Int {
        var s = end
        while (s >= 2 && isOp(t[s - 1], ".") && t[s - 2].type == TeraTokenTypes.IDENTIFIER) s -= 2
        return s
    }

    private fun chainText(t: List<TeraTok>, end: Int) = t.subList(chainStart(t, end), end + 1).joinToString("") { it.text }

    /** The fields of what the `a.b` chain ending at [end] is, when it is a struct. */
    private fun ownerFields(t: List<TeraTok>, end: Int, scope: String?, types: TeraMiniJinjaTypes.Types, env: TeraMiniJinjaEnv): List<TeraField>? {
        val owner = TeraMiniJinjaTypes.typeOf(t.subList(chainStart(t, end), end + 1), scope, types, env.context) ?: return null
        return (owner.type as? TeraType.Struct)?.fields
    }

    /** The identifier before the `(` that the `)` at [close] closes. */
    private fun calleeOfClose(t: List<TeraTok>, close: Int): TeraTok? {
        var depth = 0
        for (j in close downTo 0) {
            if (isOp(t[j], ")")) depth++
            if (isOp(t[j], "(")) { depth--; if (depth == 0) return t.getOrNull(j - 1)?.takeIf { it.type == TeraTokenTypes.IDENTIFIER } }
        }
        return null
    }

    /** Targets for go to declaration at [offset]: a registered function, a route's handler, a macro, a view. */
    class Target(val file: VirtualFile?, val offset: Int, val element: com.intellij.psi.PsiElement? = null)

    fun definitionsAt(text: String, offset: Int, env: TeraMiniJinjaEnv): List<Target> {
        val blocks = liveBlocks(text)
        val b = blocks.firstOrNull { offset >= it.contentStart && offset <= it.contentEnd } ?: return emptyList()
        val t = b.tokens
        val i = t.indexOfFirst { offset in it.range.startOffset..it.range.endOffset && it.type != TeraTokenTypes.OPERATOR }
        if (i < 0) return emptyList()
        val tok = t[i]
        val first = t.firstOrNull()?.text
        if (tok.type == TeraTokenTypes.STRING) {
            val value = TeraSymbolScanner.unquote(tok.text)
            if (b.kind == '%' && first == "from" && i == 1) return env.templates(value).orEmpty().map { Target(it.first, -1) }
            val callee = openCallee(t, i)
            if (callee?.text == "route" && isOp(t.getOrNull(i - 1), "(")) {
                return env.routes().filter { it.name == value || it.name.endsWith("::$value") }.map { Target(it.file, it.offset) }
            }
            return emptyList()
        }
        if (tok.type != TeraTokenTypes.IDENTIFIER) return emptyList()
        val prev = t.getOrNull(i - 1)
        if (isOp(prev, ".")) {
            val owner = t.getOrNull(i - 2)?.takeIf { it.type == TeraTokenTypes.IDENTIFIER } ?: return emptyList()
            val path = aliases(blocks)[owner.text] ?: return emptyList()
            return macroTargets(env, path, tok.text)
        }
        // On the name of a macro's definition: where it is called, in this view and in the views that import it.
        if (b.kind == '%' && first == "macro" && i == 1) {
            return macroUsages(blocks, env, tok.text).map { Target(it.file, it.range.startOffset) }
        }
        if (b.kind == '%' && first == "from") {
            val path = t.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING }?.let { TeraSymbolScanner.unquote(it.text) } ?: return emptyList()
            importedNames(t).firstOrNull { it.first == tok || it.second == tok }?.let { return macroTargets(env, path, it.first.text) }
            return emptyList()
        }
        if (isOp(t.getOrNull(i + 1), "(") && !isOp(prev, "|")) {
            TeraSymbolScanner.symbols(blocks).macros.firstOrNull { it.name == tok.text }?.let { return listOf(Target(null, it.nameRange.startOffset)) }
            fromImports(blocks)[tok.text]?.let { (path, name) -> return macroTargets(env, path, name) }
            env.custom.firstOrNull { it.kind == "function" && it.def.name == tok.text }?.target?.let { return listOf(Target(null, -1, it)) }
        }
        if (isOp(prev, "|")) env.custom.firstOrNull { it.kind == "filter" && it.def.name == tok.text }?.target?.let { return listOf(Target(null, -1, it)) }
        // A variable of the view: go to the Rust code that passes it, unless the template defines it itself.
        // (`name=value` in a call names an argument, not a variable.)
        if (tok.type == TeraTokenTypes.IDENTIFIER && !word(prev, "is") && !isOp(prev, "|") && !isOp(t.getOrNull(i + 1), "=") &&
            tok.text !in boundNames(blocks)) {
            return env.variableTargets(tok.text).map { Target(null, -1, it) }
        }
        return emptyList()
    }

    /** A call of a macro: in [file], or in the analysed view when null. */
    class Usage(val file: VirtualFile?, val range: TextRange)

    /** The calls of the macro [name] of this view: here (`name(..)`) and in the views that import it (`name(..)`, `alias.name(..)`). */
    fun macroUsages(blocks: List<TeraBlock>, env: TeraMiniJinjaEnv, name: String): List<Usage> {
        fun calls(of: List<TeraBlock>, file: VirtualFile?, callee: (List<TeraTok>, Int) -> Boolean): List<Usage> = of.flatMap { b ->
            val t = b.tokens
            t.indices.filter { j ->
                t[j].type == TeraTokenTypes.IDENTIFIER && isOp(t.getOrNull(j + 1), "(") && !(b.kind == '%' && t[0].text == "macro" && j == 1) && callee(t, j)
            }.map { Usage(file, t[it].range) }
        }
        val here = calls(blocks, null) { t, j -> t[j].text == name && !isOp(t.getOrNull(j - 1), ".") }
        val elsewhere = env.callers().flatMap { caller ->
            val other = liveBlocks(caller.text)
            val bound = other.filter { it.kind == '%' && it.tokens.firstOrNull()?.text == "from" }.flatMap { b ->
                val path = b.tokens.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING }?.let { TeraSymbolScanner.unquote(it.text) }
                if (path in caller.paths) importedNames(b.tokens).filter { it.first.text == name }.map { it.second.text } else emptyList()
            }.toSet()
            val aliases = aliases(other).filterValues { it in caller.paths }.keys
            calls(other, caller.file) { t, j ->
                if (isOp(t.getOrNull(j - 1), ".")) t[j].text == name && t.getOrNull(j - 2)?.text in aliases && !isOp(t.getOrNull(j - 3), ".")
                else t[j].text in bound
            }
        }
        return here + elsewhere
    }

    private fun macroTargets(env: TeraMiniJinjaEnv, path: String, name: String): List<Target> =
        env.templates(path).orEmpty().flatMap { (file, macros) -> macros.filter { it.name == name }.map { Target(file, it.nameRange.startOffset) } }

    /** The function whose argument list token [i] is in. */
    private fun openCallee(t: List<TeraTok>, i: Int): TeraTok? {
        var depth = 0
        for (j in i - 1 downTo 0) {
            if (isOp(t[j], ")")) depth++
            if (isOp(t[j], "(")) { if (depth == 0) return t.getOrNull(j - 1)?.takeIf { it.type == TeraTokenTypes.IDENTIFIER }; depth-- }
        }
        return null
    }

    // ── completion ───────────────────────────────────────────────────────────

    /** Suggestions at [offset] and the text they replace (what is typed of the name, or of the string). */
    class Completion(val prefix: String, val suggestions: List<TeraSuggestion>)

    fun complete(text: String, offset: Int, env: TeraMiniJinjaEnv): Completion? {
        val blocks = liveBlocks(text)
        val b = blocks.firstOrNull { offset >= it.contentStart && offset <= it.contentEnd } ?: return null
        // Inside a string?
        var quote = -1
        var q = ' '
        var k = b.contentStart
        while (k < offset) {
            val c = text[k]
            if (quote >= 0) { if (c == '\\') k++ else if (c == q) quote = -1 }
            else if (c == '"' || c == '\'') { quote = k; q = c }
            k++
        }
        if (quote >= 0) return stringCompletion(b, quote, offset, text, env)

        var start = offset
        while (start > b.contentStart && (text[start - 1].isLetterOrDigit() || text[start - 1] == '_')) start--
        val prefix = text.substring(start, offset)
        val prior = b.tokens.filter { it.range.endOffset <= start }
        val prev = prior.lastOrNull()
        val first = b.tokens.firstOrNull()?.takeIf { it.range.endOffset <= start }?.text

        if (b.kind == '%' && prior.isEmpty()) return Completion(prefix, TeraMiniJinja.TAG_WORDS.map { TeraSuggestion(it, type = "tag") })
        if (isOp(prev, "|") || (b.kind == '%' && first == "filter" && prior.size == 1)) {
            return Completion(prefix, TeraMiniJinja.defs("filter", env.custom).map { builtin(it, "filter", parens = it.required.isNotEmpty()) })
        }
        if (word(prev, "is") || (word(prev, "not") && word(prior.getOrNull(prior.size - 2), "is"))) {
            return Completion(prefix, TeraMiniJinja.defs("test", env.custom).map { builtin(it, "test", parens = it.required.isNotEmpty()) })
        }
        if (isOp(prev, ".")) return Completion(prefix, members(prior, blocks, TeraMiniJinjaTypes.scopes(blocks)[blocks.indexOf(b)], env))
        if (b.kind == '%' && first == "from" && prior.any { word(it, "import") }) {
            val path = b.tokens.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING }?.let { TeraSymbolScanner.unquote(it.text) }
            return Completion(prefix, path?.let(env::macrosOf).orEmpty().map { TeraSuggestion(it.name, macroTail(it), "macro") })
        }
        if (b.kind == '%' && first in setOf("macro", "block", "endblock", "endmacro", "import", "from", "extends", "include") && prior.size <= 2) return Completion(prefix, emptyList())
        if (b.kind == '%' && first == "for" && prior.none { word(it, "in") }) return Completion(prefix, emptyList())
        return Completion(prefix, expression(text, offset, blocks, env))
    }

    private fun builtin(def: BuiltinDef, kind: String, parens: Boolean): TeraSuggestion {
        val tail = if (def.params.isEmpty()) "" else def.params.joinToString(", ", "(", ")") { if (it.required) it.name else "${it.name}=…" }
        val type = when (def.source) { TeraMiniJinja.LARAVEL -> "Laravel"; TeraMiniJinja.MINIJINJA -> kind; else -> def.source?.substringBefore(':') ?: kind }
        return if (parens) TeraSuggestion(def.name, tail.ifEmpty { "()" }, type, "()", if (def.params.isEmpty()) 2 else 1, priority = if (def.source == TeraMiniJinja.LARAVEL || def.source?.contains(".rs") == true) 1.0 else 0.0)
        else TeraSuggestion(def.name, tail, type)
    }

    private fun macroTail(m: MacroDef) = m.params.joinToString(", ", "(", ")") { if (it.hasDefault) "${it.name}=…" else it.name }

    private fun members(prior: List<TeraTok>, blocks: List<TeraBlock>, scope: String?, env: TeraMiniJinjaEnv): List<TeraSuggestion> {
        val owner = prior.getOrNull(prior.size - 2) ?: return emptyList()
        if (word(owner, "loop")) return TeraMiniJinja.LOOP_FIELDS.map { TeraSuggestion(it.name, ": ${it.type.display()}", "loop") }
        if (isOp(owner, ")") && calleeOfClose(prior, prior.size - 2)?.text == "attributes") {
            return TeraMiniJinja.ATTRIBUTE_METHODS.map { builtin(it, "method", parens = true) }
        }
        if (owner.type != TeraTokenTypes.IDENTIFIER) return emptyList()
        if (isOp(prior.getOrNull(prior.size - 3), ".")) {
            val types = TeraMiniJinjaTypes.infer(blocks, env.context, env.callers())
            return ownerFields(prior, prior.size - 2, scope, types, env).orEmpty().map { TeraSuggestion(it.name, ": ${it.rustType ?: it.type.display()}", "field") }
        }
        aliases(blocks)[owner.text]?.let { path ->
            return env.macrosOf(path).orEmpty().map { m ->
                TeraSuggestion(m.name, macroTail(m), "macro", "()", if (m.params.isEmpty()) 2 else 1)
            }
        }
        val types = TeraMiniJinjaTypes.infer(blocks, env.context, env.callers())
        return ownerFields(prior, prior.size - 2, scope, types, env).orEmpty().map { TeraSuggestion(it.name, ": ${it.rustType ?: it.type.display()}", "field") }
    }

    /** Which blocks are open at [offset]: `for`, `macro`, `block`, ... */
    private fun openAt(blocks: List<TeraBlock>, offset: Int): List<String> {
        val stack = mutableListOf<String>()
        for (b in blocks) {
            if (b.contentStart > offset) break
            if (b.kind != '%') continue
            val w = b.tokens.firstOrNull()?.text ?: continue
            when {
                w in TeraMiniJinja.CLOSERS -> stack.lastIndexOf(TeraMiniJinja.CLOSERS[w]).takeIf { it >= 0 }?.let { while (stack.size > it) stack.removeLast() }
                w == "set" -> if (topLevelAssign(b.tokens) < 0) stack.add(w)
                w in TeraMiniJinja.BLOCKS -> stack.add(w)
            }
        }
        return stack
    }

    private fun expression(text: String, offset: Int, blocks: List<TeraBlock>, env: TeraMiniJinjaEnv): List<TeraSuggestion> {
        val out = mutableListOf<TeraSuggestion>()
        val seen = mutableSetOf<String>()
        fun add(s: TeraSuggestion) { if (seen.add(s.text)) out.add(s) }
        env.context?.variables.orEmpty().forEach { add(TeraSuggestion(it.name, ": ${it.rustType ?: it.type.display()}", "view data", priority = 2.0)) }
        val symbols = TeraSymbolScanner.symbols(blocks)
        symbols.macros.forEach { add(TeraSuggestion(it.name, macroTail(it), "macro", "()", if (it.params.isEmpty()) 2 else 1, priority = 1.5)) }
        fromImports(blocks).forEach { (bound, origin) -> add(TeraSuggestion(bound, "", "macro from ${origin.first}", "()", 1, priority = 1.5)) }
        aliases(blocks).forEach { (alias, path) -> add(TeraSuggestion(alias, "", "import $path", ".", 1, priority = 1.5)) }
        boundNames(blocks).forEach { add(TeraSuggestion(it, "", "variable", priority = 1.0)) }
        TeraMiniJinja.defs("function", env.custom).forEach { add(builtin(it, "function", parens = true)) }
        TeraMiniJinja.GLOBALS.forEach { add(TeraSuggestion(it.name, ": ${it.type.display()}", "global")) }
        val open = openAt(blocks, offset)
        if ("for" in open) add(TeraSuggestion("loop", "", "loop state", ".", 1))
        if ("macro" in open) add(TeraSuggestion("caller", "()", "call block body", "()", 2))
        if ("block" in open) add(TeraSuggestion("super", "()", "parent block", "()", 2))
        listOf("true", "false", "none", "not", "and", "or", "in", "is", "if", "else").forEach { add(TeraSuggestion(it, type = "keyword", priority = -1.0)) }
        return out
    }

    private fun stringCompletion(b: TeraBlock, quote: Int, offset: Int, text: String, env: TeraMiniJinjaEnv): Completion? {
        val prefix = text.substring(quote + 1, offset)
        val before = b.tokens.filter { it.range.endOffset <= quote }
        val first = b.tokens.firstOrNull()?.text
        if (b.kind == '%' && first in setOf("extends", "include", "import", "from") && before.size == 1) {
            return Completion(prefix, env.viewNames().map { TeraSuggestion(it, type = "view") })
        }
        val callee = openCallee(before + TeraTok(TeraTokenTypes.STRING, "", TextRange(quote, quote)), before.size)
        val firstArg = isOp(before.lastOrNull(), "(")
        return when {
            callee?.text == "route" && firstArg -> Completion(prefix, env.routes().map { TeraSuggestion(it.name, type = "route") })
            callee?.text == "vite" -> Completion(prefix, env.assets().map { TeraSuggestion(it, type = "asset") })
            else -> null
        }
    }
}
