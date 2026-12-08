package com.tera.tera

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker

/** Connects [TeraMiniJinjaAnalysis] to the IDE for files in [TeraMode.LARAVEL]. */
object TeraMiniJinjaIde {
    private val ASSET_EXTENSIONS = setOf("css", "scss", "sass", "less", "js", "jsx", "ts", "tsx", "mjs", "vue", "svelte")

    /** The analysis environment of [file], or null when the file is not in Laravel mode. */
    fun env(file: PsiFile): TeraMiniJinjaEnv? {
        val origin = file.originalFile
        val info = TeraModes.forFile(origin)
        if (info.mode != TeraMode.LARAVEL) return null
        val project = origin.project
        val vFile = origin.virtualFile
        val app = info.app
        val index = TeraLaravel.index(project)
        return TeraMiniJinjaEnv(
            custom = index.registered,
            context = if (app != null && vFile != null) TeraLaravel.viewContext(project, app, vFile) else null,
            templates = { name ->
                app?.let { a -> TeraLaravel.resolve(project, a, name).map { f -> f to TeraSymbolScanner.scan(TeraFiles.textOf(f)).macros } }
            },
            viewNames = { app?.let { TeraLaravel.viewNames(project, it).map { p -> p.first } }.orEmpty() },
            routes = { index.routes },
            assets = { app?.let(::assets).orEmpty() },
            viewPlace = { name -> app?.let { TeraLaravel.placeFor(project, it, name) } },
            variableTargets = { name ->
                if (app == null || vFile == null) emptyList()
                else (TeraLaravel.viewData(project, app, vFile).flatMap { it.fields } + index.shared).filter { it.name == name }.mapNotNull { it.target }.distinct()
            },
            callers = { if (app != null && vFile != null) callers(project, app, vFile) else emptyList() },
        )
    }

    private val IMPORT_PATH = Regex("""\{%-?\s*(?:from|import)\s+["']([^"']+)["']""")

    /** The views that `import` or `from .. import` [file], each with the data it gets. */
    private fun callers(project: com.intellij.openapi.project.Project, app: TeraLaravel.App, file: VirtualFile): List<TeraMacroCaller> =
        TeraLaravel.viewNames(project, app).mapNotNull { (name, other) ->
            if (other == file) return@mapNotNull null
            val text = TeraFiles.textOf(other)
            val paths = IMPORT_PATH.findAll(text).map { it.groupValues[1] }.filter { file in TeraLaravel.resolve(project, app, it) }.toSet()
            if (paths.isEmpty()) null else TeraMacroCaller(name, text, TeraLaravel.viewContext(project, app, other), paths, other)
        }

    private fun assets(app: TeraLaravel.App): List<String> {
        val resources = app.root.findChild("resources") ?: return emptyList()
        val out = mutableListOf<String>()
        VfsUtilCore.iterateChildrenRecursively(resources, { it.name != "node_modules" && it.name != "views" }) { f ->
            if (!f.isDirectory && f.extension in ASSET_EXTENSIONS) VfsUtilCore.getRelativePath(f, app.root, '/')?.let(out::add)
            out.size < 300
        }
        return out.sorted()
    }

    /**
     * [env] with every view the file names (`extends`, `include`, `import`, `from`) already read, for
     * [TeraExternalAnnotator.doAnnotate], which runs without read access: nothing in it may touch files or PSI.
     */
    fun snapshot(file: PsiFile): TeraMiniJinjaEnv? {
        val env = env(file) ?: return null
        val names = TeraMiniJinjaAnalysis.liveBlocks(file.text).asSequence()
            .filter { it.kind == '%' && it.tokens.firstOrNull()?.text in setOf("extends", "include", "import", "from") }
            .mapNotNull { b -> b.tokens.getOrNull(1)?.takeIf { it.type == TeraTokenTypes.STRING }?.let { TeraSymbolScanner.unquote(it.text) } }
            .toSet()
        val resolved = names.associateWith { env.templates(it) }
        val places = names.filter { resolved[it]?.isEmpty() == true }.associateWith { env.viewPlace(it) }
        return TeraMiniJinjaEnv(
            custom = env.custom, context = env.context, templates = { resolved[it] }, variableTargets = env.variableTargets,
            viewPlace = { places[it] },
        )
    }

