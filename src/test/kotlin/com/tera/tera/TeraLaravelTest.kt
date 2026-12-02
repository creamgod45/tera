package com.tera.tera

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Laravel for Rust views: `.html` under `resources/` of a crate depending on `laravel-rust` are MiniJinja templates,
 * handled apart from Tera ([TeraMode.LARAVEL]).
 */
class TeraLaravelTest : BasePlatformTestCase() {

    override fun tearDown() {
        try {
            TeraSettings.getInstance(project).state.mode = "auto"
        } finally {
            super.tearDown()
        }
    }

    private fun app() {
        myFixture.addFileToProject("Cargo.toml", """
            [package]
            name = "CGWebFrameworkRust"

            [dependencies]
            cg-component = { path = "crates/cg-component" }
            laravel-rust = { version = "0.1", features = ["database-sqlite"] }
        """.trimIndent())
        myFixture.addFileToProject("crates/cg-component/Cargo.toml", "[package]\nname = \"cg-component\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        myFixture.addFileToProject("crates/cg-component/src/jinja.rs", JINJA_RS)
        myFixture.addFileToProject("src/http/handlers/component_showcase.rs", HANDLER_RS)
        myFixture.addFileToProject("src/http/handlers/posts.rs", "pub async fn index() -> View { todo!() }\npub async fn show(post: Post) -> View { todo!() }\n")
        myFixture.addFileToProject("resources/views/layouts/site.html", SITE_HTML)
        myFixture.addFileToProject("resources/views/app.html", APP_HTML)
        myFixture.addFileToProject("resources/css/site.css", "")
        myFixture.addFileToProject("resources/js/app.tsx", "")
    }

    private fun view(path: String, text: String): PsiFile {
        val existing = myFixture.findFileInTempDir(path)
        if (existing == null) return myFixture.addFileToProject(path, text)
        com.intellij.openapi.application.runWriteAction { com.intellij.openapi.vfs.VfsUtil.saveText(existing, text) }
        return myFixture.psiManager.findFile(existing)!!
    }

    private fun problems(file: PsiFile, minimum: HighlightSeverity = HighlightSeverity.WARNING): List<String> {
        val env = TeraMiniJinjaIde.env(file) ?: error("${file.name} is not in Laravel mode")
        return TeraMiniJinjaAnalysis.check(file.text, env).filter { it.severity >= minimum }.map { "${it.message} @ ${file.text.substring(it.range.startOffset, it.range.endOffset)}" }
    }

    private fun completions(path: String, textWithCaret: String): List<String> {
        val file = view(path, textWithCaret.replace("<caret>", ""))
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        myFixture.editor.caretModel.moveToOffset(textWithCaret.indexOf("<caret>"))
        myFixture.completeBasic()
        return myFixture.lookupElementStrings.orEmpty()
    }

    // ── mode ─────────────────────────────────────────────────────────────────

    fun testViewsOfALaravelCrateAreTemplatesInLaravelMode() {
        app()
        val showcase = view("resources/views/showcase.html", SHOWCASE_HTML)
        assertTrue(showcase is TeraFile)
        val info = TeraModes.forFile(showcase)
        assertEquals(TeraMode.LARAVEL, info.mode)
        assertTrue(info.source, info.source.contains("laravel-rust"))
    }

    fun testHtmlOutsideALaravelCrateIsNotTouched() {
        myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\ntera = \"2\"\n")
        val html = myFixture.addFileToProject("resources/views/a.html", "<p>{{ x }}</p>")
        assertFalse(html is TeraFile)
    }

    fun testTeraTemplatesInTheSameCrateStayTera() {
        app()
        val tera = myFixture.addFileToProject("templates/page.html.tera", "{{ x }}")
        assertEquals(TeraMode.TERA, TeraModes.forFile(tera).mode)
        assertNull(TeraMiniJinjaIde.env(tera))
    }

    fun testSettingsCanForceTera() {
        app()
        val showcase = view("resources/views/showcase.html", SHOWCASE_HTML)
        TeraSettings.getInstance(project).state.mode = "tera"
        assertEquals(TeraMode.TERA, TeraModes.forFile(showcase).mode)
    }

    // ── the real views of the application ────────────────────────────────────

