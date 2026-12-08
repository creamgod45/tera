# Changelog

All notable changes to the Tera plugin. The first section is this branch (`codex/fix-tera-trimming-and-named-closers`,
pull request 1 into `dev`); commits are given by their short hash.

## 1.4.2

### New

- Laravel views: variables shared with every view are known. `laravel::view::share("menu", ..)` in a middleware (the way to
  share a value computed per request) and `views.share("support_email", ..)` in `with_views` get completion and hover in all
  views, are no longer offered as "Pass to the view", and Cmd/Ctrl+click on them opens the `share(..)` call.
- Laravel views: a shared variable has the type of the value passed to `share(..)` (RustRover / CLion). `menu` shared as
  `share("menu", items)` with `items: Vec<MenuItem>` shows `menu: Vec<MenuItem>` instead of `any`, and `item.` in
  `{% for item in menu %}` completes the fields of `MenuItem`.
- Laravel views: macros and the names a view binds itself have hover. A macro (its definition, a `from .. import` and a
  call) shows `macro menu_entry(item: MenuItem)` and where it is defined. Macro parameters get the type of what the calls
  pass, also from the views that import the macro file (`menu_component(menu)` in `dashboard.html` types `items`); a
  `for` variable is an element of what it loops over; `{% set %}` takes the type of its value. Their fields hover and
  complete (`item.children: Vec<MenuItem>`), and `name=` in a call is no longer taken for a variable.
- Laravel views: hovering `name` in `f(name=..)` shows that parameter of the function, filter or macro: its type, whether
  it is required, its default and whether it is passed by keyword. Functions registered with `add_function` get argument
  types from the Rust code (`url: &str` is `str`, `kwargs.get::<Option<bool>>("open")` is `bool`, a value handed to
  `html_seq` is `list<html>`).
- Laravel views: `namespace(..)`, list literals, `+`, `| list` and macro calls have types. `ns.links` set to
  `ns.links + [..]` in a loop is an `iterator<html>`, and its hover says why and to pass `| list` where a list is
  needed. Passing such an iterator for an argument that takes a list (`items=` of `cg_dropdown_menu`) is a warning
  with the fix "Add '| list'": MiniJinja refuses it when rendering ("參數必須是序列（list）").
- Laravel views: macros navigate both ways. Cmd/Ctrl+click on a call of a macro of the same view (`menu_entry(child)`)
  goes to its definition; on the name in `{% macro name(..) %}` it lists the calls, in this view and in the views that
  import it; and the definition has a gutter icon "N usages of macro name".
- Error reporting: an exception or IDE freeze caused by Tera can be sent with "Report to JetBrains" (the platform's own
  reporter, no API key or account needed).

### Fixed

- Laravel views: the arguments of a MiniJinja, Laravel or registered function were all listed as "positional argument",
  some twice (`color – positional argument – keyword argument`). They now read `required, positional` or
  `optional, default [], keyword`.
- Laravel views: Cmd/Ctrl+click on a variable of the view (`selected`, `color_picker`) opens the Rust code that passes it,
  `data! { selected => .. }` or `.with_html("color_picker", ..)`, also when it is added in a later statement. When several
  handlers pass the same name, the IDE lists them. Without the Rust plugin the file opens at the right line too.
- Laravel views: quick fixes (Alt+Enter), like Laravel Idea's.
  - A view that does not exist, in `{% extends %}`, `{% include %}`, `{% import %}` and `{% from %}` and in the Rust
    string of `view("pages.new", ..)` (marked as a warning there): **Create view** makes `resources/views/pages/new.html`,
    or the directory of its namespace (`billing::receipt`), and opens it.
  - A variable the view uses but no handler passes: **Pass 'x' to the view (data!)** puts `x` into the
    `view("..", data! { .. })` that renders it (`data! {}` and `()` too, one item per line when the call is laid out
    that way), and **Pass 'x' to the view as markup (with_html)** appends `.with_html("x", x)`. With several handlers a
    list asks which one. The value is a local variable of the same name, which the Rust compiler then asks for.

## 1.4.1

### Fixes

