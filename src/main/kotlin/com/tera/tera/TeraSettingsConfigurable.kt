package com.tera.tera

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent

/** Settings → Languages & Frameworks → Tera. */
class TeraSettingsConfigurable(private val project: Project) : Configurable {
    private val choices = listOf("auto" to "Detect from Cargo.toml (default: Tera 2.x)", "1" to "Tera 1.x", "2" to "Tera 2.x")
    private val combo = JComboBox(choices.map { it.second }.toTypedArray())
    private val modes = listOf(
        "auto" to "Detect: Laravel for Rust views are MiniJinja, other templates Tera",
        TeraMode.TERA.id to "Tera for every template",
        TeraMode.LARAVEL.id to "Laravel for Rust (MiniJinja) for every template",
    )
    private val modeCombo = JComboBox(modes.map { it.second }.toTypedArray())
    private val hints = JCheckBox("In Tera 1.x projects, mark constructs that Tera 2 removed or renamed")
    private val prints = JCheckBox("Mark a list or map that {{ }} prints as it is, with a quick fix to loop over it")
    private val roots = JBTextArea(4, 40)

    override fun getDisplayName() = "Tera"

    override fun createComponent(): JComponent = panel {
        group("Template Mode") {
            row("Template mode:") { cell(modeCombo) }
            row {
                comment(
                    "A Laravel for Rust view (an <code>.html</code> file under <code>resources/</code> of a crate that depends on " +
                        "<code>laravel-rust</code>) is rendered by MiniJinja: it gets Laravel's helpers (<code>vite</code>, " +
                        "<code>route</code>, <code>csrf_field</code>, <code>old</code>, …), MiniJinja's filters and tags, and none of " +
                        "Tera's checks. Tera templates are not affected by it.",
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                )
            }
        }
        group("Tera Templates") {
            row("Tera version:") { cell(combo) }
            row {
                comment(
                    "Selects the built-in filters, tests, functions and tags the editor knows about, and which constructs are " +
                        "reported. Detection reads the nearest <code>Cargo.toml</code> (a <code>tera</code> dependency, or " +
                        "<code>rocket_dyn_templates</code>, which uses Tera 1.x), then <code>Cargo.lock</code>.",
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                )
            }
            row { cell(hints) }
            row { cell(prints) }
            row("Template roots:") {}
            row {
                cell(JBScrollPane(roots)).align(AlignX.FILL)
            }
            row {
                comment(
                    "One directory per line, relative to the project (or absolute). Template names in <code>extends</code>, " +
                        "<code>include</code>, <code>import</code> and Rust's <code>render(\"..\")</code> are read against these " +
                        "first, then against what is detected from <code>Rocket.toml</code>, <code>Tera::new(..)</code> and " +
                        "<code>set_current_dir</code>, then <code>templates</code>. Laravel for Rust views always use " +
                        "<code>resources/views</code>. Leave it empty to rely on detection.",
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                )
            }
        }
    }.also { reset() }

    private val state get() = TeraSettings.getInstance(project).state

    override fun isModified() =
        modes[modeCombo.selectedIndex].first != state.mode || choices[combo.selectedIndex].first != state.version || hints.isSelected != state.migrationHints || prints.isSelected != state.printWarnings ||
            roots.text.trim() != state.templateRoots.trim()

    override fun apply() {
        state.version = choices[combo.selectedIndex].first
        state.mode = modes[modeCombo.selectedIndex].first
        state.migrationHints = hints.isSelected
        state.printWarnings = prints.isSelected
        state.templateRoots = roots.text.trim()
    }

    override fun reset() {
        combo.selectedIndex = choices.indexOfFirst { it.first == state.version }.coerceAtLeast(0)
        modeCombo.selectedIndex = modes.indexOfFirst { it.first == state.mode }.coerceAtLeast(0)
        hints.isSelected = state.migrationHints
        prints.isSelected = state.printWarnings
        roots.text = state.templateRoots
    }
}