    fun testTheApplicationsViewsHaveNoProblems() {
        app()
        val showcase = view("resources/views/showcase.html", SHOWCASE_HTML)
        assertEquals(emptyList<String>(), problems(showcase))
        assertEquals(emptyList<String>(), problems(myFixture.psiManager.findFile(myFixture.findFileInTempDir("resources/views/app.html"))!!))
        assertEquals(emptyList<String>(), problems(myFixture.psiManager.findFile(myFixture.findFileInTempDir("resources/views/layouts/site.html"))!!))
    }

    fun testHighlightingShowsNoErrorsInARealView() {
        app()
        val showcase = view("resources/views/showcase.html", SHOWCASE_HTML)
        myFixture.configureFromExistingVirtualFile(showcase.virtualFile)
        val errors = myFixture.doHighlighting().filter { it.severity >= HighlightSeverity.WARNING }.map { it.description }
        assertEquals(emptyList<String>(), errors)
    }

    /** The IDE runs doAnnotate on a background thread without read access, so it must not read files or PSI. */
    fun testAnnotatingRunsWithoutReadAccess() {
        app()
        view("resources/views/components.html", "{% macro button(label) %}{% endmacro %}")
        val page = view("resources/views/page.html", "{% extends \"layouts.site\" %}{% import \"components\" as ui %}" +
            "{% from \"components\" import nope %}{% include \"partials.gone\" %}{{ ui.button(\"x\") }}")
        val annotator = TeraExternalAnnotator()
        val input = annotator.collectInformation(page)!!
        val errors = com.intellij.openapi.application.ApplicationManager.getApplication()
            .executeOnPooledThread<List<TeraError>> { annotator.doAnnotate(input) }
            .get(30, java.util.concurrent.TimeUnit.SECONDS)
            .map { it.message }
        assertTrue(errors.toString(), errors.any { it.startsWith("View 'partials.gone' not found") })
        assertTrue(errors.toString(), errors.any { it.contains("defines no macro 'nope'") })
        assertTrue(errors.toString(), errors.none { it.contains("layouts.site") || it.contains("'button'") })
    }

    fun testDataKeysSkipEscapedQuotesAndCommasInStrings() {
        val statement = "data! { title => \"say \\\"hi, there\\\"\", count, items => vec![\"a, b\"], last => 1 })"
        assertEquals(listOf("title", "count", "items", "last"), TeraLaravel.dataKeys(statement))
    }

    fun testViewNamesCannotLeaveTheViewsDirectory() {
        for (name in listOf("../../secret.html", "a/../b.html", "../x", "/etc/passwd.html", "")) {
            assertNull(name, TeraLaravel.relativePath(name))
        }
        assertEquals("users/index.html", TeraLaravel.relativePath("users.index"))
        assertEquals("users/index.html", TeraLaravel.relativePath("users/index.html"))
    }

    fun testFunctionsTheApplicationRegistersAreKnownWithTheirArguments() {
        app()
        val registered = TeraLaravel.index(project).registered
        val badge = registered.single { it.def.name == "cg_badge" }
        assertEquals("function", badge.kind)
        assertEquals(listOf("label", "color", "size", "icon", "rounded", "attrs"), badge.def.params.map { it.name })
        assertTrue(badge.def.params[0].required)
        assertFalse(badge.def.params[1].required)
        assertNotNull(badge.target)
        assertTrue(registered.any { it.def.name == "cg_button" } && registered.any { it.def.name == "cg_icon" })
    }

    fun testDataHandlersPassIsTheViewsContext() {
        app()
        val showcase = view("resources/views/showcase.html", SHOWCASE_HTML)
        val env = TeraMiniJinjaIde.env(showcase)!!
        assertEquals(setOf("selected", "color_badges", "color_picker"), env.context!!.variables.map { it.name }.toSet())
        assertFalse(env.context!!.complete)
    }

    // ── the examples of laravel.com/rust/docs/templates ──────────────────────

