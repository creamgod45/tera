package com.tera.tera

import com.intellij.lang.Language
import com.intellij.lang.LanguageParserDefinitions
import com.intellij.lang.html.HTMLLanguage
import com.intellij.lexer.Lexer
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.FileViewProvider
import com.intellij.psi.FileViewProviderFactory
import com.intellij.psi.MultiplePsiFilesPerDocumentFileViewProvider
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.source.PsiFileImpl
import com.intellij.psi.templateLanguages.ConfigurableTemplateLanguageFileViewProvider
import com.intellij.psi.templateLanguages.TemplateDataElementType
import com.intellij.psi.templateLanguages.TemplateDataLanguageMappings
import com.intellij.psi.templateLanguages.TemplateDataModifications
import com.intellij.psi.tree.IElementType

internal fun templateDataLanguage(project: Project?, file: VirtualFile?): Language {
    if (project != null && file != null) {
        val mapped = TemplateDataLanguageMappings.getInstance(project).getMapping(file)
        if (mapped != null && mapped != TeraLanguage) return mapped
    }
    val name = file?.name?.removeSuffix(".tera")
    val type = name?.let { FileTypeManager.getInstance().getFileTypeByFileName(it) }
    val language = (type as? LanguageFileType)?.language
    return language?.takeIf { it != TeraLanguage } ?: HTMLLanguage.INSTANCE
}

class TeraFileViewProvider(
    manager: PsiManager,
    file: VirtualFile,
    physical: Boolean,
    private val dataLanguage: Language = templateDataLanguage(manager.project, file),
) : MultiplePsiFilesPerDocumentFileViewProvider(manager, file, physical),
    ConfigurableTemplateLanguageFileViewProvider {

    companion object {
        val OUTER = IElementType("TERA_OUTER", TeraLanguage)
        private val TEMPLATE_DATA = TeraTemplateDataElementType()
    }

    override fun getBaseLanguage(): Language = TeraLanguage
    override fun getTemplateDataLanguage(): Language = dataLanguage
    override fun getLanguages(): Set<Language> = setOf(baseLanguage, dataLanguage)
    override fun supportsIncrementalReparse(rootLanguage: Language): Boolean = false

    override fun createFile(lang: Language): PsiFile? {
        if (lang !in languages) return null
        val file = LanguageParserDefinitions.INSTANCE.forLanguage(lang)?.createFile(this) ?: return null
        if (lang == dataLanguage && file is PsiFileImpl) file.setContentElementType(TEMPLATE_DATA)
        return file
    }

    override fun getContentElementType(language: Language): IElementType? =
        if (language == dataLanguage) TEMPLATE_DATA else null

    override fun cloneInner(fileCopy: VirtualFile): MultiplePsiFilesPerDocumentFileViewProvider =
        TeraFileViewProvider(manager, fileCopy, false, dataLanguage)
}

class TeraFileViewProviderFactory : FileViewProviderFactory {
    override fun createFileViewProvider(
        file: VirtualFile, language: Language?, manager: PsiManager, eventSystemEnabled: Boolean,
    ): FileViewProvider = TeraFileViewProvider(manager, file, eventSystemEnabled)
}

/**
 * The text the embedded language (HTML, JavaScript, CSS) is parsed from: the template's own markup is cut out of it. A
 * `{{ }}` stands where a value is, as in `window.locale = {{ locale | tojson }};` or `color: {{ color }}`, so a
 * placeholder identifier is put in its place while parsing and removed again afterwards. Without it JavaScript reports
 * "Expression expected". `{% %}` and `{# #}` stand for no value and are only cut out.
 */
private class TeraTemplateDataElementType : TemplateDataElementType(
    "TERA_TEMPLATE_DATA", TeraLanguage, TeraTokenTypes.OUTER_TEXT, TeraFileViewProvider.OUTER,
) {
    override fun collectTemplateModifications(sourceCode: CharSequence, baseLexer: Lexer): TemplateDataModifications {
        // The platform applies these in order, so the placeholder goes right before the range of its `{{`.
        val modifications = TemplateDataModifications()
        baseLexer.start(sourceCode)
        while (true) {
            val type = baseLexer.tokenType ?: break
            com.intellij.openapi.progress.ProgressManager.checkCanceled()
            if (type == TeraTokenTypes.OUTER_TEXT) {
                modifications.addAll(appendCurrentTemplateToken(baseLexer.tokenEnd, baseLexer.tokenSequence))
            } else {
                if (type == TeraTokenTypes.VARIABLE_START) modifications.addRangeToRemove(baseLexer.tokenStart, PLACEHOLDER)
                modifications.addOuterRange(com.intellij.openapi.util.TextRange.create(baseLexer.tokenStart, baseLexer.tokenEnd))
            }
            baseLexer.advance()
        }
        return modifications
    }

    private companion object {
        const val PLACEHOLDER = "TeraPlaceholder"
    }
}

/**
 * Languages injected into a template's HTML, such as the JSON of `<script type="application/ld+json">`, are parsed from
 * the finished HTML tree, where `{{ }}` and `{% %}` are already cut out: `{"name": {{ name | tojson }}, "n": 1}` reaches
 * the JSON parser as `{"name": , "n": 1}`. Their syntax errors are therefore not shown when the injected text sits in
 * template markup. JavaScript and CSS are not affected: they are parsed with a placeholder in the markup's place.
 */
class TeraInjectedErrorFilter : com.intellij.codeInsight.highlighting.HighlightErrorFilter() {
    override fun shouldHighlightErrorElement(element: com.intellij.psi.PsiErrorElement): Boolean {
        val file = element.containingFile ?: return true
        val injections = com.intellij.lang.injection.InjectedLanguageManager.getInstance(file.project)
        if (!injections.isInjectedFragment(file)) return true
        val host = injections.getInjectionHost(file) ?: return true
        if (host.containingFile?.viewProvider !is TeraFileViewProvider) return true
        val range = host.textRange
        val text = host.containingFile.viewProvider.contents
        if (range.endOffset > text.length) return true
        val hostText = text.subSequence(range.startOffset, range.endOffset)
        return !(hostText.contains("{{") || hostText.contains("{%") || hostText.contains("{#"))
    }
}
