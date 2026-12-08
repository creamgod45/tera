package com.tera.tera.rust

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.tera.tera.TeraType

/** `view("name", ..)` in the Rust code of a Laravel for Rust crate. Run with -PrustRoverHome=<RustRover.app>. */
class TeraRustViewTest : BasePlatformTestCase() {

    private fun crate() {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        myFixture.addFileToProject("resources/views/home.html", "")
    }

    private fun warnings() = myFixture.doHighlighting().filter { it.description?.startsWith("View '") == true }

    fun testMissingViewIsMarkedAndCanBeCreated() {
        crate()
        myFixture.configureByText("main.rs", """
            fn a() {
                view("home", ());
                view("pages.<caret>new", ());
                route.view("/about", "other");
                assert_view_is("elsewhere");
            }
        """.trimIndent())
        val found = warnings()
        assertEquals(found.map { it.description }.toString(), 1, found.size)
        assertTrue(found.single().description, found.single().description.startsWith("View 'pages.new' not found (resources/views/pages/new.html)"))

        val fix = myFixture.filterAvailableIntentions("Create view 'pages.new'").single()
        myFixture.launchAction(fix)
        assertNotNull(myFixture.findFileInTempDir("resources/views/pages/new.html"))
        // The view is there now, so the mark is gone.
        assertTrue(warnings().isEmpty())
    }

    /** `view::share("menu", items)`: the variable gets the type of `items`, as Rust writes it, instead of `any`. */
    fun testSharedVariableHasTheTypeOfTheSharedValue() {
        crate()
        myFixture.addFileToProject("src/http/view_compose/menu.rs", """
            // The light test project has no standard library; this stands in for std's Vec.
            pub struct Vec<T>(T);
            #[derive(Serialize)]
            pub struct MenuItem { pub url: String, pub is_active: bool, pub children: Vec<MenuItem> }
            pub fn build(path: &str) -> Vec<MenuItem> { loop {} }
            #[middleware]
            pub async fn share_menu(request: Request, next: Next) -> laravel::Result<Response> {
                let items = build(request.uri().path());
                laravel::view::share("menu", items);
                Ok(next.run(request).await)
            }
        """.trimIndent())
        val view = myFixture.addFileToProject("resources/views/dashboard.html", "<nav>{{ menu }}</nav>")
        val menu = com.tera.tera.TeraMiniJinjaIde.env(view)!!.context!!.variables.single { it.name == "menu" }
        assertEquals("Vec<MenuItem>", menu.rustType)
        assertEquals("array<MenuItem>", menu.type.display())
        assertEquals(listOf("url", "is_active", "children"), ((menu.type as TeraType.ArrayOf).element as TeraType.Struct).fields.map { it.name })
        assertEquals("(variable) menu: Vec<MenuItem>", com.tera.tera.TeraMiniJinjaIde.quickInfo(view, view.text.indexOf("menu") + 1))
    }

    fun testNothingIsMarkedOutsideALaravelCrate() {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nrocket = \"0.5\"\n")
        myFixture.configureByText("main.rs", "fn a() { view(\"pages.new\", ()); }")
        assertTrue(warnings().isEmpty())
    }
}