    fun testEveryExampleOfTheTemplatesGuideIsValid() {
        app()
        view("resources/views/components.html", """
            {% macro button(label, type="button", variant="primary") %}
                <button type="{{ type }}" class="button button-{{ variant }}">{{ label }}</button>
            {% endmacro %}
            {% macro card(title) %}
                <section class="card"><h2>{{ title }}</h2>{{ caller() }}</section>
            {% endmacro %}
        """.trimIndent())
        view("resources/views/components/button.html", """
            {% macro button(variant="primary", attrs={}) -%}
                <button {{ attributes(attrs).merge(
                    type="button",
                    class=["btn", {"btn-primary": variant == "primary", "btn-ghost": variant == "ghost"}]
                ) }}>{{ caller() }}</button>
            {%- endmacro %}
            {% macro icon_button(icon, attrs={}) -%}
                {% call button(attrs=attributes(attrs).merge({"aria-label": icon}, class="icon-button")) %}
                    <i class="icon-{{ icon }}"></i>
                {% endcall %}
            {%- endmacro %}
        """.trimIndent())
        view("resources/views/partials/nav.html", "<nav></nav>")
        view("resources/views/partials/header.html", "<h2>{{ heading }}</h2>")
        val page = view("resources/views/users/index.html", GUIDE_EXAMPLES)
        assertEquals(emptyList<String>(), problems(page))
    }

    // ── problems ─────────────────────────────────────────────────────────────

    fun testStructureErrors() {
        app()
        val found = problems(view("resources/views/bad.html", """
            {% for u in users %}{% endif %}
            {% if a %}{% else %}{% else %}
            {% endfor %}
            {% break %}
            {% switch x %}
            {% call ui.card("x") %}
        """.trimIndent()), HighlightSeverity.ERROR)
        assertTrue(found.toString(), found.any { it.startsWith("'{% endif %}' without an opening") })
        assertTrue(found.toString(), found.any { it.startsWith("'{% break %}' outside") })
        assertTrue(found.toString(), found.any { it.startsWith("Unknown tag 'switch'") })
        assertTrue(found.toString(), found.any { it.startsWith("'{% call %}' is not closed") })
    }

    fun testUnknownNamesAndMissingViews() {
        app()
        val found = problems(view("resources/views/bad.html", """
            {% extends "layouts.missing" %}
            {% include "partials.promo" ignore missing %}
            {{ name|shout }} {{ x is blank }} {{ get_random(start=1, end=2) }} {{ csrf_field() }}
            {% from "layouts.site" import nothing_here %}
        """.trimIndent()))
        assertTrue(found.toString(), found.any { it.startsWith("View 'layouts.missing' not found (resources/views/layouts/missing.html)") })
        assertTrue(found.toString(), found.none { it.contains("partials.promo") })
        assertTrue(found.toString(), found.any { it.startsWith("Unknown filter 'shout'") })
        assertTrue(found.toString(), found.any { it.startsWith("Unknown test 'blank'") })
        // A Tera function is not a MiniJinja one.
        assertTrue(found.toString(), found.any { it.startsWith("Unknown function 'get_random'") })
        assertTrue(found.toString(), found.none { it.contains("csrf_field") })
        assertTrue(found.toString(), found.any { it.contains("defines no macro 'nothing_here'") })
    }

    fun testRawBlocksAreNotAnalysed() {
        app()
        assertEquals(emptyList<String>(), problems(view("resources/views/raw.html", "{% raw %}<div>{{ name|vue_filter }} {% weird %}</div>{% endraw %}")))
    }

    // ── completion ───────────────────────────────────────────────────────────

    fun testFunctionCompletionOffersLaravelHelpersAndRegisteredFunctionsButNotTera() {
        app()
        val items = completions("resources/views/c.html", "{{ <caret> }}")
        for (name in listOf("vite", "vite_react_refresh", "route", "url", "csrf_field", "csrf_token", "old", "error", "session", "head", "attributes", "range", "namespace", "cg_badge", "cg_button", "app_name", "errors")) {
            assertTrue(name, name in items)
        }
        for (tera in listOf("get_random", "get_env", "now", "throw")) assertFalse(tera, tera in items)
    }

    fun testFilterAndTestCompletion() {
        app()
        val filters = completions("resources/views/c.html", "{{ post.created_at|<caret> }}")
        for (name in listOf("date", "for_humans", "compact_for_humans", "js", "safe", "tojson", "selectattr", "dictsort")) assertTrue(name, name in filters)
        assertFalse("Tera's filesizeformat", "filesizeformat" in filters)
        val tests = completions("resources/views/c.html", "{% if x is <caret> %}{% endif %}")
        for (name in listOf("defined", "none", "divisibleby", "startingwith", "mapping")) assertTrue(name, name in tests)
    }

