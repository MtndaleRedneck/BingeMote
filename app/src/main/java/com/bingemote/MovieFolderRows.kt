package com.bingemote

/** Keep supplied order within folders and videos. Never manufacture a parent at the assigned root. */
internal fun movieFolderRows(raw: List<BrowseItem>, dir: String, atRoot: Boolean, relative: Boolean): List<BrowseItem> {
    val up = when {
        atRoot -> emptyList()
        relative -> listOf(BrowseItem(name = "..", isDir = true, path = dir.substringBeforeLast('\\', ""), uri = "", sizeBytes = 0L))
        else -> raw.filter { it.name == ".." }
    }
    return up + raw.filter { it.isDir && it.name != ".." } + raw.filter { !it.isDir && isVideoFile(it.name) }
}
