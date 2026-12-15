package com.bingemote

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VlcTest {
    private val savedPairingSource = HelperClient.pairingSource
    private var savedTransport: ((String, String, Int, Int) -> String)? = null

    @Before fun saveTransport() { savedTransport = Vlc.transport; Vlc.resetPlaylistStateForTests() }
    @After fun restoreTransport() { Vlc.transport = savedTransport!!; HelperClient.pairingSource = savedPairingSource; Vlc.resetPlaylistStateForTests() }

    @Test
    fun status_parses_playing_with_subtitles() {
        val o = JSONObject(
            """
            {
              "state": "playing",
              "time": 734,
              "length": 5340,
              "volume": 256,
              "fullscreen": true,
              "information": {
                "category": {
                  "meta": {"title": "", "filename": "Movie.Name.2024.mkv"},
                  "Stream 0": {"Type": "Video"},
                  "Stream 2": {"Type": "Subtitle", "Language": "English", "Codec": "SubRip"}
                }
              }
            }
            """.trimIndent(),
        )
        val s = Vlc.parseStatus(o)
        assertTrue(s.playing)
        assertEquals("Movie.Name.2024.mkv", s.title)
        assertEquals(734, s.timeSec)
        assertEquals(5340, s.lengthSec)
        assertEquals(256, s.volumeRaw)
        assertEquals(100, s.volumePct)
        assertTrue(s.fullscreen)
        assertEquals(4606, s.remainingSec)
    }

    @Test
    fun status_reads_input_url() {
        val o = JSONObject(
            """
            {
              "state": "playing",
              "information": {
                "category": {
                  "meta": {"title": "Movie", "url": "http://127.0.0.1:5309/m/e53571cf7f9010937ac2dfdaf2c006a7"}
                }
              }
            }
            """.trimIndent(),
        )
        assertEquals("http://127.0.0.1:5309/m/e53571cf7f9010937ac2dfdaf2c006a7", Vlc.parseStatus(o).inputUrl)
        assertEquals("", Vlc.parseStatus(JSONObject("""{"state":"playing"}""")).inputUrl)
    }

    @Test
    fun media_key_prefers_input_url_over_title() {
        // The startup flip that wiped the subtitle pick: relay id title, then the embedded tag,
        // same input URL - one video the whole time.
        val early = Vlc.parseStatus(JSONObject(
            """{"state":"playing","length":0,"information":{"category":{"meta":{"filename":"e53571cf7f9010937ac2dfdaf2c006a7","url":"http://127.0.0.1:5309/m/e53571cf7f9010937ac2dfdaf2c006a7"}}}}""",
        ))
        val parsed = Vlc.parseStatus(JSONObject(
            """{"state":"playing","length":2673,"information":{"category":{"meta":{"title":"Release Name 2024","url":"http://127.0.0.1:5309/m/e53571cf7f9010937ac2dfdaf2c006a7"}}}}""",
        ))
        assertEquals(Vlc.mediaKey(early), Vlc.mediaKey(parsed))
        val other = Vlc.parseStatus(JSONObject(
            """{"state":"playing","information":{"category":{"meta":{"title":"Release Name 2024","url":"http://127.0.0.1:5309/m/00112233445566778899aabbccddeeff"}}}}""",
        ))
        assertTrue(Vlc.mediaKey(early) != Vlc.mediaKey(other))
        // No URL: the old title+length key stands.
        val noUrl = VlcStatus("playing", "T", 0, 100, 0, false, emptyList())
        assertEquals("T 100", Vlc.mediaKey(noUrl))
    }

    @Test
    fun display_title_prefers_handed_off_name_for_phone_serves() {
        val relay = VlcStatus("playing", "e53571cf7f9010937ac2dfdaf2c006a7", 0, 0, 0, false, emptyList(),
            "http://127.0.0.1:5309/m/e53571cf7f9010937ac2dfdaf2c006a7")
        assertEquals("My Movie", Vlc.displayTitle(relay.copy(relayOwned = true, ownedRelayTitle = "My Movie")))
        // No remembered name (process restart with nothing persisted): VLC's title stands.
        assertEquals("e53571cf7f9010937ac2dfdaf2c006a7", Vlc.displayTitle(relay))
        // PC-local playback keeps VLC's title.
        val local = VlcStatus("playing", "Embedded Tag", 0, 100, 0, false, emptyList(), "file:///D:/movies/My%20Movie.mkv")
        assertEquals("Embedded Tag", Vlc.displayTitle(local))
    }


    /** Real captures, VLC 3.0.16 lua http, phone-relay playback: status.json meta
     *  carries NO url field (filename/ENCODER/DURATION only) and the playlist endpoint carries
     *  the true MRL. The fixtures this replaces assumed meta.url held the MRL, which let the
     *  subtitle-wipe and remembered-title regressions locked in on synthetic data. */
    private val realRelayStatusEarly = """
        {"state":"playing","time":0,"length":0,"volume":256,"currentplid":3,"information":{"category":{"meta":{"filename":"e53571cf7f9010937ac2dfdaf2c006a7-notag","ENCODER":"Lavf62.12.103","DURATION":"00:00:30.023000000"}}}}
        """.trimIndent()
    private val realRelayStatusLate = """
        {"state":"playing","time":6,"length":30,"volume":256,"currentplid":3,"information":{"category":{"meta":{"filename":"e53571cf7f9010937ac2dfdaf2c006a7-notag","title":"Release Name 2024","ENCODER":"Lavf62.12.103","DURATION":"00:00:30.023000000"}}}}
        """.trimIndent()
    private val realRelayPlaylist = """
        {"type":"node","ro":"rw","id":"0","name":"","children":[
          {"type":"node","ro":"ro","id":"1","name":"Playlist","children":[
            {"current":"current","ro":"rw","id":"3","name":"e53571cf7f9010937ac2dfdaf2c006a7-notag","uri":"http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7","duration":30,"type":"leaf"}]},
          {"type":"node","ro":"ro","id":"2","name":"Media Library","children":[]}]}
        """.trimIndent()

    @Test
    fun status_keys_identity_on_the_playlist_uri_helper_filtered_shape() {
        // The legacy helper answers with only the playing item's URI. Relay ownership is
        // refreshed even when VLC keeps the same playlist id.
        val relayMrl = "http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7"
        var statusJson = realRelayStatusEarly
        var playlistCalls = 0
        Vlc.transport = { page, _, _, _ ->
            if (page == "playlist.json") { playlistCalls++; "{\"uri\":\"$relayMrl\"}" } else statusJson
        }
        // Early sample: relay id only, no title yet.
        val early = Vlc.status("h", 1, "pw")
        assertEquals(relayMrl, early.inputUrl)
        assertEquals("e53571cf7f9010937ac2dfdaf2c006a7-notag", early.title)
        // Late sample: the embedded tag flips the title, the uri does not move - one video.
        statusJson = realRelayStatusLate
        val late = Vlc.status("h", 1, "pw")
        assertEquals(relayMrl, late.inputUrl)
        assertEquals("Release Name 2024", late.title)
        assertEquals(Vlc.mediaKey(early), Vlc.mediaKey(late))
        // The relay shape alone does not authorize a remembered name.
        assertEquals("Release Name 2024", Vlc.displayTitle(late))
        assertEquals(2, playlistCalls)
    }

    @Test
    fun status_re_asks_playlist_when_the_item_changes() {
        var statusJson = realRelayStatusEarly
        var playlistJson = "{\"uri\":\"http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7\"}"
        var playlistCalls = 0
        Vlc.transport = { page, _, _, _ -> if (page == "playlist.json") { playlistCalls++; playlistJson } else statusJson }
        assertEquals("http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7", Vlc.status("h", 1, "pw").inputUrl)
        // Next item: new currentplid, new uri.
        statusJson = realRelayStatusLate.replace("\"currentplid\":3", "\"currentplid\":4")
        playlistJson = "{\"uri\":\"http://127.0.0.1:8901/m/00112233445566778899aabbccddeeff\"}"
        assertEquals("http://127.0.0.1:8901/m/00112233445566778899aabbccddeeff", Vlc.status("h", 1, "pw").inputUrl)
        assertEquals(2, playlistCalls)
    }

    @Test
    fun status_degrades_once_on_an_old_helpers_refusal() {
        // Older helper: playlist.json is not on its allow-list (a 400 over the relay). The poll
        // degrades to the meta.url fallback and never asks again - no 400 on every poll.
        val statusJson = """
            {"state":"playing","time":6,"length":30,"currentplid":3,"information":{"category":{"meta":{"filename":"f.mkv","url":"http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7"}}}}
            """.trimIndent()
        var playlistCalls = 0
        Vlc.transport = { page, _, _, _ ->
            if (page == "playlist.json") { playlistCalls++; throw Vlc.VlcError("The PC answered with error 400.", 400) } else statusJson
        }
        val first = Vlc.status("h", 1, "pw")
        assertEquals("http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7", first.inputUrl)
        Vlc.status("h", 1, "pw"); Vlc.status("h", 1, "pw")
        assertEquals(1, playlistCalls)
    }

    @Test
    fun status_keeps_asking_after_a_transient_playlist_error() {
        // A 500 (or 405/413/429, or a timeout) is transient: the read degrades for that poll only
        // and the next poll asks again. Failures are never cached.
        val statusJson = realRelayStatusLate
        var fail = true
        var playlistCalls = 0
        Vlc.transport = { page, _, _, _ ->
            if (page == "playlist.json") {
                playlistCalls++
                if (fail) throw Vlc.VlcError("The PC answered with error 500.", 500)
                "{\"uri\":\"http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7\"}"
            } else statusJson
        }
        assertEquals("", Vlc.status("h", 1, "pw").inputUrl)
        fail = false
        assertEquals("http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7", Vlc.status("h", 1, "pw").inputUrl)
        assertEquals(2, playlistCalls)
    }

    @Test
    fun status_uses_the_opaque_key_for_non_relay_items() {
        // PC-local file: the helper's filtered answer is an opaque hmac256 key, not a path. It is
        // a stable identity for mediaKey, and it is NOT the relay shape, so VLC's title stands.
        Vlc.transport = { page, _, _, _ ->
            if (page == "playlist.json") "{\"uri\":\"hmac256:9f86d081884c7d659a2feaa0c55ad015\"}" else """
                {"state":"playing","time":6,"length":100,"currentplid":5,"information":{"category":{"meta":{"title":"Embedded Tag"}}}}
                """.trimIndent()
        }
        val s = Vlc.status("h", 1, "pw")
        assertEquals("hmac256:9f86d081884c7d659a2feaa0c55ad015", s.inputUrl)
        assertEquals("Embedded Tag", Vlc.displayTitle(s))
        val s2 = Vlc.status("h", 1, "pw")
        assertEquals(Vlc.mediaKey(s), Vlc.mediaKey(s2))
    }

    @Test
    fun status_skips_playlist_when_stopped() {
        var playlistCalls = 0
        Vlc.transport = { page, _, _, _ ->
            if (page == "playlist.json") { playlistCalls++; "{}" } else """{"state":"stopped","time":0,"length":0,"volume":0}"""
        }
        assertEquals("", Vlc.status("h", 1, "pw").inputUrl)
        assertEquals(0, playlistCalls)
    }

    @Test
    fun status_reads_raw_playlist_tree_when_unfiltered() {
        // The real VLC 3.0.16 capture shape (no helper filtering): the current node's uri is found.
        val seen = mutableListOf<String>()
        Vlc.transport = { page, _, _, _ ->
            seen.add(page)
            if (page == "playlist.json") realRelayPlaylist else realRelayStatusLate
        }
        assertEquals("http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7", Vlc.status("h", 1, "pw").inputUrl)
    }

    @Test
    fun raw_playlist_tree_first_current_wins_and_deep_nesting_is_bounded() {
        // Two nodes flagged current: the first in document order wins, deterministically.
        val two = realRelayPlaylist.replace(
            "{\"type\":\"node\",\"ro\":\"ro\",\"id\":\"2\",\"name\":\"Media Library\",\"children\":[]}",
            "{\"type\":\"node\",\"ro\":\"ro\",\"id\":\"2\",\"name\":\"Media Library\",\"children\":[{\"current\":\"current\",\"id\":\"9\",\"name\":\"Other\",\"uri\":\"file:///D:/other.mkv\",\"type\":\"leaf\"}]}",
        )
        Vlc.transport = { page, _, _, _ -> if (page == "playlist.json") two else realRelayStatusLate }
        assertEquals("http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7", Vlc.status("h", 1, "pw").inputUrl)
        // A hostile deep body: the depth cap bounds the walk instead of overflowing the stack.
        Vlc.resetPlaylistStateForTests()
        val deep = "{\"children\":".repeat(500) + "[]" + "}".repeat(500)
        Vlc.transport = { page, _, _, _ -> if (page == "playlist.json") deep else realRelayStatusLate }
        assertEquals("", Vlc.status("h", 1, "pw").inputUrl)
    }

    @Test
    fun status_falls_back_to_no_title() {
        val s = Vlc.parseStatus(JSONObject("""{"state":"stopped","time":0,"length":0,"volume":0}"""))
        assertFalse(s.playing)
        assertEquals("", s.title)
        assertEquals(0, s.volumePct)
        assertEquals(0, s.remainingSec)
    }

    @Test
    fun volume_percent_uses_256_scale() {
        assertEquals(50, Vlc.parseStatus(JSONObject("""{"state":"paused","volume":128}""")).volumePct)
        assertEquals(1, Vlc.parseStatus(JSONObject("""{"state":"paused","volume":3}""")).volumePct)
    }

    @Test
    fun format_time() {
        assertEquals("0:00", formatTime(0))
        assertEquals("0:05", formatTime(5))
        assertEquals("12:34", formatTime(754))
        assertEquals("1:00:00", formatTime(3600))
        assertEquals("1:29:00", formatTime(5340))
    }

    @Test
    fun format_skip() {
        assertEquals("5s", formatSkip(5))
        assertEquals("30s", formatSkip(30))
        assertEquals("1m", formatSkip(60))
        assertEquals("2m", formatSkip(120))
        assertEquals("5m", formatSkip(300))
    }

    @Test
    fun video_file_detection() {
        assertTrue(isVideoFile("movie.mkv"))
        assertTrue(isVideoFile("clip.MP4"))
        assertTrue(isVideoFile("old.avi"))
        assertTrue(isVideoFile("home.mov"))
        assertFalse(isVideoFile("notes.txt"))
        assertFalse(isVideoFile("cover.jpg"))
        assertFalse(isVideoFile("subtitle.srt"))
    }

    @Test
    fun format_size() {
        assertEquals("0 KB", formatSize(0))
        assertEquals("2 KB", formatSize(2048))
        assertEquals("1 MB", formatSize(1_500_000))
        assertEquals("1.9 GB", formatSize(2_000_000_000))
    }
    @Test fun ownership_and_title_follow_the_exact_playlist_item() {
        var playlist = ""
        var status = """{"state":"playing","currentplid":3,"information":{"category":{"meta":{"title":"Release Name 2024"}}}}"""
        val uri = "http://127.0.0.1:8901/m/012345678901234567890123456789ab"
        Vlc.transport = { page, _, _, _ -> if (page == "playlist.json") playlist else status }
        playlist = """{"uri":"$uri","own":true,"title":"Saved name"}"""
        val own = Vlc.status("h", 1, "pw")
        assertEquals(true, own.relayOwned)
        assertEquals("Saved name", Vlc.displayTitle(own))
        playlist = """{"uri":"$uri","itemId":4,"own":true,"title":"Next item"}"""
        val racing = Vlc.status("h", 1, "pw")
        assertTrue(racing.suppressPlayback)
        assertEquals(null, racing.ownedRelayTitle)
        playlist = """{"uri":"$uri","itemId":3,"own":false,"title":"Do not use"}"""
        val foreignMarked = Vlc.status("h", 1, "pw")
        assertTrue(foreignMarked.foreignRelay)
        playlist = """{}"""   // no current URI for the same status item: proven foreign survives the missed read
        val missed = Vlc.status("h", 1, "pw")
        assertTrue("a missing current URI must not revive the same proven foreign item", missed.foreignRelay)
        status = """{"state":"playing","currentplid":4,"information":{"category":{"meta":{"title":"Another Video"}}}}"""
        playlist = """{"uri":"http://127.0.0.1:8901/m/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""   // a different item is only unknown on an old helper
        val next = Vlc.status("h", 1, "pw")
        assertEquals(null, next.relayOwned)
        assertFalse(next.foreignRelay)
        assertTrue("a cold unmarked phone relay is not a playable claim", next.suppressPlayback)
        assertEquals("Another Video", Vlc.displayTitle(next))
        status = """{"state":"stopped","currentplid":3}"""
        val stopped = Vlc.status("h", 1, "pw")
        assertFalse(stopped.playing)
        assertEquals(null, stopped.relayOwned)
    }

    @Test fun first_active_sample_without_current_identity_never_restores_controls() {
        var body = "{}"
        Vlc.transport = { page, _, _, _ -> if (page == "playlist.json") body else """{"state":"playing","currentplid":48}""" }
        val missing = Vlc.status("h", 1, "pw")
        assertTrue(missing.suppressPlayback)
        assertFalse(missing.foreignRelay)
        body = """{"uri":"hmac256:ab4f59e0e07065b381422d9fa5550000","itemId":48}"""
        assertFalse(Vlc.status("h", 1, "pw").suppressPlayback)
    }

    @Test fun foreign_item_rereads_playlist_and_same_item_can_recover() {
        val uri = "http://127.0.0.1:8901/m/012345678901234567890123456789ab"
        var reads = 0
        var playlist = """{"uri":"$uri","itemId":3,"own":false}"""
        Vlc.transport = { page, _, _, _ ->
            if (page == "playlist.json") { reads++; playlist }
            else """{"state":"playing","currentplid":3}"""
        }
        assertTrue(Vlc.status("h", 1, "pw").foreignRelay)
        playlist = "{}"
        repeat(2) { assertTrue(Vlc.status("h", 1, "pw").foreignRelay) }
        assertEquals("the failed playlist replies must actually be read", 3, reads)
        playlist = """{"uri":"$uri","itemId":3}"""
        assertTrue("missing ownership for the same known input cannot revive controls", Vlc.status("h", 1, "pw").foreignRelay)
        playlist = """{"uri":"$uri","itemId":3,"own":true,"title":"Owned movie"}"""
        val recovered = Vlc.status("h", 1, "pw")
        assertEquals(5, reads)
        assertEquals(true, recovered.relayOwned)
        assertEquals("Owned movie", Vlc.displayTitle(recovered))
    }

    @Test fun foreign_ownership_does_not_cross_a_pairing_token_change() {
        val uri = "http://127.0.0.1:8901/m/012345678901234567890123456789ab"
        val pcId = "a".repeat(32)
        val pin = "b".repeat(64)
        var token = "c".repeat(64)
        HelperClient.pairingSource = { PairedCredential.of(pcId, pin, "127.0.0.1", 8901, token) }
        var playlist = """{"uri":"$uri","itemId":3,"own":false}"""
        var reads = 0
        Vlc.transport = { page, _, _, _ ->
            if (page == "playlist.json") { reads++; playlist }
            else """{"state":"playing","currentplid":3}"""
        }
        assertTrue(Vlc.status("h", 1, "pw").foreignRelay)
        token = "d".repeat(64)
        playlist = "{}"
        assertEquals(null, Vlc.status("h", 1, "pw").relayOwned)
        assertEquals(2, reads)
    }

    @Test fun delayed_older_poll_cannot_discard_newer_proven_foreign_item() {
        val olderInPlaylist = java.util.concurrent.CountDownLatch(1)
        val releaseOlder = java.util.concurrent.CountDownLatch(1)
        val olderError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val olderStatus = java.util.concurrent.atomic.AtomicReference<VlcStatus?>()
        val olderUri = "http://127.0.0.1:8901/m/012345678901234567890123456789ab"
        val foreignUri = "http://127.0.0.1:8901/m/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        var newerPlaylist = """{"uri":"$foreignUri","itemId":4,"own":false}"""
        var newerReads = 0
        Vlc.transport = { page, _, _, _ ->
            if (Thread.currentThread().name == "held-old-status-fixture") {
                if (page != "playlist.json") """{"state":"playing","currentplid":3}"""
                else {
                    olderInPlaylist.countDown()
                    assertTrue("fixture never released old poll", releaseOlder.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    """{"uri":"$olderUri","itemId":3,"own":true}"""
                }
            } else if (page == "playlist.json") { newerReads++; newerPlaylist }
            else """{"state":"playing","currentplid":4}"""
        }
        val older = kotlin.concurrent.thread(name = "held-old-status-fixture", isDaemon = true) {
            try { olderStatus.set(Vlc.status("h", 1, "pw")) } catch (t: Throwable) { olderError.set(t) }
        }
        try {
            assertTrue("old poll never reached playlist", olderInPlaylist.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(Vlc.status("h", 1, "pw").foreignRelay)
        } finally {
            releaseOlder.countDown()
            older.join(5_000)
        }
        assertFalse("old poll did not finish", older.isAlive)
        assertEquals(null, olderError.get())
        assertTrue("delayed old response must suppress playback", olderStatus.get()?.suppressPlayback == true)
        newerPlaylist = "{}"
        val missed = Vlc.status("h", 1, "pw")
        assertEquals(2, newerReads)
        assertTrue("an older item must not displace newer foreign evidence", missed.foreignRelay)
    }

}

class UpdaterTest {
    @Test
    fun version_parsing() {
        assertEquals(listOf(1, 0, 0), Updater.parseVersion("v1.0.0"))
        assertEquals(listOf(1, 0, 0), Updater.parseVersion("1.0.0"))
        assertEquals(listOf(2, 14), Updater.parseVersion("V2.14"))
        assertEquals(null, Updater.parseVersion("latest"))
        assertEquals(null, Updater.parseVersion(""))
    }

    @Test
    fun only_android_releases_count() {
        val apk = "https://github.com/MtndaleRedneck/BingeMote/releases/download/android-v1.0.1/BingeMote-Android-1.0.1.apk"
        val appRel = """{"tag_name":"android-v1.0.1","draft":false,"prerelease":false,"body":"- newer app","assets":[{"name":"BingeMote-Android-1.0.1.apk","browser_download_url":"$apk","size":1000}]}"""
        val helperRel = """{"tag_name":"pc-v1.0.2","draft":false,"prerelease":false,"body":"- newer PC","assets":[{"name":"BingeMote-PC-1.0.2.exe","browser_download_url":"https://github.com/MtndaleRedneck/BingeMote/releases/download/pc-v1.0.2/BingeMote-PC-1.0.2.exe","size":1000}]}"""
        // A PC release never prompts the app, even with a higher number.
        assertEquals(null, Updater.parseRelease(helperRel, "1.0.0"))
        // An app release with an APK does.
        val info = Updater.parseRelease(appRel, "1.0.0")
        assertEquals("1.0.1", info?.versionName)
        assertEquals(null, Updater.parseRelease(appRel, "1.0.1"))
    }

    @Test
    fun update_feed_requires_a_digest_for_the_newest_compatible_offer() {
        fun release(version: String, digest: String?) = JSONObject().apply {
            put("tag_name", "android-v$version")
            put("assets", org.json.JSONArray().put(JSONObject().apply {
                put("name", "BingeMote-Android-$version.apk")
                put("browser_download_url", "https://github.com/MtndaleRedneck/BingeMote/releases/download/android-v$version/BingeMote-Android-$version.apk")
                put("size", 1000)
                if (digest != null) put("digest", digest)
            }))
        }.toString()
        val valid = "sha256:" + "a".repeat(64)
        val older = release("1.0.1", valid)
        assertEquals(Updater.CheckOutcome.NoRelease, Updater.classifyFeed("[]", "1.0.0"))
        assertEquals(Updater.CheckOutcome.UpToDate, Updater.classifyFeed("[$older]", "1.0.1"))
        assertTrue(Updater.classifyFeed("[$older]", "1.0.0") is Updater.CheckOutcome.Newer)
        for (missingOrMalformed in listOf(null, "sha256:short")) {
            val latest = release("1.0.2", missingOrMalformed)
            assertEquals(Updater.CheckOutcome.Unavailable, Updater.classifyFeed("[$older,$latest]", "1.0.0"))
        }
    }

    @Test
    fun cached_update_requires_the_exact_offer_digest_and_size() {
        val cached = kotlin.io.path.createTempFile().toFile()
        try {
            cached.writeText("test file")
            val offer = UpdateInfo("1.0.1", emptyList(), "", cached.length(), Updater.sha256(cached))
            assertTrue(Updater.cachedMatchesOffer(cached, offer))
            assertFalse(Updater.cachedMatchesOffer(cached, offer.copy(sha256 = null)))
            assertFalse(Updater.cachedMatchesOffer(cached, offer.copy(size = cached.length() + 1)))
            cached.writeText("next file")
            assertEquals(offer.size, cached.length())
            assertFalse(Updater.cachedMatchesOffer(cached, offer))
        } finally { cached.delete() }
    }

    @Test
    fun display_name_strips_only_known_video_extensions() {
        assertEquals("Avatar The Way Of Water", displayName("Avatar The Way Of Water.mkv"))
        assertEquals("Film.Name.With.Dots", displayName("Film.Name.With.Dots.mp4"))
        assertEquals("notes.txt", displayName("notes.txt"))
        assertEquals("noextension", displayName("noextension"))
        assertEquals(".mkv", displayName(".mkv"))
        assertEquals("UPPER", displayName("UPPER.MKV"))
    }

    @Test
    fun newer_comparison() {
        assertTrue(Updater.isNewer("1.0.1", "1.0.0"))
        assertTrue(Updater.isNewer("2.0", "1.9.9"))
        assertTrue(Updater.isNewer("v1.1", "1.0.9"))
        assertFalse(Updater.isNewer("1.0.0", "1.0.0"))
        assertFalse(Updater.isNewer("1.0.0", "1.0.1"))
        assertFalse(Updater.isNewer("junk", "1.0.0"))
    }

}
