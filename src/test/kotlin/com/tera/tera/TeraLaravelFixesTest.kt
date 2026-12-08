package com.tera.tera

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Quick fixes for Laravel views: create a view that does not exist, pass a variable no handler passes. */
class TeraLaravelFixesTest : BasePlatformTestCase() {

    private fun app(handler: String? = null) {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        handler?.let { myFixture.addFileToProject("src/http/handlers/page.rs", it.trimIndent()) }
    }

    private fun handlerText() = FileDocumentManager.getInstance().getDocument(myFixture.findFileInTempDir("src/http/handlers/page.rs")!!)!!.text

    /** Opens the view with the caret at `<caret>` and returns the available "Pass .." intentions' texts. */
    private fun passIntentions(view: String, textWithCaret: String): List<String> {
        val text = textWithCaret.replace("<caret>", "")
        val existing = myFixture.findFileInTempDir(view)
        val file = if (existing == null) myFixture.addFileToProject(view, text) else {
            com.intellij.openapi.application.runWriteAction { com.intellij.openapi.vfs.VfsUtil.saveText(existing, text) }
            myFixture.psiManager.findFile(existing)!!
        }
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        myFixture.editor.caretModel.moveToOffset(textWithCaret.indexOf("<caret>"))
        return listOf(TeraPassVariableDataIntention(), TeraPassVariableHtmlIntention())
            .filter { it.isAvailable(project, myFixture.editor, myFixture.file) }.map { it.text }
    }

    private fun invoke(intention: TeraPassVariableIntention) = intention.invoke(project, myFixture.editor, myFixture.file)

    // ── a view that does not exist ───────────────────────────────────────────

    fun testMissingViewOffersToCreateIt() {
        app()
        val page = myFixture.addFileToProject("resources/views/page.html", "{% extends \"layouts.app\" %}{% include \"partials.nav\" ignore missing %}")
        val action = TeraExternalAnnotator().collectInformation(page)!!.let { TeraExternalAnnotator().doAnnotate(it) }
            .single { it.message.startsWith("View 'layouts.app' not found") }.actions.single() as TeraCreateViewIntention
        assertEquals("Create view 'layouts.app'", action.text)

        val created = action.create(project)!!
        assertEquals("layouts/app.html", created.path.substringAfter("resources/views/"))
        assertTrue(created.path, created.isValid && created.length == 0L)
        // The view exists now, so the error is gone.
        val again = TeraExternalAnnotator().doAnnotate(TeraExternalAnnotator().collectInformation(page)!!)
        assertTrue(again.toString(), again.none { it.severity == HighlightSeverity.ERROR })
    }

    fun testMissingViewOfANamespaceIsCreatedWhereItsViewsAre() {
        app()
        myFixture.addFileToProject("resources/views/vendor/billing/invoice.html", "")
        val page = myFixture.addFileToProject("resources/views/page.html", "{% include \"billing::receipt\" %}{% include \"nowhere::x\" %}")
        val errors = TeraExternalAnnotator().doAnnotate(TeraExternalAnnotator().collectInformation(page)!!)
        val receipt = errors.single { it.message.contains("billing::receipt") }.actions.single() as TeraCreateViewIntention
        assertTrue(receipt.create(project)!!.path.endsWith("resources/views/vendor/billing/receipt.html"))
        // An unknown namespace has no directory to create it in: no fix.
        assertTrue(errors.single { it.message.contains("nowhere::x") }.actions.isEmpty())
    }

    // ── a variable nobody passes ─────────────────────────────────────────────

    fun testPassVariableIntoData() {
        app("""pub async fn show() -> View { view("pages.x", data! { a => 1 }) }""")
        assertEquals(
            listOf("Pass 'foo' to the view (data!)", "Pass 'foo' to the view as markup (with_html)"),
            passIntentions("resources/views/pages/x.html", "{{ a }} {{ <caret>foo }}"),
        )
        invoke(TeraPassVariableDataIntention().also { it.isAvailable(project, myFixture.editor, myFixture.file) })
        assertEquals("""pub async fn show() -> View { view("pages.x", data! { a => 1, foo }) }""", handlerText())
    }

