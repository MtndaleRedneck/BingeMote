package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class VlcSubtitleRowsTest {
    private val sidecar = HelperClient.SubtitleFile("file-1", "Episode.srt", listOf(2))
    private val folder = HelperClient.SubtitleFolder("movie", listOf(sidecar), false)
    private val tracks = listOf(SubTrack(1, "English", false), SubTrack(2, "Sidecar", true))

    @Test fun mapsSidecarSelectionToOneRowAndClearsAmbiguousChecks() {
        val resolved = vlcSubtitleRows(tracks, folder, null, null, false, false, false, false, null)
        assertEquals(listOf(sidecar to true), resolved.files)
        assertEquals(listOf(tracks.first() to false), resolved.tracks)
        assertTrue(resolved.showTrackDivider)
        assertFalse(resolved.offChecked)
        val unknown = vlcSubtitleRows(tracks, folder, null, sidecar.id, true, false, false, false, null)
        assertFalse(unknown.files.single().second)
        assertFalse(unknown.offChecked)
    }

    @Test fun downShowsOnlyOffAndNeverRetainsStaleFilesErrorsOrDividers() {
        for ((unreachable, helperDown) in listOf(true to false, false to true)) {
            val rows = vlcSubtitleRows(tracks, folder, -1, null, false, unreachable, helperDown, true, "stale error")
            assertEquals(VlcSubtitleRows(offChecked = true), rows)
            assertFalse(rows.showFirstDivider)
        }
    }

    @Test fun transientCheckDoesNotMakeDividerButRealEmptyNoticeDoes() {
        val waiting = vlcSubtitleRows(emptyList(), null, null, null, false, false, false, true, null)
        assertTrue(waiting.showChecking)
        assertFalse(waiting.showFirstDivider)
        val empty = vlcSubtitleRows(emptyList(), folder.copy(files = emptyList()), null, null,
            false, false, false, false, null)
        assertTrue(empty.showEmptyNotice)
        assertTrue(empty.showFirstDivider)
    }
    @Test fun retainedWarningUsesCurrentMediaAndNeverDropsAnUnfinishedOtherMutation() {
        val old = SubtitleJournal.Entry("1", "pc", "old", "uncertain")
        val pending = SubtitleJournal.Entry("2", "pc", "next", "pending")
        val current = SubtitleJournal.Entry("3", "pc", "current", "uncertain")
        val summary = subtitleWarningSummary("current", listOf(old, pending, current), false)
        assertTrue(summary.unknown)
        assertEquals(setOf("next", "current"), summary.media)
        assertEquals("current", summary.folderMedia)
        assertFalse(subtitleWarningSummary("current", listOf(old), false).unknown)
        assertTrue(subtitleWarningSummary("current", emptyList(), true).unknown)
    }

    @Test fun oldRefreshCannotPublishOrClearTheReplacementAfterSourceSwitch() {
        val gate = VlcSubtitleFlight()
        val old = checkNotNull(gate.begin())
        assertNull(gate.begin())
        gate.invalidate()
        val new = checkNotNull(gate.begin())
        assertFalse(gate.owns(old))
        assertFalse(gate.finish(old))
        assertNull(gate.begin())
        assertTrue(gate.owns(new))
        assertTrue(gate.finish(new))
        assertNotNull(gate.begin())
    }

    @Test fun displayedSubtitleNeverBorrowsTheNewPairingGeneration() {
        assertNull(subtitleTapGeneration(null, 14))
        assertNull(subtitleTapGeneration(13, 14))
        assertEquals(14L as Long?, subtitleTapGeneration(14, 14))
        assertEquals(14L as Long?, subtitleTapGeneration(-1, 14))
    }

}