    fun testTagCompletionHasMiniJinjaTags() {
        app()
        val tags = completions("resources/views/c.html", "{% <caret> %}")
        for (name in listOf("call", "with", "from", "autoescape", "macro", "extends")) assertTrue(name, name in tags)
        assertFalse("Tera 2's component tag", "component" in tags)
    }

    fun testViewNamesRoutesAndAssets() {
        app()
        assertTrue(completions("resources/views/c.html", "{% extends \"<caret>\" %}").containsAll(listOf("layouts.site", "app")))
        assertTrue(completions("resources/views/c.html", "{{ route(\"<caret>\") }}").containsAll(listOf("posts::show", "posts::index", "component_showcase::show")))
        assertTrue(completions("resources/views/c.html", "{{ vite(\"<caret>\") }}").containsAll(listOf("resources/css/site.css", "resources/js/app.tsx")))
    }

    fun testMembers() {
        app()
        assertTrue(completions("resources/views/c.html", "{{ attributes(attrs).<caret> }}").containsAll(listOf("merge", "only", "except", "has", "get")))
        assertTrue(completions("resources/views/c.html", "{% for x in xs %}{{ loop.<caret> }}{% endfor %}").containsAll(listOf("index", "first", "last", "cycle")))
        view("resources/views/components.html", "{% macro button(label) %}{% endmacro %}{% macro card(title) %}{% endmacro %}")
        assertTrue(completions("resources/views/c.html", "{% import \"components\" as ui %}{{ ui.<caret> }}").containsAll(listOf("button", "card")))
        assertTrue(completions("resources/views/c.html", "{{ page.<caret> }}").contains("component"))
    }

    fun testViewDataIsCompleted() {
        app()
        val items = completions("resources/views/showcase.html", "{{ <caret> }}")
        assertTrue(items.toString(), items.containsAll(listOf("selected", "color_badges", "color_picker")))
    }

    fun testTeraTemplatesDoNotGetLaravelHelpers() {
        app()
        val items = completions("templates/page.html.tera", "{{ <caret> }}")
        assertFalse("vite" in items)
        assertFalse("csrf_field" in items)
    }

    // ── resolution, documentation, navigation ────────────────────────────────

    fun testViewNamesResolveTheLaravelWay() {
        app()
        val from = view("resources/views/showcase.html", SHOWCASE_HTML).virtualFile
        assertEquals("site.html", TeraTemplateResolver.resolve(from, "layouts.site")?.name)
        assertEquals("site.html", TeraTemplateResolver.resolve(from, "layouts/site.html")?.name)
        assertNull(TeraTemplateResolver.resolve(from, "layouts.nope"))
        val rust = myFixture.findFileInTempDir("src/http/handlers/component_showcase.rs")
        assertEquals("showcase.html", TeraTemplateRoots.resolve(project, rust, "showcase").single().first.name)
    }

    fun testVendorNamespaceViews() {
        app()
        view("resources/views/vendor/billing/invoice.html", "<p></p>")
        val page = view("resources/views/p.html", "{% include \"billing::invoice\" %}{% include \"billing::nope\" %}")
        val found = problems(page, HighlightSeverity.ERROR)
        assertEquals(found.toString(), 1, found.size)
        assertTrue(found.single().contains("billing::nope"))
    }

    fun testDocumentationOfHelpers() {
        app()
        val file = view("resources/views/d.html", "{{ vite(\"a\") }}{{ d|for_humans }}{{ cg_badge(\"x\") }}{{ app_name }}")
        val vite = TeraMiniJinjaIde.documentation(file, file.text.indexOf("vite"))!!
        assertTrue(vite, vite.contains("Laravel for Rust template helper"))
        val humans = TeraMiniJinjaIde.documentation(file, file.text.indexOf("for_humans"))!!
        assertTrue(humans, humans.contains("3 minutes ago"))
        val badge = TeraMiniJinjaIde.documentation(file, file.text.indexOf("cg_badge"))!!
        assertTrue(badge, badge.contains("jinja.rs"))
        assertTrue(TeraMiniJinjaIde.quickInfo(file, file.text.indexOf("app_name"))!!.contains("app_name: string"))
    }

