plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.3.0"
    id("org.jetbrains.intellij.platform") version "2.19.0"
}

group = "com.tera"
version = "1.4.2"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

// The Rust render-context integration (src/rust) needs the Rust plugin's classes: they come from the local
// RustRover given by -PrustRoverHome, else from ~/Applications/RustRover.app when present. Without either,
// the plugin is built without that integration.
val rustRoverHomeProperty = providers.gradleProperty("rustRoverHome").orNull
val rustPluginLib = (rustRoverHomeProperty?.let(::file) ?: file("${System.getProperty("user.home")}/Applications/RustRover.app"))
    .resolve("Contents/plugins/intellij-rust/lib").takeIf { it.isDirectory }

// A release must carry the Rust integration: without it the plugin works in RustRover and CLion only partly and logs
// "Cannot create extension (class=com.tera.tera.rust.TeraRustContextProvider)". `-Prelease=true` refuses to package without it.
// It looks at the resolved task graph, not at the task names typed, so `signPlugin` and `publishPlugin`, which run
// `buildPlugin` first, are covered too.
val releaseBuild = providers.gradleProperty("release").orNull == "true"
gradle.taskGraph.whenReady {
    if (releaseBuild && rustPluginLib == null && hasTask(":buildPlugin")) {
        throw GradleException("No Rust plugin classes found, so src/rust would be left out of the plugin. " +
            "Build with -PrustRoverHome=/path/to/RustRover.app (or put RustRover at ~/Applications/RustRover.app).")
    }
}

sourceSets {
    main { if (rustPluginLib != null) kotlin.srcDir("src/rust/kotlin") }
    test { if (rustRoverHomeProperty != null) kotlin.srcDir("src/rustTest/kotlin") }
}

// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    if (rustRoverHomeProperty == null && rustPluginLib != null) {
        compileOnly(fileTree(rustPluginLib) { include("*.jar", "modules/*.jar") })
    }
    testImplementation("junit:junit:4.13.2")
    intellijPlatform {
        val rustRoverHome = providers.gradleProperty("rustRoverHome").orNull
        if (rustRoverHome != null) {
            // Rust integration: build and test against a local RustRover, which bundles the Rust plugin.
            local(rustRoverHome)
            bundledPlugins("com.jetbrains.rust", "com.intellij.css", "JavaScript")
        } else if (providers.gradleProperty("webTests").orNull == "true") {
            intellijIdeaUltimate("2025.1")
            bundledPlugins("com.intellij.css", "JavaScript")
        } else {
            intellijIdeaCommunity("2025.1")
        }
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)

        // Add plugin dependencies for compilation here:



    }
}

