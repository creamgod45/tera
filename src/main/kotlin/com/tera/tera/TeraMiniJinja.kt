package com.tera.tera

/**
 * What a Laravel for Rust view can call: MiniJinja's own functions, filters and tests (minijinja 2.x with the
 * `builtins`, `json`, `urlencode` and `loop_controls` features Laravel turns on) and the helpers Laravel adds to every
 * template (`laravel-rust-http` 0.1, `src/view/jinja.rs`). Kept apart from [TeraBuiltins]: a Laravel view never sees
 * Tera's catalog and a Tera template never sees this one.
 */
object TeraMiniJinja {
    const val LARAVEL = "Laravel Rust"
    const val MINIJINJA = "MiniJinja"

    private fun req(name: String, doc: String) = BuiltinParam(name, true, null, doc)
    private fun opt(name: String, default: String?, doc: String) = BuiltinParam(name, false, default, doc)

    private fun laravel(name: String, description: String, vararg params: BuiltinParam, example: String? = null, details: String? = null) =
        BuiltinDef(name, description, params.toList(), example, positional = true, source = LARAVEL, details = details)

    private fun mj(name: String, description: String, vararg params: BuiltinParam, example: String? = null, input: List<String> = emptyList()) =
        BuiltinDef(name, description, params.toList(), example, positional = true, source = MINIJINJA, input = input)

    // ── functions ────────────────────────────────────────────────────────────

    val FUNCTIONS: List<BuiltinDef> = listOf(
        laravel("vite", "script and stylesheet tags for Vite entry points (dev server while `npm run dev` runs, else the build)",
            req("entries…", "entry points, each listed in `input` of `vite.config.ts`"),
            example = """{{ vite("resources/css/app.css") }}"""),
        laravel("vite_react_refresh", "the React Refresh preamble; call it before `vite(..)` for React entry points",
            example = """{{ vite_react_refresh() }}"""),
        laravel("csp_nonce", "the Content Security Policy nonce of this request (empty without `view::use_csp_nonce`)",
            example = """<script nonce="{{ csp_nonce() }}">"""),
        laravel("head", "the page's title, description, canonical link and other head metadata (`head::merge` in handlers)",
            example = """<head>{{ head() }}</head>""",
            details = "Renders the head metadata handlers set with `head::merge`. Not allowed in an Inertia root view, where `{{ inertia_head }}` renders the head."),
        laravel("url", "an absolute URL for a path of the application", req("path", "path such as `/about`"),
            example = """<a href="{{ url("/about") }}">"""),
        laravel("route", "the URL of a route, named by its handler's path (`posts::show`); more arguments fill `{placeholders}`",
            req("name", "the handler path as `route:list` prints it; trailing segments are enough"),
            opt("params…", null, "positional values (a map or model gives its `id` or the named column); keywords fill placeholders by name or the query string"),
            example = """{{ route("posts::show", post, page=2) }}"""),
        laravel("attributes", "HTML attributes from a map, with `.merge(..)`, `.only(..)`, `.except(..)`, `.has(..)` and `.get(..)`",
            req("attrs", "map of attributes; `true` renders a bare attribute, `false`/`none` omits it; `class` takes lists and conditional maps"),
            example = """<button {{ attributes(attrs).merge(type="button", class="btn") }}>"""),
        laravel("vendor_asset", "the URL of an asset a package publishes", req("namespace", "the package"), req("path", "file inside its assets"),
            example = """{{ vendor_asset("inspire", "inspire.css") }}"""),
        laravel("csrf_token", "the session's CSRF token, for JavaScript clients (`X-CSRF-TOKEN`); `web` routes only",
            example = """<meta name="csrf-token" content="{{ csrf_token() }}">"""),
        laravel("csrf_field", "the hidden `_token` input a form posting to a `web` route needs",
            example = """<form method="POST">{{ csrf_field() }}"""),
        laravel("session", "a value of the session (such as a flashed `status`), or `none`; `web` routes only",
            req("key", "session key"), example = """{% if session("status") %}{{ session("status") }}{% endif %}"""),
        laravel("error", "the first validation error of a field, or nothing; dot notation for nested fields",
            req("field", "field name, e.g. `email` or `address.city`"), opt("form", null, "keyword: the form's name on a page with several forms"),
            example = """{% if error("email") %}<p>{{ error("email") }}</p>{% endif %}"""),
        laravel("old", "what the user typed into a field before a failed validation, else the fallback; never passwords",
            req("field", "field name, dot notation for nested fields"), opt("default", "none", "value when there is no old input"),
            example = """<input name="email" value="{{ old("email", user.email) }}">"""),
        laravel("feature", "whether a feature flag is active for this request (feature flags shared with pages)",
            req("name", "the feature's name"), example = """{% if feature("new-dashboard") %}"""),

        mj("range", "a sequence of numbers: `range(stop)` or `range(start, stop, step)`",
            req("start_or_stop", "the end (exclusive) alone, or the start"), opt("stop", null, "the end, exclusive"), opt("step", "1", "the step"),
            example = """{% for i in range(1, 6) %}"""),
        mj("dict", "a map from keyword arguments", opt("key=value…", null, "the entries"),
            example = """{% set sizes = dict(small=12, large=18) %}"""),
        mj("namespace", "a mutable object whose attributes can be updated inside loops", opt("key=value…", null, "initial attributes"),
            example = """{% set totals = namespace(paid=0) %}"""),
        mj("debug", "every variable in scope, for debugging", example = """<pre>{{ debug() }}</pre>"""),
    )