    fun testGoToARegisteredFunctionAndARoute() {
        app()
        val file = view("resources/views/g.html", "{{ cg_badge(\"x\") }} {{ route(\"posts::show\", post) }}")
        val env = TeraMiniJinjaIde.env(file)!!
        val fn = TeraMiniJinjaAnalysis.definitionsAt(file.text, file.text.indexOf("cg_badge") + 2, env).single()
        assertEquals("jinja.rs", fn.element!!.containingFile.name)
        val route = TeraMiniJinjaAnalysis.definitionsAt(file.text, file.text.indexOf("posts::show") + 2, env).single()
        assertEquals("posts.rs", route.file!!.name)
    }

    companion object {
        val JINJA_RS = """
            use laravel::view::ViewConfig;
            use laravel::view::minijinja::{Environment, Error, Value};

            pub fn register(views: &mut ViewConfig) {
                views.minijinja(add_functions);
            }

            /// Adds the component functions to a bare MiniJinja environment.
            pub fn add_functions(environment: &mut Environment<'static>) {
                environment.add_function("cg_badge", badge);
                environment.add_function("cg_button", button);
                environment.add_function("cg_icon", icon);
            }

            /// `cg_badge(label, color=, size=, icon=, rounded=, attrs={})`
            fn badge(label: Value, kwargs: Kwargs) -> Result<Value, Error> { todo!() }

            /// `cg_button(label, color=, size=, variant=, icon=, icon_position=, icon_only=, disabled=,
            /// type=, name=, value=, attrs={})`. `icon_only` is `true` or the accessible label.
            fn button(label: Value, kwargs: Kwargs) -> Result<Value, Error> { todo!() }

            fn icon(name: &str, kwargs: Kwargs) -> Result<Value, Error> { todo!() }
        """.trimIndent()

        val HANDLER_RS = """
            pub async fn show(Query(query): Query<ShowcaseQuery>) -> View {
                let selected = query.color.unwrap_or(Color::Primary);

                view("showcase", data! { selected => selected.as_str() })
                    .with_html("color_badges", color_badges(selected))
                    .with_html("color_picker", color_picker(selected))
            }
        """.trimIndent()

        val SITE_HTML = """
            <!DOCTYPE html>
            <html lang="zh-Hant">
                <head>
                    <title>{% block title %}{{ app_name }}{% endblock %}</title>
                    {{ vite("resources/css/site.css") }}
                </head>
                <body>
                    {% block content %}{% endblock %}
                </body>
            </html>
        """.trimIndent()

        val APP_HTML = """
            <!DOCTYPE html>
            <html lang="en">
                <head>
                    {{ vite_react_refresh() }}
                    {{ vite("resources/js/app.tsx", "resources/js/pages/" ~ page.component ~ ".tsx") }}
                    {{ inertia_head }}
                </head>
                <body class="antialiased">
                    {{ inertia }}
                </body>
            </html>
        """.trimIndent()

        val SHOWCASE_HTML = """
            {% extends "layouts.site" %}

            {% block title %}cg-component · Rust{% endblock %}

            {% block content %}
                <main>
                    <div class="flex">
                        {{ cg_badge("Component", color="primary") }}
                        {{ cg_badge("Draft", color="warning", icon="warning") }}
                        {{ cg_button("關閉", variant="ghost", color="neutral", size="sm", icon="x", icon_only=true) }}
                    </div>
                    <p>目前選擇：{{ cg_badge(selected, color=selected) }}</p>
                    <form method="GET" action="/components">{{ color_picker }}</form>
                    <div>{{ color_badges }}</div>
                </main>
            {% endblock %}
        """.trimIndent()

        val GUIDE_EXAMPLES = """
            {% extends "layouts.site" %}
            {% import "components" as ui %}
            {% from "components.button" import button %}

            {% block content %}
            <h1>Hello, {{ name|upper }}. You have {{ orders|length }} orders.</h1>
            <article>{{ post.body_html|safe }}</article>
            {{ tags|join(", ") }}
            {% if user is defined and user is not none %}Hello, {{ user.name }}{% else %}Hello, guest{% endif %}
            <title>{{ title|default(app_name) }}</title>
            <div x-data="{ points: {{ points|js }} }"></div>
            <script>const points = {{ points|js }};</script>
            {% raw %}<div>Hello, {{ name }}.</div>{% endraw %}
            {# This comment won't be in the page. #}
            {{ "Hello" }} {{ 'world' }} {{ 42 }} {{ 3.14 }} {{ true }} {{ none }}
            {% set colors = ["red", "green"] %}
            {% set sizes = {"small": 12, "large": 18} %}
            {{ user["first-name"] }} {{ orders[0].number }} {{ orders[-1].number }} {{ items[1:3]|join(", ") }}
            {{ "Order #" ~ order.id }} {{ 7 // 2 }} {{ 2 ** 3 }} {{ "Active" if user.active else "Inactive" }}
            {% if orders|length == 1 %}One.{% elif orders %}{{ orders|length }}{% else %}None.{% endif %}
            {% if loop_index is divisibleby(3) %}<hr>{% endif %}
            <ul>{% for user in users %}<li>{{ user.name }}</li>{% else %}<li>No users.</li>{% endfor %}</ul>
            {% for name, score in scores|items %}{{ name }}: {{ score }}{% endfor %}
            {% for user in users if user.active %}
                {% if loop.index > 10 %}{% break %}{% endif %}
                {% if loop.first %}{% continue %}{% endif %}
                <li class="{{ loop.cycle("odd", "even") }}">{{ user.name }}</li>
            {% endfor %}
            {% set total = orders|map(attribute="total")|sum %}
            {% set greeting %}Welcome back, {{ user.name }}!{% endset %}
            {% with heading = "Users", count = users|length %}<h2>{{ heading }} ({{ count }})</h2>{% endwith %}
            {% set totals = namespace(paid=0) %}
            {% for order in orders if order.paid %}{% set totals.paid = totals.paid + order.total %}{% endfor %}
            Paid: {{ totals.paid }}
            {% include "partials.nav" %}
            {% with heading = "Users" %}{% include "partials.header" %}{% endwith %}
            {% include "partials.promo" ignore missing %}
            {{ ui.button("Save", type="submit") }}
            {% call ui.card("Orders") %}<p>{{ orders|length }} this week</p>{% endcall %}
            {% call button(variant="ghost", attrs={"class": "mr-2", "type": "submit", "data-order": order.id, "disabled": not order.can_ship}) %}
                Ship order
            {% endcall %}
            {{ vite("resources/css/app.css") }}
            <script nonce="{{ csp_nonce() }}"></script>
            <a href="{{ url("/about") }}">About us</a>
            <a href="{{ route("posts::show", post) }}">{{ post.title }}</a>
            {{ route("posts::index", page=2) }}
            {{ vendor_asset("inspire", "inspire.css") }}
            <form method="POST" action="/profile">{{ csrf_field() }}<input type="hidden" name="_method" value="DELETE"></form>
            <meta name="csrf-token" content="{{ csrf_token() }}">
            <input name="email" value="{{ old("email", user.email) }}" class="{{ "invalid" if error("email") }}">
            {% if error("email") %}<p class="error">{{ error("email") }}</p>{% endif %}
            {{ error("email", form="login") }}
            {% if errors %}{% for message in errors.email %}{{ message }}{% endfor %}{% endif %}
            {% if session("status") %}<div class="alert">{{ session("status") }}</div>{% endif %}
            {{ name|title }} {{ users|selectattr("active")|map(attribute="email")|join(", ") }}
            {{ "%s of %s"|format(page_no, pages) }} {{ price|round(2) }}
            {{ created_at|date("%b %-d, %H:%M") }} {{ created_at|date(tz="America/Chicago") }}
            {{ post.created_at|for_humans }} {{ post.created_at|compact_for_humans }}
            {% for k, v in m|dictsort %}{{ k }}{{ v }}{% endfor %}
            {% for i in range(1, 6) %}{{ i }}{% endfor %}
            {{ dict(size="large", color="red") }}
            {% if feature("new-dashboard") %}new{% endif %}
            <pre>{{ debug() }}</pre>
            <ul>
                {%- for item in items %}
                <li>{{ item }}</li>
                {%- endfor %}
            </ul>
            {% endblock %}

            {% block sidebar %}
                {{ super() }}
                <p>Filter users by role.</p>
            {% endblock %}
        """.trimIndent()
    }
}
