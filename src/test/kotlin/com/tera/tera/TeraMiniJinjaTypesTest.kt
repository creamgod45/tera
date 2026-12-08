package com.tera.tera

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Types of the names a Laravel view binds itself: macro parameters, loop variables, `set`; and hover on macros. */
class TeraMiniJinjaTypesTest : BasePlatformTestCase() {

    /** The menu macros of a Laravel for Rust starter: a macro that loops, one that calls itself for the children. */
    private val macros = """
        {% macro menu_link(item) -%}
            {{ cg_link(item.name, item.url, variant="ghost", attrs={"aria-current": "page"} if item.is_active else {}) }}
        {%- endmacro %}

        {% macro menu_entry(item) -%}
            {%- if item.children -%}
                {%- set ns = namespace(links=[menu_link(item)]) -%}
                {%- for child in item.children -%}
                    {%- set ns.links = ns.links + [menu_entry(child)] -%}
                {%- endfor -%}
                {{ cg_dropdown_menu(item.name, items=ns.links | list) }}
            {%- else -%}
                {{ menu_link(item) }}
            {%- endif -%}
        {%- endmacro %}

        {% macro menu_component(items) -%}
            {%- for item in items %}{{ menu_entry(item) }}{% endfor -%}
        {%- endmacro %}
    """.trimIndent()

    private val dashboard = """
        {% extends "layouts.site" %}
        {% block content %}
            {% from "layouts.macros" import menu_component %}
            <nav>{{ menu_component(menu) }}</nav>
        {% endblock %}
    """.trimIndent()

    private val menuItem: TeraType.Struct by lazy {
        val fields = mutableListOf<TeraField>()
        val struct = TeraType.Struct("MenuItem", fields)
        fields += TeraField("url", TeraType.Scalar("string"), "String")
        fields += TeraField("name", TeraType.Scalar("string"), "String")
        fields += TeraField("is_active", TeraType.Scalar("bool"), "bool")
        fields += TeraField("children", TeraType.ArrayOf(struct), "Vec<MenuItem>")
        struct
    }

    private val shared by lazy { TeraContextResult(listOf(TeraField("menu", TeraType.ArrayOf(menuItem), "Vec<MenuItem>")), complete = false) }

    private val env by lazy {
        TeraMiniJinjaEnv(context = shared, callers = { listOf(TeraMacroCaller("dashboard", dashboard, shared, setOf("layouts.macros"))) })
    }

    /** What hovering [word] (its [nth] occurrence, from 0) shows, as quick info. */
    private fun hover(word: String, nth: Int = 0, text: String = macros, env: TeraMiniJinjaEnv = this.env): String? {
        var at = -1
        repeat(nth + 1) { at = Regex("""\b${Regex.escape(word)}\b""").findAll(text).elementAt(it).range.first }
        return when (val ref = TeraMiniJinjaAnalysis.refAt(text, at + 1, env)) {
            is TeraMiniJinjaAnalysis.Ref.Variable -> "${ref.field.name}: ${ref.field.rustType ?: ref.field.type.display()}"
            is TeraMiniJinjaAnalysis.Ref.Macro -> ref.def.params.joinToString(", ", "macro ${ref.def.name}(", ")") { p ->
                val f = ref.params.first { it.name == p.name }
                "${p.name}: ${f.rustType ?: f.type.display()}"
            }
            is TeraMiniJinjaAnalysis.Ref.Builtin -> "builtin ${ref.ref.def.name}"
            is TeraMiniJinjaAnalysis.Ref.Parameter -> "parameter ${ref.token.text} of ${ref.callee}"
            null -> null
        }
    }

    fun testParameterTypeComesFromTheViewThatImportsTheMacro() {
        assertNull(hover("items"))   // `items=` names an argument (of a function this env does not register), not the variable
        
        assertEquals("items: Vec<MenuItem>", hover("items", 1))                 // menu_component(items)
        assertEquals("items: Vec<MenuItem>", hover("items", 2))                 // for item in items
    }

    fun testLoopVariableIsAnElementOfWhatItLoopsOver() {
        // `for item in items` in menu_component: the occurrence after the last `{% macro`.
        val at = macros.lastIndexOf("for item in") + "for ".length
        val ref = TeraMiniJinjaAnalysis.refAt(macros, at + 1, env) as TeraMiniJinjaAnalysis.Ref.Variable
        assertEquals("MenuItem", ref.field.rustType)
        assertEquals("child: MenuItem", hover("child"))
    }

    fun testParametersOfMacrosCalledFromOtherMacrosAndThemselves() {
        assertEquals("macro menu_entry(item: MenuItem)", hover("menu_entry"))
        assertEquals("macro menu_link(item: MenuItem)", hover("menu_link"))
        assertEquals("item: MenuItem", hover("item"))                           // the parameter of menu_link
    }