- RustRover and CLion reported "Cannot create extension (class=com.tera.tera.rust.TeraRustContextProvider)". The 1.4.0
  package was built without the Rust integration (`src/rust`), because that source set is only compiled when a local
  RustRover is found. 1.4.1 includes it, so variables from Rust code, template names in Rust strings and the gutter icons work again.
- "Read access is allowed from inside read-action only" in a Laravel view with `extends`, `include` or `import`: the views
  a template names are now read before the check runs on its background thread.
- JavaScript and CSS in a template: `{{ }}` where a value is expected (`window.locale = {{ locale | tojson }};`,
  `trans_export(..) | tojson`, `color: {{ color }}`) was reported as "Expression expected". A placeholder identifier now
  stands in for it while the embedded language is parsed and is removed again, so the page text is unchanged. This covers
  `<script>` of every `type` (`text/javascript`, `application/javascript`, `module`, `text/babel`, …), `<style>`, `style=""`
  and `onclick=""`. JSON in `<script type="application/ld+json">` is parsed after the markup is cut out, so its syntax
  errors are not shown where the JSON contains `{{ }}` or `{% %}`; a mistake in plain JSON is still reported.
- Laravel views: markup added to a view after it is created, such as `page = page.with_html("stateless_attrs", ..)` in a
  later statement or inside an `if let`, was not known to the view, so those variables were missing from completion and
  hover. The variable that holds the view (`let mut page = view(..)`) is now followed through the rest of the function.
- The settings page: two groups (Template Mode, Tera Templates), descriptions that wrap, and a Template roots box that no
  longer fills the page.
- Backslashes in a string of `data! { .. }` were scanned wrongly (no key was affected).
- Build: `-Prelease=true` makes the build fail when the Rust integration cannot be compiled, instead of packaging without
  it. It looks at the resolved task graph, so `signPlugin` and `publishPlugin`, which run `buildPlugin` first, are covered too.

## 1.4.0

### Name

- The plugin is now **Tera & MiniJinja Studio** (formerly Tera Template Studio). The plugin ID
  (`com.creamgod45.tera.studio`) is unchanged, so installed copies update in place.

### Template modes: Laravel for Rust

- Templates now have a mode: **Tera** (and Zola) or **Laravel Rust (MiniJinja)**. The two are kept separate: a Laravel
  view gets none of Tera's built-ins, checks, components, migration hints or quick fixes, and Tera templates get nothing
  of MiniJinja. Detected per file; *Settings → Tera → Template mode* can force either one.
- An `.html` file under `resources/` of a crate that depends on `laravel-rust` opens as a template in Laravel mode, with
  no manual file type mapping.
- Laravel's template helpers, with completion, hover and argument lists: `vite`, `vite_react_refresh`, `csp_nonce`,
  `head`, `url`, `route`, `attributes` (and `.merge`, `.only`, `.except`, `.has`, `.get`), `vendor_asset`, `csrf_token`,
  `csrf_field`, `session`, `error`, `old`, `feature`; the filters `date`, `for_humans`, `compact_for_humans`, `js`; the
  globals `app_name`, `app_url`, `errors` and Inertia's `page`, `inertia`, `inertia_head`. Checked against laravel-rust 0.1.4.
- MiniJinja's own functions, filters, tests and tags (`call`, `with`, `from … import`, `autoescape`, `do`, `{% set %}`
  blocks, `loop.cycle`, `caller()`, `super()`), checked against minijinja 2.24.
- Functions, filters and tests the application registers with `add_function`/`add_filter`/`add_test` are known, with
  arguments read from their doc comment (`cg_badge(label, color=, …)`) or Rust signature, and go to definition.
- View names the Laravel way: `{% extends "layouts.app" %}`, `billing::invoice`, `users/index.html`; completion, go to
  file, and "view not found" errors. `view("users.index", ..)` in Rust opens the view and completes view names.
- Data a handler passes (`data! { selected => .. }`, `.with_html("x", ..)`) is completed in that view.
- Checks for Laravel views: unbalanced or misplaced tags, unknown tags, `break`/`continue` outside a loop, unknown filters,
  tests and functions, macros missing from an imported view. `{% raw %}` content is left alone.
