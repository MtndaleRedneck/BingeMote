package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class SharedScreenRulesTest {
    @Test fun folderKeepsMediaOrderAndNeverShowsParentAtAssignedRoot() {
        val parent = BrowseItem("..", true, "up", "", 0)
        val clip = BrowseItem("clip.mkv", false, "clip", "", 0)
        val folder = BrowseItem("Season", true, "folder", "", 0)
        val text = BrowseItem("notes.txt", false, "notes", "", 0)
        val raw = listOf(clip, parent, text, folder)
        assertEquals(listOf(folder, clip), movieFolderRows(raw, "Shows\\Season", true, false))
        assertEquals(listOf(parent, folder, clip), movieFolderRows(raw, "Shows\\Season", false, false))
        assertEquals("Shows", movieFolderRows(raw, "Shows\\Season", false, true).first().path)
    }

    @Test fun exposedPlaybackPriorityAndCopyAreShared() {
        assertEquals("VLC refused the password", playbackHeadline(true, true, true, "clip.mkv"))
        assertEquals("Trying to reconnect", playbackHeadline(false, true, true, "clip.mkv"))
        assertEquals("Nothing playing", playbackHeadline(false, false, false, ""))
        assertEquals("Both devices need to be on the same network", playbackCaption(true, true, "playing"))
        assertEquals("Paused", playbackCaption(false, false, "paused"))
    }

    @Test fun storedFolderNormalizationPreservesNetworkSharePrefix() {
        assertEquals("C:\\Movies\\Drama", normalizeWinPath("  C:/Movies//Drama  "))
        assertEquals("\\\\server\\share", normalizeWinPath("//server//share"))
        assertEquals("", normalizeWinPath("  "))
    }
}