    fun testFieldsOfATypedParameter() {
        assertEquals("name: String", hover("name"))                             // item.name
        assertEquals("children: Vec<MenuItem>", hover("children"))              // item.children
        assertEquals("is_active: bool", hover("is_active"))
    }

    fun testFieldsAreCompletedAfterALoopVariable() {
        val text = macros.replace("{{ menu_entry(item) }}{% endfor", "{{ item. }}{% endfor")
        val offset = text.indexOf("{{ item. }}") + "{{ item.".length
        val names = TeraMiniJinjaAnalysis.complete(text, offset, env)!!.suggestions.map { it.text }
        assertEquals(listOf("url", "name", "is_active", "children"), names)
    }

    fun testNamespaceIsShownAsOne() {
        assertEquals("ns: namespace", hover("ns"))
    }

    private fun fieldAt(text: String, offset: Int, env: TeraMiniJinjaEnv = this.env): TeraField =
        (TeraMiniJinjaAnalysis.refAt(text, offset + 1, env) as TeraMiniJinjaAnalysis.Ref.Variable).field

    /** `ns.links + [..]` is an iterator: MiniJinja's `+` of two lists joins them lazily. */
    fun testNamespaceAttributeBuiltWithPlusIsAnIterator() {
        val links = fieldAt(macros, macros.indexOf("ns.links | list") + "ns.".length)
        assertEquals("iterator<html>", links.type.display())
        assertTrue(links.doc!!, "| list" in links.doc!!)
        // `namespace(links=[menu_link(item)])`: a list of what the macro renders, before the loop adds to it.
        val text = macros.replace("{%- set ns.links = ns.links + [menu_entry(child)] -%}", "")
        assertEquals("array<html>", fieldAt(text, text.indexOf("ns.links | list") + "ns.".length).type.display())
    }

    private val dropdown = TeraCustomBuiltin("function", BuiltinDef("cg_dropdown_menu", "a dropdown menu", listOf(
        BuiltinParam("label", true, null, "", "str | html", keyword = false),
        BuiltinParam("items", false, "[]", "", "list<html>", keyword = true),
    ), positional = true), null)

    fun testAnIteratorPassedForAListIsReportedAndFixedWithPipeList() {
        val withDropdown = TeraMiniJinjaEnv(custom = listOf(dropdown), context = shared)
        val text = macros.replace("items=ns.links | list", "items=ns.links")
        val found = TeraMiniJinjaAnalysis.check(text, withDropdown).filter { "| list" in it.message }
        assertEquals(found.map { it.message }.toString(), 1, found.size)
        assertEquals("ns.links", text.substring(found[0].range.startOffset, found[0].range.endOffset))
        assertTrue(found[0].fixes.single().applyTo(text).contains("items=ns.links | list)"))
        // With `| list` there is nothing to report.
        assertTrue(TeraMiniJinjaAnalysis.check(macros, withDropdown).none { "| list" in it.message })
    }

    fun testWithoutCallersAParameterIsShownWithoutAType() {
        val alone = TeraMiniJinjaEnv(context = shared)
        assertEquals("macro menu_component(items: any)", hover("menu_component", env = alone))
        assertEquals("items: any", hover("items", 1, env = alone))
    }

    fun testAnImportedMacroIsAMacroInTheViewThatCallsIt() {
        val file = myFixture.configureByText("x.txt", "")
        val withMacros = TeraMiniJinjaEnv(context = shared, templates = { name ->
            if (name == "layouts.macros") listOf(file.virtualFile to TeraSymbolScanner.scan(macros).macros) else null
        })
        assertEquals("macro menu_component(items: any)", hover("menu_component", 0, dashboard, withMacros))   // from .. import
        assertEquals("macro menu_component(items: any)", hover("menu_component", 1, dashboard, withMacros))   // the call
    }

    fun testNameOfAMacroArgumentShowsTheParameter() {
        val text = macros.replace("{{ menu_entry(item) }}", "{{ menu_entry(item=item) }}")
        val at = text.indexOf("menu_entry(item=") + "menu_entry(".length
        val ref = TeraMiniJinjaAnalysis.refAt(text, at + 1, env) as TeraMiniJinjaAnalysis.Ref.Parameter
        assertEquals("menu_entry", ref.callee)
        assertEquals("MenuItem", ref.type)
        assertEquals("required", ref.kind)
    }