- Route names in `route("posts::show")` are completed from `src/http/handlers` and open the handler; `vite("..")` completes
  asset paths.

## 1.3.1

### Zola

- Components defined in templates the IDE maps to Tera (a Zola site's `.html` files) are found from every other template,
  so `<post_card/>` is no longer "Unknown component".
- In a Zola site (`zola.toml`, or `config.toml` next to `content/` and `templates/`), Zola's own functions and filters are
  known: `get_url`, `get_section`, `get_page`, `get_taxonomy*`, `get_hash`, `get_image_metadata`, `resize_image`,
  `load_data`, `trans`, `markdown`, `regex_replace`, `num_format`, `base64_*`, with completion and hover.
- `date`, `striptags`, `slugify`, `urlencode`, `json_encode`, `now` and the others Plain Tera 2 moved to tera-contrib are not
  reported as removed in a Zola site, which still provides them (checked against Zola 0.23.6).
- The variables Zola gives a template, with completion, hover and "not defined" and misspelled-field warnings:
  `page` in `page.html`, `section` (and `paginator`) in `section.html` and `index.html`, `taxonomy`, `terms` and `term` in
  `<taxonomy>/list.html` and `single.html`, `config`, `lang`, `current_path`, `current_url` and `zola_version` everywhere.
  A template named by `template =` or `page_template =` in a Markdown front matter is treated the same way. `extra` and
  `config.extra` stay open. Fields are the ones Zola 0.23.6 passes (`{{ __tera_context }}`).

## 1.3.0

### Documentation

- Hovering a Tera 2 comprehension explains it: the brackets and `for`/`in` show the form, what it loops over and its
  result; a variable it binds shows its type and that it only exists inside the brackets.

### Correctness

- Variables bound by a Tera 2 comprehension (`[d.amount for d in xs]`) are no longer reported as undefined
  (`4b24e01`).
- No false errors for whitespace-trimming delimiters (`{%-`, `-%}`, `{{-`, `-}}`) or named end tags
  (`{% endmacro name %}`, `{% endblock name %}`) (`cbd7787`).
- HTML, CSS and JavaScript inside a template are parsed and highlighted by the native template data language support
  (`cbd7787`).
- Syntax errors for what the engines really reject, checked against Tera 1.20.1 and 2.4.0, including an unfinished filter
  chain such as `{{ x | }}` (`0831f6d`).
- Directories whose name ends in `.tera` or `.rs` are no longer read as files (`bd32133`).
- Documentation popups no longer fail on elements without a text range (`83a33e2`).
- Completion descriptions are separated from names by a gap (`1661e78`).

### Tera versions

- Tera 1.x or 2.x is detected per template (Cargo.toml, Settings); built-ins, deprecation markers, quick fixes and
  completion follow the version (`42c14c3`).
- *Migrate to Tera 2* for a file or the whole project (`42c14c3`).
- Tera 2 components: completion, checks, hover, navigation, typed parameters and the `{% <name> %}` body form
  (`42c14c3`).
- Type checks for Tera 2: unknown parameter types, defaults of another type, attribute values of the wrong type, filters
  and tests applied to a value of a kind they reject, with convert quick fixes (`576eb2e`).

### Macros and built-ins

- Macro and `import "..." as alias` analysis and completion: macro names, arguments, namespaces, keywords and template
  names (`cedfb70`).
- Go to definition (with a chooser for several sources) and hover documentation for macros, parameters and import
  aliases, including comment descriptions and `@param` types (`362c314`).
- Signatures, argument completion and hover documentation for Tera's built-in functions, filters and tests (`0ba19a8`).
- Functions, filters and tests registered from Rust (`register_function`, `register_filter`, `register_tester`) are known
  to completion, hover and navigation (`cd49b97`); what a custom filter returns is inferred from its Rust code, or from a
  `@returns` doc line (`2364fee`).

### Rust-aware template context

- Variables come from the Rust code that renders the template: struct fields, `context!` keys, loop and `set` variables
  (`da76b56`); structs generated by `macro_rules!` are read through macro expansion (`6460e5b`).
- Render sites are found by meaning, not by function name: a call that passes a template path string and a serializable
  value (`Serialize`, `Context`, `Value`) (`3571da1`). This covers any render function, generic page shells with
  `#[serde(flatten)]`, `let` locals, wrappers, and Rocket's form `Context` (errors, values, data fields).
- Layouts and partials inherit the variables of the pages that use them; component usages are followed through layouts
  and wrappers (`6a3f945`).
- Template roots come, in this order, from the *Template roots* setting, `Rocket.toml` (`template_dir`), `Tera::new`
  globs, `relative!`, `set_current_dir`, then `templates` (`1521e38`, `fbe0a64`).
- Variables for data that has no Rust type can be described in a JSON Schema file (`tera-context.json`, or a mapping in
  Settings); Rust wins on a conflict (`0831f6d`).

### Navigation

- Open a template from the Rust string that names it, honouring the template root and the working directory
  (`1521e38`).
- Complete template paths inside Rust strings; a `const` path counts as a render site (`1f26a91`).
- Blocks along the `extends` chain: go to the parent block, gutter icons for "overrides" and "overridden in N
  templates", `{{ super() }}` jumps to the parent (`5e4d836`).
- Gutter icon on a component definition lists its usages; on a call it lists the definitions. One icon per line when a
  line calls several components (`6a3f945`, `bf3d671`).
- Lists of usages and definitions show the line of the template and `file:line` beside it, in the gutter popups and in the
  Cmd+click chooser of current platform versions (`84c42b7`, `8764712`, `c07d543`, `0112101`).

### Refactoring

- Find Usages and Rename for blocks, macros, variables and components; dotted component names and closing tags are
  renamed together (`1b84fa7`).
- Renaming or moving a template file updates `extends`/`include`/`import` strings and the Rust strings that name it
  (`1b84fa7`).

### Editing

- Cmd+/ comments with `{# #}`, brace matching for `{{ }}`, `{% %}`, `{# #}`, auto-closing of delimiters (and backspace on
  an empty pair), folding of `block`, `for`, `if`, `macro`, `component`, `filter`, `raw`, `set` (`3111bed`).
- Live templates per Tera version (`macro`/`import` for Tera 1; `component`, `ternary`, `setblock`, `break`,
  `continue` for Tera 2). Statements are offered in template text only, never inside an open `{{ }}` or `{% %}`; the list
  comprehension is offered inside an expression only (`3111bed`, `2199c9f`).
- Reformat Code re-indents templates by tag nesting and changes nothing else (`6c33303`).

### Lists and maps

- `{{ list }}` and `{{ map }}` printed as they are get a warning that says what the engine prints (Tera 1 `[a, b]`,
  `[object]`; Tera 2 JSON), with quick fixes: loop, loop with `else`, `join` (`e79a7da`, `0831f6d`).
- The fixes also work after filters that keep or produce a list (`sort`, `values`, `keys`, `group_by`, ...) and after
  filters registered in Rust (`dd2de08`, `2364fee`). A switch in Settings turns the warning off.

### Errors

- Template errors in the Run window are links to the file, line and column, for Tera 1 and Tera 2 formats and Rocket's
  `template 'x': error:` line (`35d899b`, `c3af12f`).

### Examples and tests

- `examples/forms-tera2`: a runnable Rocket + Tera 2 app (`41306ad`).
- `examples/review-poc`: expense request, review and statistics app with a nested layout, a component library and
  Tailwind, with its own `cargo test`; `main.rs` is split into `controller/` modules (`ee2caad`, `0a1b658`).
- Plugin tests in three modes: `./gradlew test`, `-PwebTests=true`, `-PrustRoverHome=...`, plus `buildPlugin` and
  `verifyPlugin`. Error samples and print behaviour are real output of Tera 1.20.1 and 2.4.0.
- `MANUAL-CHECK.md` lists what only a person in the IDE can judge.

### Known gaps

- A block-level hover, Alt+F7 for dotted component names,
  bold highlighting of the matched name in usage lists, template paths produced by `macro_rules!`.