    // ── filters ──────────────────────────────────────────────────────────────

    private val S = listOf("string")
    private val SEQ = listOf("array", "string", "map")

    val FILTERS: List<BuiltinDef> = listOf(
        laravel("date", "format a date (UTC by default) with strftime syntax; ISO dates and timestamps from models",
            opt("format", "\"%B %-d, %Y\"", "strftime format"), opt("tz", null, "keyword: a time zone such as `America/Chicago`"),
            example = """{{ post.created_at|date("%b %-d, %H:%M") }}"""),
        laravel("for_humans", "a relative time such as `3 minutes ago`, from `laravel::now()`", example = """{{ post.created_at|for_humans }}"""),
        laravel("compact_for_humans", "a relative time with an abbreviated unit, such as `3m ago`", example = """{{ post.created_at|compact_for_humans }}"""),
        laravel("js", "encode a value for a `<script>` or a quoted attribute (safe, unlike `tojson` in double quotes)",
            example = """<div x-data="{ points: {{ points|js }} }">"""),
        laravel("escape", "escape a value for HTML now", example = """{{ text|escape }}"""),
        laravel("e", "escape a value for HTML now (alias of `escape`)", example = """{{ text|e }}"""),

        mj("safe", "mark a value as trusted HTML so it is not escaped", example = """{{ post.body_html|safe }}"""),
        mj("upper", "convert to uppercase", input = S), mj("lower", "convert to lowercase", input = S),
        mj("title", "capitalize each word", input = S), mj("capitalize", "capitalize the first word", input = S),
        mj("trim", "strip whitespace (or the given characters) from both ends", opt("chars", null, "characters to strip"), input = S),
        mj("replace", "replace occurrences of text", req("from", "text to find"), req("to", "replacement"), example = """{{ s|replace("-", " ") }}""", input = S),
        mj("split", "split into a list by a separator (whitespace by default)", opt("sep", null, "separator"), opt("maxsplits", null, "most splits"), input = S),
        mj("lines", "split into a list of lines", input = S),
        mj("format", "fill `%s` placeholders", opt("args…", null, "values"), example = """{{ "%s of %s"|format(page, pages) }}""", input = S),
        mj("urlencode", "percent-encode for a URL query string"),
        mj("indent", "indent every line", req("width", "spaces or a string"), opt("first", "false", "indent the first line too"), opt("blank", "false", "indent blank lines too"), input = S),
        mj("length", "number of items (also strings and maps)", input = SEQ), mj("count", "number of items (alias of `length`)", input = SEQ),
        mj("join", "join items into a string", opt("sep", "\"\"", "separator"), opt("attribute", null, "keyword: join this field of each item"), example = """{{ tags|join(", ") }}"""),
        mj("first", "the first item"), mj("last", "the last item"),
        mj("min", "the smallest item"), mj("max", "the largest item"),
        mj("sum", "the total of the items"),
        mj("sort", "sort the items", opt("reverse", "false", "keyword: descending"), opt("case_sensitive", "false", "keyword"), opt("attribute", null, "keyword: sort by this field"),
            example = """{{ users|sort(attribute="name") }}"""),
        mj("reverse", "reverse a list or string"),
        mj("unique", "remove duplicates", opt("case_sensitive", "false", "keyword"), opt("attribute", null, "keyword: compare this field")),
        mj("map", "a field of each item (`attribute=`), or each item through a filter", opt("filter", null, "filter name"), opt("attribute", null, "keyword: field to extract"), opt("default", null, "keyword: for a missing field"),
            example = """{{ users|map(attribute="email")|join(", ") }}"""),
        mj("select", "keep items passing a test", opt("test", null, "test name"), opt("args…", null, "arguments of the test"), example = """{{ numbers|select("odd") }}"""),
        mj("reject", "drop items passing a test", opt("test", null, "test name"), opt("args…", null, "arguments of the test")),
        mj("selectattr", "keep items whose field is truthy or passes a test", req("attribute", "field"), opt("test", null, "test name"), opt("args…", null, "arguments of the test"),
            example = """{{ users|selectattr("role", "eq", "admin") }}"""),
        mj("rejectattr", "drop items whose field is truthy or passes a test", req("attribute", "field"), opt("test", null, "test name"), opt("args…", null, "arguments of the test")),
        mj("groupby", "group items by a field into objects with `grouper` and `list`", opt("attribute", null, "field"), opt("default", null, "keyword"), opt("case_sensitive", "false", "keyword")),
        mj("batch", "split a list into rows of a fixed size", req("count", "items per row"), opt("fill_with", null, "fill the last row")),
        mj("slice", "split a list into a number of columns", req("count", "number of columns"), opt("fill_with", null, "fill the last column")),
        mj("chain", "join several lists or maps into one", opt("others…", null, "the other values")),
        mj("zip", "pair up the items of several lists", opt("others…", null, "the other lists")),
        mj("items", "key-value pairs of a map, for a loop", example = """{% for k, v in scores|items %}"""),
        mj("dictsort", "key-value pairs sorted by key", opt("by", "\"key\"", "keyword: `key` or `value`"), opt("reverse", "false", "keyword"), opt("case_sensitive", "false", "keyword")),
        mj("attr", "a field of a value by name", req("name", "field name")),
        mj("default", "a fallback for an undefined value", opt("value", "\"\"", "the fallback"), opt("boolean", "false", "also replace falsy values"), example = """{{ title|default(app_name) }}"""),
        mj("d", "a fallback for an undefined value (alias of `default`)", opt("value", "\"\"", "the fallback"), opt("boolean", "false", "also replace falsy values")),
        mj("round", "round to a number of decimal places", opt("precision", "0", "decimal places"), example = """{{ price|round(2) }}"""),
        mj("abs", "the absolute value"), mj("int", "convert to an integer"), mj("float", "convert to a float"),
        mj("bool", "convert to a boolean"), mj("string", "convert to a string"), mj("list", "convert to a list"),
        mj("tojson", "serialize as JSON (wrap in single quotes inside an attribute, or use `js`)", opt("indent", null, "indentation")),
        mj("pprint", "pretty-print a value for debugging"),
    )

