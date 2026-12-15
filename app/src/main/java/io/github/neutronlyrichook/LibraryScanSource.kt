package io.github.neutronlyrichook

internal data class LibraryScanSource(
    val guid: Long,
    val name: String,
    val roots: List<Root>
) {
    data class Root(val guid: Long, val path: String)

    val isPan115: Boolean get() = roots.any { isPan115SourcePath(it.path) }

    val label: String get() {
        val cloudRoot = roots.firstOrNull { isPan115SourcePath(it.path) }
        if (cloudRoot != null) return Pan115Runtime.loaded()?.resolveDisplayDirName(cloudRoot.guid, cloudRoot.path)
            ?: name.ifBlank { "115 网盘" }
        return name.ifBlank {
            roots.firstOrNull()?.path?.trimEnd('/')?.substringAfterLast('/')
                ?.takeIf { it.isNotBlank() } ?: "音乐源 $guid"
        }
    }
}

internal data class LibraryScanScope(
    val sources: List<LibraryScanSource>,
    val matched: List<LibraryScanSource> = emptyList()
)

internal fun currentScanSource(sources: List<LibraryScanSource>, rootPath: String?): LibraryScanSource? {
    val folder = rootPath?.substringAfter('|', "")?.takeIf { rootPath.startsWith("TOP:8,") } ?: return null
    val guid = NeutronLibraryBrowser.GUID_REGEX.find(folder)?.groupValues?.get(1)?.toLongOrNull() ?: return null
    return sources.singleOrNull { source ->
        source.guid == guid || source.guid.toInt().toLong() == guid || source.roots.any { it.guid == guid }
    }
}

internal fun matchPlaylistScanSources(
    sources: List<LibraryScanSource>,
    tracks: List<LibraryBrowseItem>,
    membership: Map<Long, Set<Long>>
): List<LibraryScanSource> {
    if (tracks.isEmpty()) return emptyList()
    val roots = mutableMapOf<String, MutableSet<Long>>()
    for (source in sources) {
        for (root in source.roots) {
            if (root.path.startsWith('/')) {
                roots.getOrPut(root.path.trimEnd('/')) { mutableSetOf() }.add(source.guid)
            }
        }
    }
    val pathMatches = HashMap<String, Set<Long>>()
    val matched = HashSet<Long>()
    for (track in tracks) {
        val registered = membership[track.guid]
        if (!registered.isNullOrEmpty()) {
            matched.addAll(registered)
            continue
        }
        val directory = track.filePath?.takeIf { it.startsWith('/') }?.substringBeforeLast('/')
            ?: return emptyList()
        val byPath = pathMatches.getOrPut(directory) {
            val candidates = mutableSetOf<Long>()
            var parent = directory
            while (true) {
                roots[parent]?.let(candidates::addAll)
                if (parent.isEmpty()) break
                parent = parent.substringBeforeLast('/', "")
            }
            candidates
        }
        // Paths can overlap between sources. Only use an unambiguous path
        // match when the database has no membership for a track.
        matched.add(byPath.singleOrNull() ?: return emptyList())
    }
    return sources.filter { it.guid in matched }
}
