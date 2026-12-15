package com.bingemote

import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class VlcItemProtocolTest {
    private val stamp = "a".repeat(64)
    private fun sample(stamp: String? = this.stamp) = VlcStatus("playing", "Synthetic", 5, 50, 128, false, emptyList(), tapStamp = stamp)

    @Test fun pauseTargetsTheNewRouteWithCapturedStampAndIntent() = withPc { fx ->
        fx.server.enqueue(MockResponse().setBody("{}"))
        Vlc.sendItemCommand(fx.credential(), sample(), "command=pl_pause", "pause")
        val req = fx.server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/vlc/item-control", req.path)
        val actual = JSONObject(req.body.readUtf8())
        assertEquals(stamp, actual.getString("tapStamp"))
        assertEquals("pause", actual.getString("pauseIntent"))
    }

    @Test fun oldHelperLacksNewRouteAndDoesNotGetLegacyMutationFallback() = withPc { fx ->
        fx.server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
        val failure = runCatching { Vlc.sendItemCommand(fx.credential(), sample(), "command=pl_pause", "resume") }.exceptionOrNull()
        assertTrue(failure is Vlc.Unreachable)
        assertEquals("Update the PC helper to use playback controls.", failure?.message)
        assertEquals("/vlc/item-control", fx.server.takeRequest(2, TimeUnit.SECONDS)?.path)
        assertEquals(1, fx.server.requestCount)
        assertNull(fx.server.takeRequest(150, TimeUnit.MILLISECONDS))
    }

    @Test fun missingStampNeverMakesAnHttpMutation() = withPc { fx ->
        val failure = runCatching { Vlc.sendItemCommand(fx.credential(), sample(null), "command=seek&val=19") }.exceptionOrNull()
        assertTrue(failure is Vlc.Unreachable)
        assertEquals(0, fx.server.requestCount)
    }

    @Test fun bothSubtitleRoutesKeepTheOriginalStamp() = withPc { fx ->
        repeat(2) { fx.server.enqueue(MockResponse().setBody("{\"ok\":true}")) }
        val record = fx.credential()
        assertTrue(HelperClient.selectSubtitle(record.host, record.port, record.token, 2, "m", record, stamp))
        assertTrue(HelperClient.loadSubtitle(record.host, record.port, record.token, "m", "x", record, stamp))
        for (route in listOf("/subtitles/select-item", "/subtitles/load-item")) {
            val req = fx.server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(route, req.path)
            assertEquals(stamp, JSONObject(req.body.readUtf8()).getString("tapStamp"))
        }
    }

    @Test fun subtitleNoSendAndPartialResultsRemainDistinctWithoutRetry() = withPc { fx ->
        val record = fx.credential()
        for ((code, partial) in listOf(422 to false, 503 to false, 503 to true)) {
            fx.server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":"fixture","unknown":false,"partial":$partial}"""))
            val result = runCatching { HelperClient.loadSubtitle(record.host, record.port, record.token,
                "m", "x", record, stamp) }.exceptionOrNull() as HelperClient.SubtitleRejected
            assertEquals(code, result.status)
            assertEquals(partial, result.partial)
            assertEquals("/subtitles/load-item", fx.server.takeRequest(2, TimeUnit.SECONDS)?.path)
        }
        assertEquals(3, fx.server.requestCount)
    }

    private fun withPc(block: (TlsFixture) -> Unit) = TlsFixture().use { fixture ->
        val restore = fixture.install()
        try { block(fixture) } finally { restore() }
    }
}
