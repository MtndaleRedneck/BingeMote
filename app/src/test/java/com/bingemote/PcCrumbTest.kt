package com.bingemote

import org.junit.Assert.assertEquals
import org.junit.Test

class PcCrumbTest {
    private val sep = " › "
    @Test fun wholePathFromTheDriveToTheCurrentFolder() =
        assertEquals("C:${sep}Users${sep}x${sep}Movies${sep}.Watched${sep}Cars", pcCrumb("C:\\Users\\x\\Movies", "C:\\Users\\x\\Movies\\.Watched\\Cars"))
    @Test fun rootShowsItsFullPathToo() = assertEquals("D:${sep}Movies", pcCrumb("D:\\Movies", "D:\\Movies"))
    @Test fun blankPathUsesTheRoot() = assertEquals("D:${sep}Movies", pcCrumb("D:\\Movies", ""))
    @Test fun forwardSlashesAndTrailingSeparatorsAreTolerated() = assertEquals("c:${sep}movies${sep}Cars", pcCrumb("c:/movies/", "c:/movies/Cars/"))
    @Test fun nothingKnownShowsMovies() = assertEquals("Movies", pcCrumb("", ""))
}