    // ── tests ────────────────────────────────────────────────────────────────

    val TESTS: List<BuiltinDef> = listOf(
        mj("defined", "the value was passed to the view (`none` counts as defined)"),
        mj("undefined", "the value was not passed to the view"),
        mj("none", "the value is `none`"),
        mj("true", "the value is `true`"), mj("false", "the value is `false`"), mj("boolean", "the value is a boolean"),
        mj("odd", "the number is odd"), mj("even", "the number is even"),
        mj("divisibleby", "the number is a multiple of another", req("num", "the divisor"), example = """{% if loop.index is divisibleby(3) %}"""),
        mj("number", "the value is a number"), mj("integer", "the value is an integer"), mj("int", "the value is an integer"), mj("float", "the value is a float"),
        mj("string", "the value is a string"), mj("sequence", "the value is a list"), mj("mapping", "the value is a map"), mj("iterable", "the value can be looped over"),
        mj("startingwith", "the string starts with a text", req("prefix", "text")), mj("endingwith", "the string ends with a text", req("suffix", "text")),
        mj("in", "the value is in a list (like the `in` operator)", req("seq", "list, string or map")),
        mj("lower", "the string is lowercase"), mj("upper", "the string is uppercase"),
        mj("sameas", "the value is the same object", req("other", "value")),
        mj("eq", "equal to (`==`)", req("other", "value")), mj("equalto", "equal to", req("other", "value")),
        mj("ne", "not equal to (`!=`)", req("other", "value")),
        mj("lt", "less than", req("other", "value")), mj("lessthan", "less than", req("other", "value")),
        mj("le", "less than or equal", req("other", "value")),
        mj("gt", "greater than", req("other", "value")), mj("greaterthan", "greater than", req("other", "value")),
        mj("ge", "greater than or equal", req("other", "value")),
        mj("safe", "the value is marked as trusted HTML"), mj("escaped", "the value is marked as trusted HTML"),
        mj("filter", "a filter of this name exists"), mj("test", "a test of this name exists"),
    )

    fun catalog(kind: String): List<BuiltinDef> = when (kind) {
        "function" -> FUNCTIONS
        "filter" -> FILTERS
        else -> TESTS
    }

    /** MiniJinja's own catalog with what the application registers ([custom]) taking precedence. */
    fun defs(kind: String, custom: List<TeraCustomBuiltin>): List<BuiltinDef> {
        val own = custom.filter { it.kind == kind }.map { it.def }
        val names = own.map { it.name }.toSet()
        return catalog(kind).filter { it.name !in names } + own
    }

    fun byName(kind: String, custom: List<TeraCustomBuiltin>): Map<String, BuiltinDef> = defs(kind, custom).associateBy { it.name }

