package app.retriever.core

/** How [folderTree] orders a level. [SMART]: everyday folders first at the top, A to Z further down. */
enum class FolderSort { SMART, RECENT, NAME, LARGEST, MOST_FILES }

/**
 * One folder's own files, not its subfolders' ([Store.folderSummaries]). [bytes] counts known sizes only; [mediaFiles]
 * are photos, screenshots and videos, and [otherFiles] the files of no kind the app knows (databases, backups).
 */
data class FolderStats(val folder: String, val files: Long, val bytes: Long, val latestModified: Long, val mediaFiles: Long = 0, val otherFiles: Long = 0)

/**
 * A folder one level under the folder being shown. [name] is what to call it: the last part of [path], an app's own name
 * for its shared media under Android/media ("WhatsApp"), or, from [folderChildren], several parts when folders holding nothing but one
 * subfolder were joined ("media/com.whatsapp"); empty for files at the top level. [files], [bytes] and [latestModified]
 * cover every file under it, its subfolders' too; [directFiles] only those in [path] itself. [subtitlePath]: where a
 * folder shown out of place really is, e.g. "Android/media/com.whatsapp" for WhatsApp's media; null when [path] says it.
 */
data class FolderNode(
    val path: String,
    val name: String,
    val files: Long,
    val bytes: Long = 0,
    val latestModified: Long = 0,
    val subfolderCount: Int = 0,
    val directFiles: Long = 0,
    val isMediaHeavy: Boolean = false,
    val subtitlePath: String? = null,
)

/**
 * The folders directly under [parent] (null: the top), A to Z, from per-folder file counts such as [Store.folders]. A
 * folder with no files of its own appears when files sit further down; one that holds just a single subfolder is joined
 * with it, so a deep app folder takes one tap, not five.
 */
fun folderChildren(counts: List<Pair<String, Long>>, parent: String?): List<FolderNode> {
    val prefix = if (parent == null) "" else "$parent/"
    val below = counts.filter { (path, _) -> path.startsWith(prefix) && path != parent }
    // At the top, files with no folder at all are a node of their own, named by the app ("Top level").
    val top = if (parent == null) below.filter { it.first.isEmpty() } else emptyList()
    val nodes = (below - top.toSet()).groupBy { (path, _) -> prefix + path.removePrefix(prefix).substringBefore('/') }
        .map { (path, group) -> join(counts, FolderNode(path, path.removePrefix(prefix), group.sumOf { it.second })) }
    return top.map { FolderNode("", "", it.second) } + nodes.sortedBy { it.name.lowercase() }
}

private tailrec fun join(counts: List<Pair<String, Long>>, node: FolderNode): FolderNode {
    if (counts.any { it.first == node.path }) return node
    val only = folderChildren(counts, node.path).singleOrNull() ?: return node
    return join(counts, FolderNode(only.path, node.name + "/" + only.name, node.files))
}

/** The top's everyday folders, Android's standard public directories, in this order, before the rest ([FolderSort.SMART]). */
private val EVERYDAY = listOf(
    "Download", "Downloads", "Documents", "DCIM", "Pictures", "Movies", "Music", "Recordings", "Audiobooks", "Podcasts",
    "Alarms", "Notifications", "Ringtones",
).withIndex().associate { it.value.lowercase() to it.index }

private const val APP_FOLDERS = "Android/media/"

/** Folder names that say nothing about whose media it is, skipped when naming an app's media without its label. */
private val GENERIC_PARTS = setOf("media", "files", "cache", "shared")

/** Package name parts that say nothing about the app ("com.foo.android"), skipped when naming it by its package. */
private val GENERIC_PACKAGE_PARTS = setOf("com", "org", "net", "io", "app", "apps", "android", "co", "de", "me", "www")

private fun isUnder(path: String, root: String) = path == root || path.startsWith("$root/")

/** An app's shared media (Android/media/<pkg>/...): its first folder worth showing, at the top under the app's name. */
private class AppMedia(val pkg: String, val root: String, val path: String, val name: String)

