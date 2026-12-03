package com.bingemote

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** VLC control goes through the helper relay only: no host, port or VLC password reaches the transport. */
class VlcViaHelperTest {
    private val seen = mutableListOf<Pair<String, String>>()
    private var savedTransport: ((String, String, Int, Int) -> String)? = null
    private var savedStream: ((String, List<String>, String?) -> String)? = null

    @Before fun setUp() {
        savedTransport = Vlc.transport; savedStream = Vlc.streamTransport
        Vlc.resetPlaylistStateForTests()
        Vlc.transport = { page, query, _, _ ->
            seen.add(page to query)
            // Mirror the helper relay's real allow-list (VlcRelay.cs): a page the PC would refuse
            // with a 400 must fail here too, so the tests notice if the app ever asks for one.
            if (page !in setOf("status.json", "browse.json", "playlist.json")) throw Vlc.VlcError("The PC answered with error 400.")
            """{"state":"playing","time":5,"length":100,"volume":256}"""
        }
    }
    @After fun tearDown() { Vlc.transport = savedTransport!!; Vlc.streamTransport = savedStream!!; Vlc.resetPlaylistStateForTests() }

    @Test fun statusUsesRelayWithNoQuery() {
        val s = Vlc.status("192.168.1.10", 8080, "secret")
        assertTrue(s.playing)
        // status.json, then playlist.json for the playing item's real input uri.
        assertEquals(listOf("status.json" to "", "playlist.json" to ""), seen)
    }

    @Test fun commandsKeepTheirShape() {
        Vlc.togglePause("h", 1, "pw"); Vlc.skip("h", 1, "pw", 10); Vlc.skip("h", 1, "pw", -10)
        Vlc.setVolume("h", 1, "pw", 128); Vlc.setSubtitleTrack("h", 1, "pw", 3)
        assertEquals(
            listOf("command=pl_pause", "command=seek&val=%2B10s", "command=seek&val=-10s", "command=volume&val=128", "command=subtitle_track&val=3"),
            seen.map { it.second })
        assertTrue(seen.all { it.first == "status.json" })
    }

    @Test fun localFileGoesThroughRelayAsInPlay() {
        Vlc.playUri("h", 1, "pw", "file:///C:/Movies/a.mkv")
        assertEquals("command=in_play&input=file%3A%2F%2F%2FC%3A%2FMovies%2Fa.mkv", seen.single().second)
    }

    @Test fun phoneStreamGoesThroughPlayStreamNotRelay() {
        var got: Pair<String, List<String>>? = null
        Vlc.streamTransport = { url, subs, _ -> got = url to subs; "{}" }
        Vlc.playUri("h", 1, "pw", "https://192.168.1.20:41000/s/abc/1", listOf("https://192.168.1.20:41000/s/abc/1/sub/0"))
        assertEquals("https://192.168.1.20:41000/s/abc/1", got!!.first)
        assertEquals(1, got!!.second.size)
        assertTrue(seen.isEmpty())
    }

    @Test fun phoneStreamCarriesTheSavedFileName() {
        var gotName: String? = null
        Vlc.streamTransport = { _, _, name -> gotName = name; "{}" }
        Vlc.playUri("h", 1, "pw", "https://192.168.1.20:41000/s/abc/1", emptyList(), "Percy.Jackson.RENAMED-BY-USER.mkv")
        assertEquals("Percy.Jackson.RENAMED-BY-USER.mkv", gotName)
    }

    @Test fun browseUsesDirOrUri() {
        Vlc.transport = { page, query, _, _ -> seen.add(page to query); """{"element":[]}""" }
        Vlc.browse("h", 1, "pw", "C:\\Movies"); Vlc.browse("h", 1, "pw", "file:///C:/Movies")
        assertEquals(listOf("browse.json" to "dir=C%3A%5CMovies", "browse.json" to "uri=file%3A%2F%2F%2FC%3A%2FMovies"), seen)
    }

    @Test fun helperFailuresBecomeVlcUnreachable() {
        Vlc.transport = { _, _, _, _ -> throw HelperClient.NotPairedSecurely() }
        try { Vlc.status("h", 1, "pw"); fail() } catch (e: Vlc.Unreachable) { assertTrue(e.msg.isNotBlank()) }
    }
}
