package com.bingemote

import com.bingemote.stream.StreamCoordinator
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class HelperMovieBindingTest {
    @Test fun sameEndpointAndTokenDoNotSubstituteADifferentRecord() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                val stored = fixture.credential()
                val held = PairedCredential.of(PairedCredential.newPcId(), stored.pinHex,
                    stored.host, stored.port, stored.token)!!
                fixture.server.enqueue(MockResponse().setBody("{}"))
                assertThrows(HelperClient.NotPairedSecurely::class.java) {
                    HelperClient.playMovie(stored.host, stored.port, stored.token, "movie.mkv", 8080,
                        "fixture-password", false, expectedRecord = held)
                }
                assertEquals(0, fixture.server.requestCount)
                HelperClient.playMovie(stored.host, stored.port, stored.token, "movie.mkv", 8080,
                    "fixture-password", false, expectedRecord = stored)
                assertEquals(1, fixture.server.requestCount)
            } finally { restore() }
        }
    }
    @Test fun statusAndVolumeRequireTheHeldRecord() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                val stored = fixture.credential()
                val held = PairedCredential.of(PairedCredential.newPcId(), stored.pinHex,
                    stored.host, stored.port, stored.token)!!
                fixture.server.enqueue(MockResponse().setBody("""{"state":"stopped"}"""))
                assertThrows(Vlc.Unreachable::class.java) { Vlc.statusHeld(held) }
                assertThrows(HelperClient.NotPairedSecurely::class.java) {
                    HelperClient.volumeGet(held.host, held.port, held.token, expectedRecord = held)
                }
                assertEquals(0, fixture.server.requestCount)
                assertEquals("stopped", Vlc.statusHeld(stored).state)
                assertEquals(1, fixture.server.requestCount)
            } finally { restore(); Vlc.resetPlaylistStateForTests() }
        }
    }

    @Test fun vlcWatchdogKeysOffTheAuthenticatedHelperRecord() {
        TlsFixture().use { fixture ->
            val stored = fixture.credential()
            val sameRecord = PairedCredential.decode(stored.encode())!!
            val newIdentity = PairedCredential.of(PairedCredential.newPcId(), stored.pinHex,
                stored.host, stored.port, stored.token)!!
            assertEquals(2, setOf(VlcStreamReceiver(stored), VlcStreamReceiver(sameRecord), VlcStreamReceiver(newIdentity)).size)
        }
    }

    @Test fun productVlcHandoffRegistersAfterAdmissionEvenWhenResponseIsLost() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            val record = fixture.credential()
            val phonePin = { "12".repeat(32) }
            val target = bingemoteVlcTarget(record, phonePin)
            val prior = StreamCoordinator.servedTarget
            try {
                fixture.server.enqueue(MockResponse().setResponseCode(504))
                var admitted = 0
                assertThrows(Vlc.ConnectTimeout::class.java) {
                    StreamTarget.play(target, "https://127.0.0.1/demo", emptyList()) {
                        admitted++
                        assertEquals(0, fixture.server.requestCount)
                    }
                }
                assertEquals(1, admitted)
                assertEquals(1, fixture.server.requestCount)
                assertTrue(StreamCoordinator.servedReceivers.contains(target))
                fixture.server.enqueue(MockResponse().setBody("""{"state":"stopped"}"""))
                assertEquals("stopped", target.state())
            } finally {
                StreamCoordinator.servedReceivers.remove(target)
                StreamCoordinator.servedTarget = prior
                restore()
            }
        }
    }

    @Test fun sharedMovieRequestDistinguishesWakeResumeAndStart() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                val target = VlcMovieRequest.Target(fixture.credential(), 8180, "fixture-password")
                fixture.server.enqueue(MockResponse().setBody("""{"woke":true,"ask":{"position":4}}"""))
                assertEquals(VlcMovieRequest.Outcome.Woke, VlcMovieRequest.play(target, "movie.mkv", null))
                fixture.server.enqueue(MockResponse().setBody("""{"ask":{"position":4,"length":20}}"""))
                assertEquals(VlcMovieRequest.Outcome.Resume(4, 20), VlcMovieRequest.play(target, "movie.mkv", null))
                fixture.server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                assertEquals(VlcMovieRequest.Outcome.Started, VlcMovieRequest.play(target, "movie.mkv", false))
                repeat(2) { assertEquals("/movies/play", fixture.server.takeRequest().path) }
                val post = org.json.JSONObject(fixture.server.takeRequest().body.readUtf8())
                assertFalse(post.getBoolean("resume"))
                assertEquals(8180, post.getInt("httpPort"))
            } finally { restore() }
        }
    }

    @Test fun subtitleFolderChecksTheHeldIdentityAndClassifiesTheReply() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                val stored = fixture.credential()
                val previous = PairedCredential.of(PairedCredential.newPcId(), stored.pinHex,
                    stored.host, stored.port, stored.token)!!
                assertEquals(VlcSubtitleRefresh(null, null), readVlcSubtitleFolder(previous))
                assertEquals(0, fixture.server.requestCount)
                fixture.server.enqueue(MockResponse().setBody("""{"mediaId":"movie","files":[],"truncated":true}"""))
                val result = readVlcSubtitleFolder(stored)
                assertEquals("movie", result.folder?.mediaId)
                assertEquals("This folder is large. Only some subtitle files are shown.", result.error)
                assertEquals("/subtitles/list", fixture.server.takeRequest().path)
                fixture.server.enqueue(MockResponse().setResponseCode(404))
                assertEquals(VlcSubtitleRefresh(null, null), readVlcSubtitleFolder(stored))
            } finally { restore() }
        }
    }

    @Test fun subtitleWritesAndExistingRelayFallbackUseOneHeldRecord() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                val stored = fixture.credential()
                val other = PairedCredential.of(PairedCredential.newPcId(), stored.pinHex,
                    stored.host, stored.port, stored.token)!!
                val (h, port, t) = Triple(stored.host, stored.port, stored.token)
                assertThrows(HelperClient.NotPairedSecurely::class.java) {
                    HelperClient.loadSubtitle(h, port, t, "movie", "sidecar", other)
                }
                assertThrows(HelperClient.NotPairedSecurely::class.java) {
                    HelperClient.selectSubtitle(h, port, t, 3, "movie", other)
                }
                assertThrows(Vlc.Unreachable::class.java) { Vlc.setSubtitleTrackHeld(other, 3) }
                assertEquals(0, fixture.server.requestCount)
                fixture.server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                assertTrue(HelperClient.loadSubtitle(h, port, t, "movie", "sidecar", stored))
                assertEquals("/subtitles/load", fixture.server.takeRequest().path)
                fixture.server.enqueue(MockResponse().setResponseCode(404))
                assertFalse(HelperClient.selectSubtitle(h, port, t, 3, "movie", stored))
                assertEquals("/subtitles/select", fixture.server.takeRequest().path)
                fixture.server.enqueue(MockResponse().setBody("{}"))
                Vlc.setSubtitleTrackHeld(stored, 3)
                val req = fixture.server.takeRequest()
                assertEquals("/vlc/relay", req.path)
                assertEquals("command=subtitle_track&val=3", org.json.JSONObject(req.body.readUtf8()).getString("query"))
            } finally { restore() }
        }
    }

    @Test fun closedVlcFollowUpPingsOnlyTheHeldHelper() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                val stored = fixture.credential()
                val other = PairedCredential.of(PairedCredential.newPcId(), stored.pinHex,
                    stored.host, stored.port, stored.token)!!
                assertFalse(heldHelperAnswers(other))
                assertEquals(0, fixture.server.requestCount)
                fixture.server.enqueue(MockResponse().setResponseCode(503))
                fixture.server.enqueue(MockResponse().setBody("{}"))
                assertTrue(heldHelperAnswers(stored))
                repeat(2) { assertEquals("/ping", fixture.server.takeRequest().path) }
            } finally { restore() }
        }
    }

    @Test fun moviePlayFailureKeepsTypedWordingAndHidesRawErrors() {
        assertEquals("The PC rejected the pairing token.", moviePlayFailure(HelperClient.BadToken("The PC rejected the pairing token.")))
        assertEquals("The PC did not answer.", moviePlayFailure(HelperClient.ConnectTimeout("The PC did not answer.")))
        assertEquals("The PC could not start the movie.", moviePlayFailure(IllegalArgumentException("raw parser detail")))
    }

}