    // ── variables every view has ─────────────────────────────────────────────

    private fun f(name: String, type: TeraType, doc: String, rust: String? = null) = TeraField(name, type, rust, doc)
    private val str = TeraType.Scalar("string")
    private val bool = TeraType.Scalar("bool")

    val PAGE_TYPE = TeraType.Struct("Page", listOf(
        f("component", str, "the page component, e.g. `users/index`"), f("props", TeraType.MapOf(TeraType.Unknown), "the props"),
        f("url", str, "the URL"), f("version", str, "the asset version"),
    ))

    val GLOBALS: List<TeraField> = listOf(
        f("app_name", str, "`APP_NAME` (a handler's own `app_name` wins)"),
        f("app_url", str, "`APP_URL` (a handler's own `app_url` wins)"),
        f("errors", TeraType.MapOf(TeraType.ArrayOf(str)), "validation messages per field: `{% for message in errors.email %}`"),
        f("mail_logo", TeraType.Unknown, "the logo of mail views (`mail.logo`)"),
        f("mail_text", bool, "true while the text version of a mail view renders"),
        f("page", PAGE_TYPE, "Inertia root view only: the page object"),
        f("inertia", TeraType.Scalar("html"), "Inertia root view only: the page's root element"),
        f("inertia_head", TeraType.Scalar("html"), "Inertia root view only: the head tags of the page"),
    )

    val LOOP_FIELDS: List<TeraField> = listOf(
        f("index", TeraType.Scalar("number"), "the current iteration, from 1"), f("index0", TeraType.Scalar("number"), "the current index, from 0"),
        f("revindex", TeraType.Scalar("number"), "iterations left, down to 1"), f("revindex0", TeraType.Scalar("number"), "iterations left, down to 0"),
        f("first", bool, "the first iteration"), f("last", bool, "the last iteration"),
        f("length", TeraType.Scalar("number"), "number of items"), f("depth", TeraType.Scalar("number"), "recursion depth, from 1"),
        f("depth0", TeraType.Scalar("number"), "recursion depth, from 0"),
        f("previtem", TeraType.Unknown, "the previous item (undefined on the first)"), f("nextitem", TeraType.Unknown, "the next item (undefined on the last)"),
        f("cycle", TeraType.Unknown, "`loop.cycle(\"odd\", \"even\")`: cycles through its arguments"),
        f("changed", TeraType.Unknown, "`loop.changed(value)`: whether the value changed since the last iteration"),
    )

    /** Methods of what `attributes(..)` returns. */
    val ATTRIBUTE_METHODS: List<BuiltinDef> = listOf(
        laravel("merge", "set default attributes: `class` and `style` merge with the caller's, others give way to the caller's",
            opt("defaults", null, "a map first, for names that are not identifiers (`{\"aria-label\": label}`)"), opt("name=value…", null, "the defaults"),
            example = """attributes(attrs).merge(type="button", class=["btn", {"active": on}])"""),
        laravel("only", "keep only the named attributes", req("names…", "attribute names")),
        laravel("except", "drop the named attributes", req("names…", "attribute names")),
        laravel("has", "whether the attribute is present", req("name", "attribute name")),
        laravel("get", "the attribute's value, or `none`", req("name", "attribute name")),
    )

    // ── tags ─────────────────────────────────────────────────────────────────

    /** Block tags and what closes them. */
    val BLOCKS: Map<String, String> = linkedMapOf(
        "for" to "endfor", "if" to "endif", "block" to "endblock", "macro" to "endmacro", "call" to "endcall",
        "filter" to "endfilter", "with" to "endwith", "autoescape" to "endautoescape", "raw" to "endraw", "set" to "endset",
    )
    val CLOSERS: Map<String, String> = BLOCKS.entries.associate { (k, v) -> v to k }
    val INLINE_TAGS = setOf("extends", "include", "import", "from", "set", "do", "break", "continue")
    val MIDDLE: Map<String, Set<String>> = mapOf("else" to setOf("if", "for"), "elif" to setOf("if"))

    /** Words that start a `{% %}` tag, for completion and the keyword highlighting Tera's lexer does not know. */
    val TAG_WORDS: List<String> = listOf(
        "if", "elif", "else", "endif", "for", "endfor", "block", "endblock", "extends", "include", "import", "from",
        "macro", "endmacro", "call", "endcall", "set", "endset", "with", "endwith", "filter", "endfilter",
        "autoescape", "endautoescape", "raw", "endraw", "do", "break", "continue",
    )

    /** Words inside expressions. */
    val EXPRESSION_WORDS = setOf("and", "or", "not", "in", "is", "if", "else", "true", "false", "none", "True", "False", "None", "loop", "caller", "super", "self", "varargs", "kwargs")
}
