package com.tera.tera.rust

import com.intellij.testFramework.fixtures.BasePlatformTestCase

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

    fun testNothingIsMarkedOutsideALaravelCrate() {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nrocket = \"0.5\"\n")
        myFixture.configureByText("main.rs", "fn a() { view(\"pages.new\", ()); }")
        assertTrue(warnings().isEmpty())
    }
}