    fun testPassVariableIntoEmptyDataAndIntoUnit() {
        app("""
            pub async fn one() -> View { view("pages.x", data! {}) }
            pub async fn two() -> View { view("pages.y", ()) }
            pub async fn three() -> View {
                view("pages.z", data! {
                    a => 1,
                })
            }
        """)
        passIntentions("resources/views/pages/x.html", "{{ <caret>foo }}")
        invoke(TeraPassVariableDataIntention().also { it.isAvailable(project, myFixture.editor, myFixture.file) })
        passIntentions("resources/views/pages/y.html", "{{ <caret>bar }}")
        invoke(TeraPassVariableDataIntention().also { it.isAvailable(project, myFixture.editor, myFixture.file) })
        passIntentions("resources/views/pages/z.html", "{{ <caret>baz }}")
        invoke(TeraPassVariableDataIntention().also { it.isAvailable(project, myFixture.editor, myFixture.file) })
        val text = handlerText()
        assertTrue(text, text.contains("""view("pages.x", data! { foo })"""))
        assertTrue(text, text.contains("""view("pages.y", data! { bar })"""))
        assertTrue(text, text.contains("        a => 1,\n        baz,\n    })"))
    }

    fun testPassVariableAsMarkupAppendsWithHtmlAfterTheCall() {
        app("""
            pub async fn show() -> View {
                let mut page = view("pages.x", data! { a => 1 })
                    .with_html("b", b);
                page
            }
        """)
        passIntentions("resources/views/pages/x.html", "{{ <caret>content }}")
        invoke(TeraPassVariableHtmlIntention().also { it.isAvailable(project, myFixture.editor, myFixture.file) })
        assertTrue(handlerText(), handlerText().contains("view(\"pages.x\", data! { a => 1 }).with_html(\"content\", content)\n        .with_html(\"b\", b);"))
    }

    fun testNothingIsOfferedWhereThereIsNothingToPass() {
        app("""pub async fn show() -> View { view("pages.x", data! { a => 1 }) }""")
        for (text in listOf(
            "{{ <caret>a }}",                          // already passed
            "{% set s = 1 %}{{ <caret>s }}",           // set in the template
            "{% for i in xs %}{{ <caret>i }}{% endfor %}", // loop variable
            "{{ <caret>app_name }}",                   // a global
            "{{ <caret>vite(\"a\") }}",                // a function
            "{{ x|<caret>upper }}",                    // a filter
            "{{ x.<caret>field }}",                    // a field
            "{{ f(<caret>name=1) }}",                  // an argument name
            "{{ x is <caret>defined }}",               // a test
            "{% for i in xs %}{{ <caret>loop.index }}{% endfor %}", // loop
            "<p><caret>text</p>",                      // not in a tag
        )) assertEquals(text, emptyList<String>(), passIntentions("resources/views/pages/x.html", text))
        // A view no handler renders has nowhere to put it.
        assertEquals(emptyList<String>(), passIntentions("resources/views/pages/other.html", "{{ <caret>foo }}"))
    }

    fun testASlotThatIsNotDataIsOnlyOfferedAsMarkup() {
        app("""pub async fn show() -> View { view("pages.x", Page { title: "T" }) }""")
        assertEquals(listOf("Pass 'foo' to the view as markup (with_html)"), passIntentions("resources/views/pages/x.html", "{{ <caret>foo }}"))
    }

    fun testTeraTemplatesGetNoPassIntentions() {
        app("""pub async fn show() -> View { view("pages.x", data! {}) }""")
        assertEquals(emptyList<String>(), passIntentions("templates/pages/x.html.tera", "{{ <caret>foo }}"))
    }
}
