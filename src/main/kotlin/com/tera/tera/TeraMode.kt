package com.tera.tera

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile

/**
 * The template mode of a file: which engine renders it, and so which half of the plugin handles it.
 *
 * The Tera modes ([TERA], [ZOLA]) share the original Tera implementation (lexer checks, built-ins, versions, components,
 * migration). [LARAVEL] is a separate engine, [MiniJinja](https://docs.rs/minijinja) as configured by Laravel for Rust,
 * and is handled by its own code ([TeraMiniJinja], [TeraLaravel]): none of the Tera checks, built-ins or quick fixes
 * reach a Laravel view, and nothing of MiniJinja reaches a Tera template. Only what both engines write the same way is
 * shared: the lexer, highlighting, blocks, macros, imports, folding and the template data language.
 */
enum class TeraMode(val id: String, val label: String, val engine: Engine) {
    TERA("tera", "Tera", Engine.TERA),
    ZOLA("zola", "Zola (Tera)", Engine.TERA),
    LARAVEL("laravel", "Laravel Rust (MiniJinja)", Engine.MINIJINJA);

    enum class Engine { TERA, MINIJINJA }

    val isTera: Boolean get() = engine == Engine.TERA
}

/** The mode of a file, why, and for [TeraMode.LARAVEL] the Laravel application the view belongs to. */
class TeraModeInfo(val mode: TeraMode, val source: String, val app: TeraLaravel.App? = null)

object TeraModes {
    /**
     * The mode of [file]: Settings → Tera first, then what the file's location says (a view of a Laravel for Rust
     * application, a Zola site), else plain Tera.
     */
    fun forFile(project: Project, file: VirtualFile?): TeraModeInfo {
        val app = file?.let(TeraLaravel::appOf)
        when (TeraSettings.getInstance(project).state.mode) {
            TeraMode.TERA.id -> return TeraModeInfo(TeraMode.TERA, "Settings → Tera")
            TeraMode.LARAVEL.id -> return TeraModeInfo(TeraMode.LARAVEL, "Settings → Tera", app ?: file?.let(TeraLaravel::looseApp))
        }
        if (file != null && app != null && app.isView(file)) {
            return TeraModeInfo(TeraMode.LARAVEL, "${app.manifest.name}: ${app.dependency}", app)
        }
        if (TeraZola.isZolaProject(project)) return TeraModeInfo(TeraMode.ZOLA, "Zola site")
        return TeraModeInfo(TeraMode.TERA, "default")
    }

    fun forFile(file: PsiFile): TeraModeInfo = forFile(file.project, file.originalFile.virtualFile)

    fun isLaravel(file: PsiFile?): Boolean = file != null && forFile(file).mode == TeraMode.LARAVEL

    fun isLaravel(project: Project, file: VirtualFile?): Boolean = forFile(project, file).mode == TeraMode.LARAVEL
}
