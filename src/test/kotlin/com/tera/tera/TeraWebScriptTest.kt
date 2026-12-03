package com.tera.tera

import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** `{{ }}` and `{% %}` standing where JavaScript or CSS expects a value. Run with -PwebTests=true (needs the JavaScript plugin). */
class TeraWebScriptTest : BasePlatformTestCase() {

    private fun errors(name: String, text: String): List<String> {
        if (System.getProperty("tera.webTests") != "true") return emptyList()
        val file = myFixture.configureByText(name, text)
        return myFixture.doHighlighting().filter { it.severity >= HighlightSeverity.ERROR }
            .map { "${it.description} @ ${file.text.substring(it.startOffset, it.endOffset).take(30)}" }
    }

    fun testPlaceholdersAsJavaScriptExpressions() {
        val found = errors("page.html.tera", """
            <script>
                window.locale = {{ locale | tojson }};
                window.trans = {{ trans_export(groups) }};
                const items = [{{ a }}, {{ b }}];
                if ({{ flag }}) { run({{ arg }}); }
                const o = { key: {{ v }}, other: 1 };
            </script>
        """.trimIndent())
        assertEquals(found.toString(), emptyList<String>(), found)
    }

    fun testPlaceholdersAsCssValues() {
        val found = errors("page.html.tera", "<style>.a { color: {{ color }}; margin: {{ m }}px {{ n }}px; }</style>")
        assertEquals(found.toString(), emptyList<String>(), found)
    }

    fun testStatementTagsBetweenJavaScriptStatements() {
        val found = errors("page.html.tera", """
            <script>
                {% if debug %}console.log(1);{% endif %}
                {% for x in xs %}run({{ x }});{% endfor %}
            </script>
        """.trimIndent())
        assertEquals(found.toString(), emptyList<String>(), found)
    }

    private fun scriptErrors(laravel: Boolean, text: String): List<String> {
        if (System.getProperty("tera.webTests") != "true") return emptyList()
        if (laravel && myFixture.findFileInTempDir("Cargo.toml") == null) {
            myFixture.addFileToProject("Cargo.toml", "[package]\nname = \"x\"\n\n[dependencies]\nlaravel-rust = \"0.1\"\n")
        }
        val file = myFixture.addFileToProject(if (laravel) "resources/views/s${n++}.html" else "s${n++}.html.tera", text)
        myFixture.configureFromExistingVirtualFile(file.virtualFile)
        return myFixture.doHighlighting().filter { it.severity >= HighlightSeverity.ERROR }
            .map { "${it.description} @ ${file.text.substring(it.startOffset, it.endOffset).take(30)}" }
    }

    private var n = 0

    /** Every kind of script and style block, in a Tera template and in a Laravel view. */
    fun testScriptTypesAndStylesWithPlaceholders() {
        val blocks = listOf(
            "<script>window.a = {{ a | tojson }}; const b = [{{ x }}, {{ y }}];</script>",
            "<script type=\"text/javascript\">var a = {{ a }};</script>",
            "<script type=\"application/javascript\">var a = {{ a }};</script>",
            "<script type=\"module\">const a = {{ a | tojson }};</script>",
            "<SCRIPT TYPE=text/javascript>var a = {{ a }};</SCRIPT>",
            "<script type=\"text/babel\">const a = {{ a | tojson }};</script>",
            "<script src=\"{{ url }}\" defer nonce=\"{{ csp_nonce() }}\"></script>",
            "<script type=\"text/template\"><div>{{ a }}</div></script>",
            "<script type=\"application/json\">{{ data | tojson }}</script>",
            "<script type=\"application/json\">{\"a\": {{ a | tojson }}, \"b\": {{ b }} }</script>",
            "<script type=\"application/ld+json\">{\"name\": {{ name | tojson }}, \"n\": {{ n }} }</script>",
            "<script type=\"application/ld+json\">{% if x %}{\"a\": 1}{% endif %}</script>",
            "<style>.{{ cls }} { color: {{ c }}; margin: {{ m }}px; {{ prop }}: 1px; }</style>",
            "<div style=\"color: {{ c }}; width: {{ w }}px\"></div>",
            "<button onclick=\"go({{ id }}, '{{ name }}')\">x</button>",
        )
        for (laravel in listOf(false, true)) for (block in blocks) {
            val found = scriptErrors(laravel, block)
            assertEquals("${if (laravel) "Laravel view" else "Tera template"}: $block\n$found", emptyList<String>(), found)
        }
    }

    /** Only errors in markup are hidden; a mistake in the JSON itself is still reported. */
    fun testRealJsonErrorsAreStillReported() {
        if (System.getProperty("tera.webTests") != "true") return
        val found = scriptErrors(false, "<script type=\"application/ld+json\">{\"a\": , \"b\": 1 }</script>")
        assertTrue(found.toString(), found.isNotEmpty())
    }
}
