package com.tera.tera

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.PriorityAction
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.ui.SimpleListCellRenderer

/** Create the file of a view that does not exist yet: `{% extends "layouts.app" %}`, `view("users.index", ..)`. */
class TeraCreateViewIntention(private val name: String, private val place: TeraLaravel.ViewPlace) : IntentionAction, PriorityAction {
    override fun getText(): String = "Create view '$name'"
    override fun getFamilyName(): String = "Tera"
    override fun getPriority(): PriorityAction.Priority = PriorityAction.Priority.HIGH
    override fun startInWriteAction(): Boolean = false
    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean = true

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        val created = create(project) ?: return
        OpenFileDescriptor(project, created).navigate(true)
    }

    /** Creates the view's file (and its directories) and returns it; an existing file is kept as it is. */
    fun create(project: Project): VirtualFile? = WriteCommandAction.writeCommandAction(project).withName("Create View '$name'").compute<VirtualFile?, Exception> {
        val folder = place.relative.substringBeforeLast('/', "")
        val dir = if (folder.isEmpty()) place.base else VfsUtil.createDirectoryIfMissing(place.base, folder) ?: return@compute null
        val fileName = place.relative.substringAfterLast('/')
        dir.findChild(fileName) ?: dir.createChildData(this, fileName)
    }
}

/**
 * A `view("name", ..)` string in Rust that names a view which does not exist, with a fix that creates it. Only in a
 * Laravel for Rust crate, and only the first argument of the `view(..)` function (not `route.view("/path", ..)`).
 */
class TeraRustViewAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (element.firstChild != null) return
        val text = element.text
        if (text.length < 3 || !text.startsWith("\"") || !text.endsWith("\"")) return
        val file = element.containingFile ?: return
        if (!TeraRustTemplateStrings.isRust(file)) return
        val offset = element.textRange.startOffset
        val before = file.text.substring((offset - 40).coerceAtLeast(0), offset)
        if (!VIEW_ARGUMENT.containsMatchIn(before)) return
        val name = text.substring(1, text.length - 1)
        if (!VIEW_NAME.matches(name)) return
        val project = element.project
        if (TeraSettings.getInstance(project).state.mode == TeraMode.TERA.id) return
        val app = file.originalFile.virtualFile?.let(TeraLaravel::appOf) ?: return
        if (TeraLaravel.resolve(project, app, name).isNotEmpty()) return
        val place = TeraLaravel.placeFor(project, app, name) ?: return
        holder.newAnnotation(HighlightSeverity.WARNING, "View '$name' not found (${place.path.removePrefix(app.root.path + "/")})")
            .range(element).withFix(TeraCreateViewIntention(name, place)).create()
    }

    private companion object {
        val VIEW_ARGUMENT = Regex("""(?<![.\w])view\(\s*$""")
        val VIEW_NAME = Regex("""[A-Za-z0-9_\-./:]+""")
    }
}

/** Edits that put a variable into the Rust code that renders a view. */
object TeraPassVariable {
    /** The range of the file to replace, and by what, for passing [name] with `data! { .. }` or `.with_html(..)`. */
    class Edit(val range: TextRange, val text: String)

    fun edit(site: TeraLaravel.ViewSite, fileText: CharSequence, name: String, asHtml: Boolean): Edit? {
        if (asHtml) return Edit(TextRange(site.callEnd, site.callEnd), ".with_html(\"$name\", $name)")
        return when (val slot = site.slot) {
            is TeraLaravel.Slot.Nothing -> Edit(TextRange(slot.start, slot.end), "data! { $name }")
            is TeraLaravel.Slot.Data -> {
                if (slot.empty) return Edit(TextRange(slot.close, slot.close), " $name ")
                var last = slot.close - 1
                while (last >= 0 && fileText[last].isWhitespace()) last--
                if (last < 0) return null
                val comma = fileText[last] == ','
                // One item per line: the new one goes on its own line, indented like the last.
                if (fileText.subSequence(last + 1, slot.close).contains('\n')) {
                    val lineStart = fileText.lastIndexOf('\n', last) + 1
                    val indent = fileText.substring(lineStart, last).takeWhile { it == ' ' || it == '\t' }
                    return Edit(TextRange(last + 1, last + 1), (if (comma) "" else ",") + "\n$indent$name,")
                }
                Edit(TextRange(last + 1, last + 1), if (comma) " $name," else ", $name")
            }
            null -> null
        }
    }

