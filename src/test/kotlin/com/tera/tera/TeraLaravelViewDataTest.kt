package com.tera.tera

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** What the handlers of a Laravel for Rust application hand to a view, read from the Rust code. */
class TeraLaravelViewDataTest : BasePlatformTestCase() {

    private fun names(handler: String, view: String): List<String> {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        myFixture.addFileToProject("src/http/handlers/page.rs", handler)
        val file = myFixture.addFileToProject("resources/views/$view.html", "<p>{{ x }}</p>")
        return TeraMiniJinjaIde.env(file)!!.context?.variables?.map { it.name }.orEmpty().sorted()
    }

    /** The shape of `table_demo.rs` in CGWebFrameworkRust: more markup is added to the view in a later statement. */
    fun testMarkupAddedInLaterStatementsIsFound() {
        val found = names("""
            pub async fn index(auth: Auth<User>, request: Request) -> laravel::Result<View> {
                let table_request = TableRequest::new();
                let mut page = view("pages.table-demo", data! {}).with_html("content", table_demo::make(&table_request));

                // Linker needs a login.
                if let Some(user) = auth.user().await? {
                    let stateless = mount(&user).await?;
                    page = page
                        .with_html("stateless_attrs", Html::raw(stateless.html()))
                        .with_html("stateful_attrs", Html::raw(stateful.html()));
                }

                Ok(page)
            }
        """.trimIndent(), "pages/table-demo")
        assertEquals(listOf("content", "stateful_attrs", "stateless_attrs"), found)
    }

    fun testOtherShapesOfTheSameIdea() {
        assertEquals(listOf("a", "b", "c", "d"), names("""
            pub async fn show() -> View {
                let page = view("pages.x", data! { a => 1 });
                let page = page.with_html("b", Html::raw("b"));
                let mut v = page;
                page.with_html("c", Html::raw("c")).with_html("d", Html::raw("d"))
            }
        """.trimIndent(), "pages/x"))
    }

    fun testAnotherVariableOrAnotherFunctionIsNotMixedIn() {
        assertEquals(listOf("a"), names("""
            pub async fn one() -> View {
                let mut page = view("pages.x", data! { a => 1 });
                Ok(page)
            }

            pub async fn two() -> View {
                let mut other = view("pages.y", data! { b => 1 });
                other = other.with_html("c", Html::raw("c"));
                let page = something_else();
                page.with_html("d", Html::raw("d"))
            }
        """.trimIndent(), "pages/x"))
    }

    fun testDataKeysOfAViewThatIsNotBoundAreStillRead() {
        assertEquals(listOf("html", "title"), names("""
            pub async fn show() -> View {
                view("pages.x", data! { title => "T" }).with_html("html", Html::raw("x"))
            }
        """.trimIndent(), "pages/x"))
    }

    /** Cmd/Ctrl+click on a variable of the view opens the Rust code that passes it. */
    fun testGoToDeclarationOpensTheRustCodeThatPassesTheVariable() {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        myFixture.addFileToProject("src/http/handlers/showcase.rs", """
            pub async fn show(Query(query): Query<ShowcaseQuery>) -> View {
                let mut page = view("showcase", data! { selected => selected.as_str(), count })
                    .with_html("color_picker", color_picker(selected));
                if let Some(user) = auth.user().await? {
                    page = page.with_html("stateless_attrs", Html::raw(user.html()));
                }
                page
            }
        """.trimIndent())
        val text = "{{ cg_badge(selected, color=selected) }} {{ color_picker }} {{ stateless_attrs }} {{ count }} {{ nothing }}" +
            "{% set local = 1 %}{{ local }}"
        val file = myFixture.addFileToProject("resources/views/showcase.html", text)
        val env = TeraMiniJinjaIde.env(file)!!

        fun targets(word: String, nth: Int = 0): List<String> {
            var at = -1
            repeat(nth + 1) { at = text.indexOf(word, at + 1) }
            // Where it opens: the file and the text at the offset it navigates to (the Rust plugin's leaf is the whole string literal).
            return TeraMiniJinjaAnalysis.definitionsAt(text, at + 1, env).map { t ->
                val e = t.element!!
                "${e.containingFile.name}:${e.containingFile.text.substring(e.textOffset).removePrefix("\"").take(word.length)}"
            }
        }

        assertEquals(listOf("showcase.rs:selected"), targets("selected"))              // data! { selected => .. }
        assertEquals(listOf("showcase.rs:count"), targets("count"))                    // shorthand `count`
        assertEquals(listOf("showcase.rs:color_picker"), targets("color_picker"))  // with_html in the same statement
        assertEquals(listOf("showcase.rs:stateless_attrs"), targets("stateless_attrs")) // with_html in a later statement
        assertEquals(emptyList<String>(), targets("nothing"))                          // not passed anywhere
        assertEquals(emptyList<String>(), targets("local"))                            // set in the template
        assertEquals(emptyList<String>(), targets("color", 0))                         // `color=` names an argument
    }

    /** `view::share` in a middleware and `views.share` in `with_views` reach every view, even one no handler renders. */
    fun testSharedVariablesAreKnownToEveryView() {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        myFixture.addFileToProject("src/http/view_compose/menu.rs", """
            #[middleware]
            pub async fn share_menu(request: Request, next: Next) -> laravel::Result<Response> {
                let items = build(request.uri().path());
                laravel::view::share("menu", items);
                Ok(next.run(request).await)
            }
        """.trimIndent())
        myFixture.addFileToProject("src/app.rs", """
            pub fn configure() {
                Application::configure().with_views(|views, config| {
                    views.share("support_email", config.mail.from.email());
                })
            }
        """.trimIndent())
        val file = myFixture.addFileToProject("resources/views/pages/none.html", "<p>{{ menu }} {{ support_email }}</p>")
        val env = TeraMiniJinjaIde.env(file)!!
        assertEquals(listOf("menu", "support_email"), env.context?.variables?.map { it.name }.orEmpty().sorted())
        assertNull(TeraMiniJinjaAnalysis.unknownVariableAt(file.text, file.text.indexOf("menu") + 1, env))
        // Go to Declaration lands on the share call.
        assertEquals(1, env.variableTargets("menu").size)
    }
}
