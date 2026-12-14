package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class VlcFolderLoadTest {
    @Test fun helperResultKeepsItsSaveAndDoesNotUseFallback() {
        val save: (String) -> FolderSelectionSave = { FolderSelectionSave.Saved }
        val result = loadVlcFolder("/root", { p, n -> "$p/$n" }, save, false,
            browseHelper = { path -> assertEquals("/root", path); listOf("Movies") },
            browseVlc = { throw AssertionError("fallback must not run") }) as FolderLoad.Loaded
        assertTrue(result.listing.showSyntheticUp)
        assertSame(save, result.listing.save)
        assertEquals("/root/Movies", result.listing.directories.single().path)
        assertTrue(result.listing.directories.single().isDir)
    }

    @Test fun vlcFallbackFiltersFilesAndKeepsAppSpecificUpBehavior() {
        val d = BrowseItem(name = "Dir", isDir = true, path = "/Dir", uri = "", sizeBytes = 0L)
        for (up in listOf(false, true)) {
            val result = loadVlcFolder("/", { _, _ -> "" }, null, up,
                browseHelper = { throw java.io.IOException("offline") },
                browseVlc = { path -> assertEquals("/", path); listOf(d, d.copy(isDir = false)) }) as FolderLoad.Loaded
            assertEquals(up, result.listing.showSyntheticUp)
            assertEquals(listOf(d), result.listing.directories)
            assertNull(result.listing.save)
        }
    }

    @Test fun relayFailureDoesNotCreateAListing() {
        val result = loadVlcFolder("/", { _, _ -> "" }, null, false, null,
            browseVlc = { throw java.io.IOException("offline") })
        assertTrue(result is FolderLoad.Failed)
    }
}