    /** What the handlers of [file]'s view can take: those with an argument slot, or any call when [asHtml]. */
    fun targets(project: Project, file: PsiFile, name: String, asHtml: Boolean): List<TeraLaravel.ViewData> {
        val info = TeraModes.forFile(file)
        val app = info.app?.takeIf { info.mode == TeraMode.LARAVEL } ?: return emptyList()
        val vFile = file.originalFile.virtualFile ?: return emptyList()
        return TeraLaravel.viewData(project, app, vFile)
            .filter { d -> d.site != null && (asHtml || d.site.slot != null) && d.fields.none { it.name == name } }
    }

    /** Puts [name] into the Rust code of [data], and opens it there. Returns whether anything was changed. */
    fun apply(project: Project, data: TeraLaravel.ViewData, name: String, asHtml: Boolean): Boolean {
        val site = data.site ?: return false
        val document = FileDocumentManager.getInstance().getDocument(data.file) ?: return false
        val edit = edit(site, document.charsSequence, name, asHtml) ?: return false
        WriteCommandAction.runWriteCommandAction(project, "Pass '$name' to the View", null, {
            document.replaceString(edit.range.startOffset, edit.range.endOffset, edit.text)
            PsiDocumentManager.getInstance(project).commitDocument(document)
        })
        OpenFileDescriptor(project, data.file, edit.range.startOffset + edit.text.length).navigate(true)
        return true
    }
}

/**
 * Alt+Enter on a variable the view uses but no handler passes: put it into the `view("..", data! { .. })` call, or as
 * markup with `.with_html("..", ..)`. The value is the name itself: a local variable of that name, which the Rust
 * compiler then asks for. With several handlers rendering the view, a list asks which one.
 */
abstract class TeraPassVariableIntention(private val asHtml: Boolean) : IntentionAction {
    private var name = ""

    override fun getText(): String =
        if (asHtml) "Pass '$name' to the view as markup (with_html)" else "Pass '$name' to the view (data!)"

    override fun getFamilyName(): String = "Tera"
    override fun startInWriteAction(): Boolean = false

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean {
        if (editor == null || file == null || !TeraMiniJinjaIde.isLaravel(file)) return false
        name = TeraMiniJinjaIde.unknownVariable(file, editor.caretModel.offset) ?: return false
        return TeraPassVariable.targets(project, file, name, asHtml).isNotEmpty()
    }

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (editor == null || file == null) return
        val variable = TeraMiniJinjaIde.unknownVariable(file, editor.caretModel.offset) ?: return
        val targets = TeraPassVariable.targets(project, file, variable, asHtml)
        when {
            targets.isEmpty() -> Unit
            targets.size == 1 -> TeraPassVariable.apply(project, targets.single(), variable, asHtml)
            else -> JBPopupFactory.getInstance().createPopupChooserBuilder(targets)
                .setTitle("Pass '$variable' in")
                .setRenderer(SimpleListCellRenderer.create("") { d ->
                    val line = d.site?.let { s -> (FileDocumentManager.getInstance().getDocument(d.file)?.getLineNumber(s.callEnd) ?: 0) + 1 }
                    "${d.file.name}${line?.let { ":$it" }.orEmpty()}  view(\"${d.view}\", ..)"
                })
                .setItemChosenCallback { TeraPassVariable.apply(project, it, variable, asHtml) }
                .createPopup().showInBestPositionFor(editor)
        }
    }
}

class TeraPassVariableDataIntention : TeraPassVariableIntention(asHtml = false)
class TeraPassVariableHtmlIntention : TeraPassVariableIntention(asHtml = true)