/** The package an Android/media path belongs to ("com.whatsapp"), or null when [path] is not inside one. */
private fun mediaPackage(path: String): String? {
    if (!path.startsWith(APP_FOLDERS)) return null
    return path.removePrefix(APP_FOLDERS).substringBefore('/').ifEmpty { null }
}

/**
 * Every app with files worth showing under Android/media, each passed through its folders that hold one subfolder and no
 * files, and named by [appLabel] (the installed app's own name) or else by its folders or package.
 */
private fun appMedia(kept: List<FolderStats>, appLabel: (String) -> String?): List<AppMedia> =
    kept.filter { it.files > 0 }.mapNotNullTo(LinkedHashSet()) { mediaPackage(it.folder) }.map { pkg ->
        val root = APP_FOLDERS + pkg
        val path = passThroughPath(kept, root)
        AppMedia(pkg, root, path, appName(pkg, root, path, appLabel))
    }

private fun appName(pkg: String, root: String, path: String, appLabel: (String) -> String?): String {
    appLabel(pkg)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val parts = path.removePrefix(root).split('/').filter { it.isNotBlank() }
    parts.firstOrNull { it.lowercase() !in GENERIC_PARTS }?.let { return it }
    val named = pkg.split('.').firstOrNull { it.isNotBlank() && it.lowercase() !in GENERIC_PACKAGE_PARTS } ?: return pkg
    return named.replaceFirstChar { it.uppercaseChar() }
}

/**
 * The file explorer's folders directly under [parent] (null: the top), from [stats] (one per folder, [Store.folderSummaries]).
 * With [hideNoiseOnly], an app folder under Android/media that holds only files of no known kind (a chat app's databases
 * and backups) is left out. At the top, every app's shared media under Android/media/<pkg> stands as its own folder,
 * named by [appLabel] (the installed app's name for a package; null when unknown) or else by its own folders, and is
 * counted there only; Android itself shows only what is left. Under Android/media, a folder with no files of its own and
 * one subfolder is passed through to the first that has more, keeping that one's name. Files with no folder at all are
 * the node with an empty path, always last.
 */
fun folderTree(
    stats: List<FolderStats>,
    parent: String?,
    sort: FolderSort = FolderSort.SMART,
    hideNoiseOnly: Boolean = true,
    appLabel: (String) -> String? = { null },
): List<FolderNode> {
    val kept = keep(stats, hideNoiseOnly)
    val apps = appMedia(kept, appLabel)
    // Inside an app's media every folder shows; anywhere else that media is left to its own node at the top.
    val scope = if (parent != null && apps.any { isUnder(parent, it.root) }) {
        kept
    } else {
        kept.filterNot { s -> apps.any { isUnder(s.folder, it.root) } }
    }
    val prefix = if (parent == null) "" else "$parent/"
    val children = scope.filter { it.folder.startsWith(prefix) && it.folder.isNotEmpty() && it.folder != parent }
        .mapTo(LinkedHashSet()) { prefix + it.folder.removePrefix(prefix).substringBefore('/') }
    val nodes = children.map { path -> passThrough(scope, path) }.toMutableList()
    if (parent == null) apps.mapTo(nodes) { node(kept, it.path, it.name, it.root) }
    val top = if (parent == null) scope.filter { it.folder.isEmpty() } else emptyList()
    return nodes.sortedWith(order(sort, atTop = parent == null)) + top.map { node(listOf(it), "", "", null) }
}

/** One step of a folder's path as the path bar shows it: [label] names it, [path] opens it. */
data class FolderBreadcrumb(val path: String, val label: String)

/**
 * The steps to [path], as [folderTree] lays the folders out: inside an app's media (Android/media/<pkg>/...), the folders
 * down to the one shown at the top are a single step under the app's name, so no step opens an empty wrapper; elsewhere
 * each folder is its own step ("DCIM", "DCIM/Camera"). Files with no folder are one step with an empty label.
 */