    /** The variable under [offset] that the view uses and nothing defines or passes, or null. */
    fun unknownVariable(file: PsiFile, offset: Int): String? =
        env(file)?.let { TeraMiniJinjaAnalysis.unknownVariableAt(file.text, offset, it) }

    fun isLaravel(file: PsiFile?): Boolean = file != null && file.viewProvider.baseLanguage == TeraLanguage && TeraModes.isLaravel(file)

    /** Completion in a Laravel view; true when it handled the request (so the Tera completion must not run). */
    fun complete(file: PsiFile, offset: Int, result: CompletionResultSet): Boolean {
        val env = env(file) ?: return false
        val completion = TeraMiniJinjaAnalysis.complete(file.text, offset, env) ?: return true
        val matcher = result.withPrefixMatcher(completion.prefix)
        for (s in completion.suggestions) {
            var item = LookupElementBuilder.create(s.text).withIcon(TeraIcons.FILE.takeIf { s.type == "view" })
            if (s.tail.isNotEmpty()) item = item.withTailText(displayTail(s.tail), true)
            if (s.type.isNotEmpty()) item = item.withTypeText(s.type, true)
            if (s.suffix.isNotEmpty()) {
                item = item.withInsertHandler { ctx, _ ->
                    val doc = ctx.document
                    val at = ctx.tailOffset
                    if (doc.charsSequence.getOrNull(at) != s.suffix[0]) {
                        doc.insertString(at, s.suffix)
                        ctx.editor.caretModel.moveToOffset(at + s.caretInSuffix)
                        if (s.suffix == ".") AutoPopupController.getInstance(ctx.project).scheduleAutoPopup(ctx.editor)
                    } else {
                        ctx.editor.caretModel.moveToOffset(at + 1)
                    }
                }
            }
            matcher.addElement(if (s.priority != 0.0) PrioritizedLookupElement.withPriority(item, s.priority) else item)
        }
        result.stopHere()
        return true
    }

    /** Documentation of a MiniJinja or Laravel helper, a loop field or a view variable; null for anything else. */
    fun documentation(file: PsiFile, offset: Int): String? {
        val env = env(file) ?: return null
        return when (val ref = TeraMiniJinjaAnalysis.refAt(file.text, offset, env)) {
            is TeraMiniJinjaAnalysis.Ref.Builtin -> TeraDocumentation.builtinHtml(ref.ref, miniJinja = true)
            is TeraMiniJinjaAnalysis.Ref.Variable -> variableHtml(ref)
            is TeraMiniJinjaAnalysis.Ref.Macro -> macroHtml(ref)
            is TeraMiniJinjaAnalysis.Ref.Parameter -> parameterHtml(ref)
            null -> null
        }
    }

    private fun parameterHtml(ref: TeraMiniJinjaAnalysis.Ref.Parameter): String {
        val m = com.intellij.lang.documentation.DocumentationMarkup.DEFINITION_START
        val sb = StringBuilder(m).append("<pre>").append(esc(ref.token.text + (ref.type?.let { ": $it" } ?: ""))).append("</pre>")
            .append(com.intellij.lang.documentation.DocumentationMarkup.DEFINITION_END)
            .append(com.intellij.lang.documentation.DocumentationMarkup.CONTENT_START)
            .append("Argument of ${ref.calleeKind} <code>${esc(ref.callee)}</code> – ").append(ref.kind).append(".")
        ref.doc?.let { sb.append("<p>").append(esc(it).replace(Regex("`([^`]+)`"), "<code>$1</code>")).append("</p>") }
        return sb.append(com.intellij.lang.documentation.DocumentationMarkup.CONTENT_END).toString()
    }

