package com.bingemote

import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** What the phone shows when the PC cannot start a phone stream (VLC closed on the PC). */
class StreamStartErrorTest {
    private fun playAgainst(resp: MockResponse): Exception? {
        TlsFixture().use { fx ->
            val undo = fx.install()
            try {
                fx.server.enqueue(resp)
                HelperClient.playStream("https://192.168.1.5:9000/m/x", "ab".repeat(32), emptyList(), "Movie.mkv")
                return null
            } catch (e: Exception) { return e } finally { undo() }
        }
    }

    @Test fun oldPcWithVlcClosedGetsAnUpdateMessage() {
        val e = playAgainst(MockResponse().setResponseCode(502).setBody("{\"error\":\"vlc unreachable\"}"))
        assertTrue(e is Vlc.PcStreamError)
        val shown = plainPlayerError(e!!, "Couldn't start the stream.")
        assertTrue(shown, shown.contains("Open VLC on the PC") && shown.contains("update BingeMote"))
    }

    @Test fun newPcReasonIsShownAsIs() {
        val e = playAgainst(MockResponse().setResponseCode(500).setBody("{\"code\":404,\"error\":\"vlc not found\",\"detail\":\"VLC does not seem to be installed on this PC (looked in the usual places).\"}"))
        assertEquals("VLC does not seem to be installed on this PC (looked in the usual places).", plainPlayerError(e!!, "Couldn't start the stream."))
    }

    @Test fun vlcOpenedButSlowReasonIsShown() {
        val e = playAgainst(MockResponse().setResponseCode(500).setBody("{\"code\":504,\"error\":\"vlc not ready\",\"detail\":\"VLC opened but did not answer in time. Try again.\"}"))
        assertEquals("VLC opened but did not answer in time. Try again.", plainPlayerError(e!!, "Couldn't start the stream."))
    }

    @Test fun brokenStoreOnCurrentPcIsNotCalledAnOldPc() {
        val e = playAgainst(MockResponse().setResponseCode(503).setBody("{\"error\":\"store broken\"}"))
        assertTrue(e != null && e !is Vlc.PcStreamError)
    }

    @Test fun plain503FromAnOlderPcGetsTheUpdateMessage() {
        val e = playAgainst(MockResponse().setResponseCode(503).setBody("{}"))
        assertTrue(e is Vlc.PcStreamError)
    }

    @Test fun successStillReturnsTheBody() {
        val e = playAgainst(MockResponse().setResponseCode(200).setBody("{}"))
        assertEquals(null, e)
    }
}