fun folderBreadcrumbs(path: String, stats: List<FolderStats> = emptyList(), appLabel: (String) -> String? = { null }): List<FolderBreadcrumb> {
    if (path.isEmpty()) return listOf(FolderBreadcrumb("", ""))
    val pkg = mediaPackage(path) ?: return plainBreadcrumbs(path, "")
    val root = APP_FOLDERS + pkg
    // Without stats of its files, the app's own folder stands for it.
    val app = appMedia(keep(stats, hideNoiseOnly = true).filter { isUnder(it.folder, root) }, appLabel).singleOrNull()
        ?: AppMedia(pkg, root, root, appName(pkg, root, root, appLabel))
    // A wrapper above the app's top folder is still the app.
    if (!isUnder(path, app.path)) return listOf(FolderBreadcrumb(path, app.name))
    return listOf(FolderBreadcrumb(app.path, app.name)) + plainBreadcrumbs(path.removePrefix(app.path).removePrefix("/"), app.path)
}

private fun plainBreadcrumbs(relative: String, base: String): List<FolderBreadcrumb> {
    if (relative.isEmpty()) return emptyList()
    var at = base
    return relative.split('/').map { part ->
        at = if (at.isEmpty()) part else "$at/$part"
        FolderBreadcrumb(at, part)
    }
}

private fun keep(stats: List<FolderStats>, hideNoiseOnly: Boolean) =
    if (hideNoiseOnly) stats.filterNot { it.folder.startsWith(APP_FOLDERS) && it.files == it.otherFiles } else stats

/** [path]'s node; under Android/media, a folder holding only one subfolder gives way to it, said to be in its parent. */
private fun passThrough(scope: List<FolderStats>, path: String): FolderNode {
    val at = passThroughPath(scope, path)
    val subtitle = if (at == path) null else at.substringBeforeLast('/')
    return node(scope, at, at.substringAfterLast('/'), subtitle)
}

/** Under Android/media, the first folder below [path] that has files of its own or more than one subfolder. */
private fun passThroughPath(scope: List<FolderStats>, path: String): String {
    var at = path
    if (at.startsWith(APP_FOLDERS)) {
        while (scope.none { it.folder == at }) at = childrenOf(scope, at).singleOrNull() ?: break
    }
    return at
}

private fun childrenOf(scope: List<FolderStats>, path: String): Set<String> {
    val prefix = "$path/"
    return scope.filter { it.folder.startsWith(prefix) }.mapTo(HashSet()) { prefix + it.folder.removePrefix(prefix).substringBefore('/') }
}

private fun node(scope: List<FolderStats>, path: String, name: String, subtitle: String?): FolderNode {
    val under = scope.filter { isUnder(it.folder, path) }
    val files = under.sumOf { it.files }
    val media = under.sumOf { it.mediaFiles }
    return FolderNode(
        path = path,
        name = name,
        files = files,
        bytes = under.sumOf { it.bytes },
        latestModified = under.maxOfOrNull { it.latestModified } ?: 0L,
        subfolderCount = childrenOf(under, path).size,
        directFiles = under.filter { it.folder == path }.sumOf { it.files },
        isMediaHeavy = files > 0 && media * 10 >= files * 7,
        subtitlePath = subtitle,
    )
}

/** An everyday folder's place at the top; only a real top-level folder is one, so an app named "Music" sorts with the rest. */
private fun everydayRank(node: FolderNode): Int = if ('/' in node.path) EVERYDAY.size else EVERYDAY[node.path.lowercase()] ?: EVERYDAY.size

private fun order(sort: FolderSort, atTop: Boolean): Comparator<FolderNode> {
    val byName = compareBy<FolderNode> { it.name.lowercase() }.thenBy { it.path }
    return when (sort) {
        FolderSort.SMART -> if (atTop) {
            compareBy(::everydayRank).thenByDescending { it.latestModified }.then(byName)
        } else {
            byName
        }

        FolderSort.RECENT -> compareByDescending<FolderNode> { it.latestModified }.then(byName)

        FolderSort.NAME -> byName

        FolderSort.LARGEST -> compareByDescending<FolderNode> { it.bytes }.then(byName)

        FolderSort.MOST_FILES -> compareByDescending<FolderNode> { it.files }.then(byName)
    }
}
