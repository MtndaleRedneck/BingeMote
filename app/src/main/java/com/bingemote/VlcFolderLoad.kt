package com.bingemote

/** Browse the captured helper first, then its bound VLC relay. The app owns the
 * capture/save guard and decides whether its fallback exposes a synthetic Up row. */
internal fun loadVlcFolder(
    path: String,
    childPath: (String, String) -> String,
    save: ((String) -> FolderSelectionSave)?,
    showFallbackUp: Boolean,
    browseHelper: ((String) -> List<String>)?,
    browseVlc: (String) -> List<BrowseItem>,
): FolderLoad {
    if (browseHelper != null) try {
        val names = browseHelper(path)
        return FolderLoad.Loaded(FolderListing(names.map { name ->
            BrowseItem(name = name, isDir = true, path = childPath(path, name), uri = "", sizeBytes = 0L)
        }, true, save))
    } catch (e: Exception) { /* Older helper or unreachable; try VLC. */ }
    return try {
        FolderLoad.Loaded(FolderListing(browseVlc(path).filter { it.isDir }, showFallbackUp, save))
    } catch (e: Exception) {
        FolderLoad.Failed("Couldn't open that folder. Check the PC is on and VLC is running.")
    }
}

/** The shared VLC picker never retargets a browse or a save after the pairing changes. */
internal fun loadHeldVlcFolder(store: Store, path: String, childPath: (String, String) -> String): FolderLoad {
    val (record, generation) = store.folderPickerRecord()
        ?: return FolderLoad.Failed("Couldn't open that folder. Check the PC is on and VLC is running.")
    val changed = "The PC changed while this loaded. Try again."
    val save: (String) -> FolderSelectionSave = { folder ->
        try {
            if (store.pairingGeneration != generation) FolderSelectionSave.Failed(changed)
            else {
                HelperClient.setMoviesFolderHeld(record, folder)
                if (store.setMoviesPathIfCurrent(folder, generation)) FolderSelectionSave.Saved
                else FolderSelectionSave.Failed("The PC changed while this saved. Open the folder picker again.")
            }
        } catch (e: Exception) { FolderSelectionSave.Failed() }
    }
    val result = loadVlcFolder(path, childPath, save, showFallbackUp = store.folderPickerSynthesizesFallbackUp,
        browseHelper = { dir -> HelperClient.browse(record.host, record.port, record.token, dir, expectedRecord = record) },
        browseVlc = { dir -> Vlc.browseHeld(record, dir) })
    return if (store.pairingGeneration == generation) result else FolderLoad.Failed(changed)
}