    /** `menu_entry(item: MenuItem)`: each parameter with its type when one is known, and its default. */
    private fun macroSignature(ref: TeraMiniJinjaAnalysis.Ref.Macro): String =
        ref.def.params.joinToString(", ", "${ref.def.name}(", ")") { p ->
            val type = ref.params.firstOrNull { it.name == p.name }?.takeIf { it.type != TeraType.Unknown }?.let { it.rustType ?: it.type.display() }
            p.name + (type?.let { ": $it" } ?: "") + (p.defaultText?.let { " = $it" } ?: "")
        }

    private fun macroHtml(ref: TeraMiniJinjaAnalysis.Ref.Macro): String {
        val markup = com.intellij.lang.documentation.DocumentationMarkup.DEFINITION_START
        val sb = StringBuilder(markup).append("<pre>").append(esc("macro " + macroSignature(ref))).append("</pre>")
            .append(com.intellij.lang.documentation.DocumentationMarkup.DEFINITION_END)
            .append(com.intellij.lang.documentation.DocumentationMarkup.CONTENT_START)
            .append(if (ref.where != null) "Defined in <code>${esc(ref.where)}</code>." else "Defined in this view.")
            .append(" Call it in <code>{{ }}</code>; it returns the HTML it renders.")
            .append(com.intellij.lang.documentation.DocumentationMarkup.CONTENT_END)
        val docs = ref.params.filter { it.doc != null }
        if (docs.isNotEmpty()) {
            sb.append(com.intellij.lang.documentation.DocumentationMarkup.SECTIONS_START)
            for (p in docs) {
                val type = p.rustType ?: p.type.display()
                sb.append(com.intellij.lang.documentation.DocumentationMarkup.SECTION_HEADER_START).append(esc("${p.name}: $type"))
                    .append(com.intellij.lang.documentation.DocumentationMarkup.SECTION_SEPARATOR)
                    .append(esc(p.doc!!).replace(Regex("`([^`]+)`"), "<code>$1</code>"))
                    .append(com.intellij.lang.documentation.DocumentationMarkup.SECTION_END)
            }
            sb.append(com.intellij.lang.documentation.DocumentationMarkup.SECTIONS_END)
        }
        return sb.toString()
    }

    fun quickInfo(file: PsiFile, offset: Int): String? {
        val env = env(file) ?: return null
        return when (val ref = TeraMiniJinjaAnalysis.refAt(file.text, offset, env)) {
            is TeraMiniJinjaAnalysis.Ref.Builtin -> "(${ref.ref.kind}) ${ref.ref.def.signature()}"
            is TeraMiniJinjaAnalysis.Ref.Variable -> "(${if (ref.owner == null) "variable" else "field"}) ${ref.field.name}: ${ref.field.rustType ?: ref.field.type.display()}"
            is TeraMiniJinjaAnalysis.Ref.Macro -> "(macro) " + macroSignature(ref)
            is TeraMiniJinjaAnalysis.Ref.Parameter -> "(parameter of ${ref.callee}) ${ref.token.text}" + (ref.type?.let { ": $it" } ?: "")
            null -> null
        }
    }

    fun hasRef(file: PsiFile, offset: Int): TeraTok? = env(file)?.let { TeraMiniJinjaAnalysis.refAt(file.text, offset, it)?.token }

    private fun esc(s: String) = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(s)

    private fun variableHtml(ref: TeraMiniJinjaAnalysis.Ref.Variable): String {
        val f = ref.field
        val title = (ref.owner?.let { "$it." } ?: "") + f.name + ": " + (f.rustType ?: f.type.display())
        val sb = StringBuilder()
        sb.append(com.intellij.lang.documentation.DocumentationMarkup.DEFINITION_START).append("<pre>").append(esc(title)).append("</pre>")
            .append(com.intellij.lang.documentation.DocumentationMarkup.DEFINITION_END)
        f.doc?.let { sb.append(com.intellij.lang.documentation.DocumentationMarkup.CONTENT_START).append(esc(it).replace(Regex("`([^`]+)`"), "<code>$1</code>")).append(com.intellij.lang.documentation.DocumentationMarkup.CONTENT_END) }
        return sb.toString()
    }

