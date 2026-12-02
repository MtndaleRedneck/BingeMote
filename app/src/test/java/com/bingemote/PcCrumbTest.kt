package com.bingemote

import org.junit.Assert.assertEquals
import org.junit.Test

class PcCrumbTest {
    @Test fun rootShowsItsLastTwoFolders() = assertEquals("Desktop\\Movies", pcCrumb("C:\\Users\\x\\Desktop\\Movies", "C:\\Users\\x\\Desktop\\Movies"))
    @Test fun subFoldersFollowTheRoot() =
        assertEquals("Desktop\\Movies\\.Watched\\Cars", pcCrumb("C:\\Users\\x\\Desktop\\Movies", "C:\\Users\\x\\Desktop\\Movies\\.Watched\\Cars"))
    @Test fun blankPathUsesTheRoot() = assertEquals("Desktop\\Movies", pcCrumb("C:\\Users\\x\\Desktop\\Movies", ""))
    @Test fun driveRootedFolderKeepsOnlyWhatIsLeftAfterTheDrive() = assertEquals("Movies", pcCrumb("D:\\Movies", "D:\\Movies"))
    @Test fun forwardSlashesTrailingSeparatorsAndCaseAreTolerated() = assertEquals("users\\movies\\Cars", pcCrumb("c:/users/movies/", "C:/Users/Movies/Cars/"))
    @Test fun pathOutsideTheRootShowsItsOwnLastTwoFolders() = assertEquals("Videos\\Old", pcCrumb("D:\\Movies", "E:\\Videos\\Old"))
    @Test fun nothingKnownShowsMovies() = assertEquals("Movies", pcCrumb("", ""))
}

class PhoneCrumbTest {
    private fun tree(id: String) = "content://com.android.externalstorage.documents/tree/" + java.net.URLEncoder.encode(id, "UTF-8")
    @Test fun pickedFolderShowsItsOwnName() = assertEquals("-Movies", phoneCrumb(tree("primary:-Movies"), emptyList()))
    @Test fun subFoldersFollowWithSlashes() = assertEquals("-Movies/-New/Dark Matter", phoneCrumb(tree("primary:-Movies"), listOf("-New", "Dark Matter")))
    @Test fun nestedPickShowsOnlyTheLastFolder() = assertEquals("Action", phoneCrumb(tree("primary:Movies/Action"), emptyList()))
    @Test fun sdCardRootsUseTheFolderNameToo() = assertEquals("Films", phoneCrumb(tree("1234-ABCD:Films"), emptyList()))
    @Test fun nothingPickedKeepsTheHint() = assertEquals(phoneFolderDisplay(""), phoneCrumb("", emptyList()))
    private fun raw(id: String) = "content://com.android.externalstorage.documents/tree/" + id
    @Test fun literalPlusInAFolderNameSurvives() = assertEquals("C++", phoneCrumb(raw("primary:C++"), emptyList()))
    @Test fun percentEncodedPlusAndSpaceDecodeRight() = assertEquals("C++ Stuff", phoneCrumb(raw("primary%3AC%2B%2B%20Stuff"), emptyList()))
    @Test fun settingsLineKeepsLiteralPlusToo() = assertEquals("/storage/emulated/0/4K+", phoneFolderDisplay(raw("primary:4K+")))
}
