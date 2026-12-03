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
}
