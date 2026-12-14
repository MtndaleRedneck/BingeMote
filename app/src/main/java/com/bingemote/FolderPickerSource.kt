package com.bingemote

/** Shared choice and VLC route; a product can supply a separately paired library. */
internal fun createFolderPickerBackend(remote: RemoteState): FolderPickerBackend = object : FolderPickerBackend {
    private val store = remote.store
    private val productLoad = store.productFolderLoader()
    override val haptics get() = store.haptics
    override val initialPath get() = if (productLoad == null) store.moviesPath.trim() else ""
    override val selectionCorner = store.folderPickerSelectionCorner
    override val backNavigatesUp = store.folderPickerBackNavigatesUp

    override fun load(path: String, childPath: (String, String) -> String): FolderLoad =
        productLoad?.invoke(path, childPath) ?: loadHeldVlcFolder(store, path, childPath)
}
