package com.tera.tera

import com.intellij.openapi.vfs.VirtualFile

/**
 * Resolves Tera template names the way frameworks such as Rocket expose them: relative to a
 * template root, with the extensions after the first dot optional (`"macros"` finds
 * `macros.html.tera`). The root is found by walking up from the importing file.
 */
object TeraTemplateResolver {
    private const val MAX_NAMES = 500

    fun resolve(from: VirtualFile, name: String): VirtualFile? = resolveAll(from, name).firstOrNull()

    /**
     * Every template [name] can refer to at the nearest root that has a match: an exact path first,
     * then siblings that differ only by extensions (`macros.html.tera`, `macros.txt.tera`, ...).
     */
    fun resolveAll(from: VirtualFile, name: String): List<VirtualFile> {
        val rel = name.trim().trimStart('/')
        if (rel.isEmpty()) return emptyList()
        // A Laravel view names others the Laravel way (`layouts.app`, `billing::invoice`), from `resources/views`.
        laravelApp(from)?.let { (project, app) -> return TeraLaravel.resolve(project, app, name.trim()) }
        // Roots chosen in Settings → Tera come first.
        com.intellij.openapi.project.ProjectLocator.getInstance().guessProjectForFile(from)?.let { project ->
            for (root in TeraTemplateRoots.manual(project)) {
                val hits = TeraTemplateRoots.inRoot(root.dir, rel)
                if (hits.isNotEmpty()) return hits
            }
        }
        val base = rel.substringAfterLast('/')
        var dir = from.parent
        while (dir != null) {
            val found = linkedSetOf<VirtualFile>()
            dir.findFileByRelativePath(rel)?.takeIf { !it.isDirectory }?.let(found::add)
            val holder = if ('/' in rel) dir.findFileByRelativePath(rel.substringBeforeLast('/')) else dir
            holder?.takeIf { it.isDirectory }?.children
                ?.filter { !it.isDirectory && it.name.endsWith(".tera") && it.name.startsWith("$base.") }
                ?.sortedBy { it.name }
                ?.let(found::addAll)
            if (found.isNotEmpty()) return found.toList()
            dir = dir.parent
        }
        return emptyList()
    }

    /** The Laravel application of [from] when it is a view in Laravel mode. */
    private fun laravelApp(from: VirtualFile): Pair<com.intellij.openapi.project.Project?, TeraLaravel.App>? {
        val project = com.intellij.openapi.project.ProjectLocator.getInstance().guessProjectForFile(from)
        if (project == null) return TeraLaravel.appOf(from)?.takeIf { it.isView(from) }?.let { null to it }
        val info = TeraModes.forFile(project, from)
        return if (info.mode == TeraMode.LARAVEL) info.app?.let { project to it } else null
    }

    /** Template names usable in `import`/`extends`/`include`, relative to the nearest `templates` folder. */
    fun templateNames(from: VirtualFile): List<String> {
        laravelApp(from)?.let { (project, app) -> return TeraLaravel.viewNames(project, app).map { it.first } }
        var root = from.parent ?: return emptyList()
        val manual = com.intellij.openapi.project.ProjectLocator.getInstance().guessProjectForFile(from)?.let { TeraTemplateRoots.manual(it) }.orEmpty()
        manual.firstOrNull { com.intellij.openapi.vfs.VfsUtilCore.isAncestor(it.dir, from, true) }?.let { root = it.dir }
        var probe: VirtualFile? = if (manual.any { it.dir == root }) null else root
        while (probe != null) {
            if (probe.name == "templates") { root = probe; break }
            probe = probe.parent
        }
        val names = sortedSetOf<String>()
        fun walk(dir: VirtualFile, prefix: String) {
            for (child in dir.children) {
                if (names.size >= MAX_NAMES) return
                if (child.isDirectory) walk(child, "$prefix${child.name}/")
                else if (child.name.endsWith(".tera")) names.add(prefix + child.name.substringBefore('.'))
            }
        }
        walk(root, "")
        return names.toList()
    }
}