    /** The shape of cg-component's `jinja.rs`: arguments in the signature and in `kwargs.get`, some going to helpers. */
    private val jinja = """
        pub fn register(environment: &mut Environment) {
            environment.add_function("cg_dropdown_menu", dropdown_menu);
        }

        /// `cg_dropdown_menu(label, items=[], color=, open=, attrs={})`
        fn dropdown_menu(label: Value, kwargs: Kwargs) -> Result<Value, Error> {
            let mut menu = DropdownMenu::new(content(&label));
            if let Some(items) = kwargs.get::<Option<Value>>("items")? {
                for html in html_seq(&items)? {
                    menu = menu.push_html(html);
                }
            }
            if let Some(color) = kwargs.get::<Option<&str>>("color")? {
                menu = menu.color(parse(color)?);
            }
            if let Some(open) = kwargs.get::<Option<bool>>("open")? {
                menu = menu.open(open);
            }
            let attrs = attributes(kwargs.get::<Option<Value>>("attrs")?)?;
            Ok(safe(menu.attributes(attrs)))
        }
    """.trimIndent()

    private fun laravelView(text: String): com.intellij.psi.PsiFile {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        myFixture.addFileToProject("src/jinja.rs", jinja)
        return myFixture.addFileToProject("resources/views/page.html", text)
    }

    fun testRegisteredFunctionArgumentsHaveTypesAndHowTheyArePassed() {
        val view = laravelView("""{{ cg_dropdown_menu("More", items=[cg_link("a", "/a")], color="neutral", open=true, attrs={}) }}""")
        val params = TeraMiniJinjaIde.env(view)!!.custom.single { it.def.name == "cg_dropdown_menu" }.def.params
        assertEquals(
            listOf("label: str | html", "items: list<html>", "color: str", "open: bool", "attrs: map"),
            params.map { "${it.name}: ${it.type}" },
        )
        val html = TeraMiniJinjaIde.documentation(view, view.text.indexOf("cg_dropdown_menu") + 1)!!
        assertTrue(html, "<code>label</code>: <code>str | html</code> – required, positional" in html)
        assertTrue(html, "<code>items</code>: <code>list&lt;html&gt;</code> – optional, default <code>[]</code>, keyword" in html)
        assertFalse(html, "positional argument" in html)
    }

    fun testNameOfARegisteredFunctionArgumentShowsTheParameter() {
        val view = laravelView("""{{ cg_dropdown_menu("More", items=[], color="neutral") }}""")
        assertEquals("(parameter of cg_dropdown_menu) items: list<html>", TeraMiniJinjaIde.quickInfo(view, view.text.indexOf("items") + 1))
        assertEquals("(parameter of cg_dropdown_menu) color: str", TeraMiniJinjaIde.quickInfo(view, view.text.indexOf("color") + 1))
        val html = TeraMiniJinjaIde.documentation(view, view.text.indexOf("items") + 1)!!
        assertTrue(html, "Argument of function <code>cg_dropdown_menu</code> – optional, default <code>[]</code>, keyword." in html)
    }

    fun testCallOfAMacroOfThisViewGoesToItsDefinition() {
        val call = macros.indexOf("menu_entry(child)")
        val target = TeraMiniJinjaAnalysis.definitionsAt(macros, call + 1, env).single()
        assertNull(target.file)
        assertEquals(macros.indexOf("menu_entry(item) -%}"), target.offset)
    }

    fun testDefinitionOfAMacroListsItsCallsInThisView() {
        val at = macros.indexOf("menu_entry(item) -%}") + 1
        val targets = TeraMiniJinjaAnalysis.definitionsAt(macros, at, env)
        assertEquals(listOf(macros.indexOf("menu_entry(child)"), macros.indexOf("menu_entry(item) }}")), targets.map { it.offset })
    }

    /** The views that import a macro file are found, so its parameters get their types in the IDE too. */
    fun testCallersAreTheViewsThatImportTheFile() {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        myFixture.addFileToProject("resources/views/dashboard.html", dashboard)
        myFixture.addFileToProject("resources/views/other.html", "<p>{{ x }}</p>")
        val file = myFixture.addFileToProject("resources/views/layouts/macros.html", macros)
        val callers = TeraMiniJinjaIde.env(file)!!.callers()
        assertEquals(listOf("dashboard"), callers.map { it.name })
        assertEquals(setOf("layouts.macros"), callers.single().paths)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        assertEquals("(macro) menu_component(items)", TeraMiniJinjaIde.quickInfo(file, macros.indexOf("menu_component") + 1))

        // From the definition, Cmd/Ctrl+click lists the call in dashboard.html; the gutter says the same.
        val usage = TeraMiniJinjaAnalysis.definitionsAt(macros, macros.indexOf("menu_component") + 1, TeraMiniJinjaIde.env(file)!!).single()
        assertEquals("dashboard.html", usage.file?.name)
        assertEquals(dashboard.indexOf("menu_component(menu)"), usage.offset)
        val gutters = myFixture.findAllGutters().mapNotNull { it.tooltipText }
        assertTrue(gutters.toString(), "1 usage of macro menu_component" in gutters)
        assertTrue(gutters.toString(), "2 usages of macro menu_entry" in gutters)
    }
}