    /** Words MiniJinja reads as keywords, cached per file. */
    fun keywords(file: PsiFile): List<com.intellij.openapi.util.TextRange> = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(TeraMiniJinjaAnalysis.extraKeywords(file.text), PsiModificationTracker.MODIFICATION_COUNT)
    }
}

/** Colors `call`, `with`, `none`, ... as keywords in a Laravel view; Tera's lexer does not know them. */
class TeraMiniJinjaAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (element !is PsiFile || element !is TeraFile || !TeraModes.isLaravel(element)) return
        for (range in TeraMiniJinjaIde.keywords(element)) {
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(range).textAttributes(TeraHighlighterColors.KEYWORD).create()
        }
    }
}

/** Go to declaration in a Laravel view: registered functions, route handlers, macros of imported views. */
class TeraMiniJinjaGotoHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(sourceElement: PsiElement?, offset: Int, editor: Editor?): Array<PsiElement>? {
        if (editor == null) return null
        val project = editor.project ?: return null
        val file = PsiDocumentManager.getInstance(project).getPsiFile(editor.document) ?: return null
        if (file.viewProvider.baseLanguage != TeraLanguage) return null
        val here = file.viewProvider.getPsi(TeraLanguage) ?: return null
        val env = TeraMiniJinjaIde.env(here) ?: return null
        val manager = PsiManager.getInstance(project)
        val targets = TeraMiniJinjaAnalysis.definitionsAt(here.text, offset, env).mapNotNull { t ->
            // No file: a place in this view (a macro of it, a call of one).
            if (t.element == null && t.file == null && t.offset >= 0) return@mapNotNull here.findElementAt(t.offset)
            t.element ?: t.file?.let { f: VirtualFile ->
                val psi = manager.findFile(f)?.let { it.viewProvider.getPsi(TeraLanguage) ?: it } ?: return@mapNotNull null
                if (t.offset < 0) psi else psi.findElementAt(t.offset)
            }
        }
        return targets.takeIf { it.isNotEmpty() }?.toTypedArray()
    }
}

/** Gutter icon on a macro of a Laravel view: its usages, here and in the views that import it. */
class TeraMacroLineMarkerProvider : com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider() {

    override fun collectNavigationMarkers(element: PsiElement, result: MutableCollection<in com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo<*>>) {
        if (element.firstChild != null) return
        val file = element.containingFile ?: return
        if (file.language != TeraLanguage || !TeraModes.isLaravel(file)) return
        val start = element.textRange.startOffset
        val def = definitions(file)[start] ?: return
        val env = TeraMiniJinjaIde.env(file) ?: return
        val usages = TeraMiniJinjaAnalysis.macroUsages(TeraMiniJinjaAnalysis.liveBlocks(file.text), env, def)
        if (usages.isEmpty()) return
        val project = element.project
        val here = file.originalFile.virtualFile
        result.add(
            com.intellij.codeInsight.navigation.NavigationGutterIconBuilder.create(com.intellij.icons.AllIcons.Gutter.ImplementedMethod)
                .setTargets(com.intellij.openapi.util.NotNullLazyValue.lazy {
                    usages.mapNotNull { u -> (u.file ?: here)?.let { TeraUsages.elementAt(project, it, u.range.startOffset) } }
                })
                .setTooltipText("${usages.size} usage${if (usages.size == 1) "" else "s"} of macro $def")
                .setPopupTitle("Usages of macro $def")
                .setCellRenderer(teraUsageRenderer)
                .createLineMarkerInfo(element),
        )
    }

    /** Macro names by the offset of the name in their definition. */
    private fun definitions(file: PsiFile): Map<Int, String> = CachedValuesManager.getCachedValue(file) {
        CachedValueProvider.Result.create(
            TeraSymbolScanner.symbols(TeraMiniJinjaAnalysis.liveBlocks(file.text)).macros.associate { it.nameRange.startOffset to it.name },
            file,
        )
    }
}