intellijPlatform {
    pluginVerification {
        ides {
            create(org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.IntellijIdeaCommunity, "2025.1")
            providers.gradleProperty("verifyIde").orNull?.let { local(file(it)) }
        }
    }
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "251"
            // untilBuild 不设上限，兼容所有未来版本
        }

        changeNotes = """
            <h3>1.4.2</h3>
            <ul>
              <li><b>Laravel views, shared variables</b>: <code>view::share("menu", ..)</code> in a middleware and <code>views.share(..)</code> in <code>with_views</code> are known to every view, with Cmd/Ctrl+click to the <code>share</code> call, and the type of the shared value (<code>menu: Vec&lt;MenuItem&gt;</code>).</li>
              <li><b>Laravel views, quick fixes (Alt+Enter)</b>: <b>Create view</b> for a view that does not exist (in a template, and in the Rust string of <code>view("pages.new", ..)</code>); <b>Pass 'x' to the view</b> for a variable no handler passes, into <code>data! {}</code> or as <code>with_html</code>.</li>
              <li><b>Laravel views</b>: Cmd/Ctrl+click on a variable (<code>selected</code>, <code>color_picker</code>) opens the Rust code that passes it with <code>data! {}</code> or <code>with_html</code>.</li>
            </ul>
            <hr/>
            <ul>
              <li><b>Laravel view 共用變數</b>：middleware 裡的 <code>view::share("menu", ..)</code> 與 <code>with_views</code> 裡的 <code>views.share(..)</code> 所有 view 都認得，可 Cmd/Ctrl+點擊跳到 <code>share</code>，並顯示共用值的型別（<code>menu: Vec&lt;MenuItem&gt;</code>）。</li>
              <li><b>Laravel view 快速修正（Alt+Enter）</b>：不存在的 view 可以<b>建立</b>（模板裡與 Rust 的 <code>view("pages.new", ..)</code> 字串都可以）；沒有 handler 傳入的變數可以<b>加入</b> <code>data! {}</code> 或 <code>with_html</code>。</li>
              <li><b>Laravel view</b>：對變數（<code>selected</code>、<code>color_picker</code>）按 Cmd/Ctrl+點擊，會跳到 Rust 裡用 <code>data! {}</code> 或 <code>with_html</code> 傳入它的那一行。</li>
            </ul>
            <h3>1.4.1</h3>
            <ul>
              <li><b>Fixes an error in RustRover and CLion</b>: "Cannot create extension (class=com.tera.tera.rust.TeraRustContextProvider)". The Rust integration was missing from 1.4.0, so variables from your Rust code did not work.</li>
              <li><b>Fixes</b> "Read access is allowed from inside read-action only" when a Laravel view uses <code>extends</code>, <code>include</code> or <code>import</code>.</li>
              <li><b>JavaScript and CSS in templates</b>: <code>{{ }}</code> where a value is expected, such as <code>window.locale = {{ locale | tojson }};</code>, no longer shows "Expression expected". This covers every <code>&lt;script type&gt;</code>, <code>&lt;style&gt;</code> and <code>style=""</code>, and JSON-LD with <code>{{ }}</code>.</li>
              <li><b>Laravel views</b>: variables added later with <code>page = page.with_html("name", ..)</code> in the handler are now known to the view.</li>
              <li><b>Settings page</b>: groups for Template Mode and Tera Templates, wrapped descriptions, and a Template roots box of normal size.</li>
            </ul>
            <hr/>
            <ul>
              <li><b>修正 RustRover／CLion 的錯誤</b>：「Cannot create extension (class=com.tera.tera.rust.TeraRustContextProvider)」。1.4.0 漏掉了 Rust 整合，所以來自 Rust 程式碼的變數無法使用。</li>
              <li><b>修正</b> Laravel view 使用 <code>extends</code>、<code>include</code>、<code>import</code> 時出現的「Read access is allowed from inside read-action only」。</li>
              <li><b>模板裡的 JavaScript 與 CSS</b>：<code>{{ }}</code> 出現在需要值的位置（例如 <code>window.locale = {{ locale | tojson }};</code>）不再顯示「Expression expected」，涵蓋各種 <code>&lt;script type&gt;</code>、<code>&lt;style&gt;</code>、<code>style=""</code>，以及含 <code>{{ }}</code> 的 JSON-LD。</li>
              <li><b>Laravel view</b>：handler 之後才用 <code>page = page.with_html("name", ..)</code> 加入的變數，view 現在也認得。</li>
              <li><b>設定頁</b>：分成 Template Mode 與 Tera Templates 兩組，說明文字會換行，Template roots 文字框恢復正常大小。</li>
            </ul>
            <h3>1.4.0</h3>
            <p>The plugin is now <b>Tera &amp; MiniJinja Studio</b> (formerly Tera Template Studio): it adds MiniJinja, the engine of Laravel for Rust views.</p>
            <ul>
              <li><b>Template modes</b>: each template is handled as Tera or as MiniJinja, detected per file. The two are kept apart: Tera templates work exactly as before.</li>
              <li><b>Laravel for Rust views</b> (<code>resources/**/*.html</code> of a <code>laravel-rust</code> crate) open as templates with no setup.</li>
              <li>Laravel's helpers (<code>vite</code>, <code>route</code>, <code>csrf_field</code>, <code>old</code>, <code>error</code>, <code>attributes</code>, …), MiniJinja's filters, tests and tags, and functions registered with <code>add_function</code>: completion, hover and go to definition.</li>
              <li>View names such as <code>layouts.app</code> resolve, complete and are checked; the data handlers pass to <code>view(..)</code> is completed.</li>
            </ul>
            <p>Settings → Languages &amp; Frameworks → Tera → Template mode can force either engine.</p>
            <hr/>
            <p>外掛更名為 <b>Tera &amp; MiniJinja Studio</b>（原 Tera Template Studio），新增 Laravel for Rust 所用的 MiniJinja 引擎。</p>
            <ul>
              <li><b>模板模式</b>：每個模板依檔案判定為 Tera 或 MiniJinja，兩者互相隔離，Tera 模板的行為完全不變。</li>
              <li><b>Laravel for Rust 的 view</b>（<code>laravel-rust</code> crate 的 <code>resources/**/*.html</code>）不需設定即以模板開啟。</li>
              <li>Laravel 輔助函式、MiniJinja 的 filter／test／標籤、<code>add_function</code> 註冊的函式：補全、懸停說明、跳到定義。</li>
              <li><code>layouts.app</code> 形式的 view 名稱可解析、補全與檢查；handler 傳給 <code>view(..)</code> 的資料可補全。</li>
            </ul>
            <p>可在 Settings → Languages &amp; Frameworks → Tera → Template mode 強制使用其中一種引擎。</p>
            <h3>1.3.1</h3>
            <ul>
              <li><b>Zola sites</b>: components defined in <code>.html</code> templates are found, no more "Unknown component".</li>
              <li><b>Zola functions and filters</b> (<code>get_url</code>, <code>get_section</code>, <code>markdown</code>, …) are known, and <code>date</code> or <code>striptags</code> are no longer reported as removed.</li>
              <li><b>Zola variables</b>: <code>page</code>, <code>section</code>, <code>term</code> and <code>config</code> have completion, hover and typo warnings.</li>
            </ul>
            <p>Register <code>*.html</code> under Settings → Editor → File Types → Tera Template to use it in a Zola site.</p>
            <hr/>
            <ul>
              <li><b>Zola 網站</b>：找得到 <code>.html</code> 模板裡定義的元件，不再顯示「Unknown component」。</li>
              <li><b>Zola 函式與 filter</b>（<code>get_url</code>、<code>get_section</code>、<code>markdown</code>……）可辨識，<code>date</code>、<code>striptags</code> 不再被標為已移除。</li>
              <li><b>Zola 變數</b>：<code>page</code>、<code>section</code>、<code>term</code>、<code>config</code> 有補全、懸停說明與拼字警告。</li>
            </ul>
            <p>在 Zola 網站使用請到 Settings → Editor → File Types → Tera Template 加入 <code>*.html</code>。</p>
        """.trimIndent()
    }
}

tasks {
    test {
        systemProperty("tera.webTests", providers.gradleProperty("webTests").getOrElse("false"))
        if (providers.gradleProperty("webTests").orNull != "true") {
            exclude("**/TeraWebIntegrationTest.class")
        }
    }
    // Set the JVM compatibility versions
    withType<JavaCompile> {
        val level = if (providers.gradleProperty("rustRoverHome").isPresent) "25" else "21"
        sourceCompatibility = level
        targetCompatibility = level
    }

    // buildSearchableOptions 在非默认 locale 系统上有已知 bug，禁用之
    buildSearchableOptions {
        enabled = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(
            if (providers.gradleProperty("rustRoverHome").isPresent) org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_25
            else org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
        )
    }
}
