package com.bingemote

import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PcSettingsControllerTest {
    @Test fun delayedReadbackCannotUndoANewerToggle() {
        TlsFixture().use { fixture ->
            val record = fixture.credential()
            var generation = 1L
            val controller = PcSettingsController({ generation }, { record to generation },
                read = { JSONObject().put("keepAwake", false) })
            val ticket = controller.beginRead()
            val reply = controller.fetch(ticket)
            assertFalse(reply!!.getBoolean("keepAwake"))
            assertTrue(controller.shouldApply(ticket))
            controller.beginWrite(PcSettingsController.Flag.KEEP_AWAKE, true)
            assertFalse(controller.shouldApply(ticket))
            val fresh = controller.beginRead()
            generation++
            assertFalse(controller.shouldApply(fresh))
            assertNull(controller.fetch(fresh))
        }
    }

    @Test fun deferredWriteDoesNotReachAReplacementPairing() {
        TlsFixture().use { fixture ->
            val record = fixture.credential()
            val replacement = PairedCredential.of(PairedCredential.newPcId(), record.pinHex, record.host, record.port, record.token)!!
            var generation = 1L
            var current = record
            val originalSource = HelperClient.pairingSource
            HelperClient.pairingSource = { current }
            try {
                val controller = PcSettingsController({ generation }, { current to generation })
                val late = controller.beginWrite(PcSettingsController.Flag.VOLUME_OSD, false)
                generation++
                current = replacement
                controller.send(late)
                assertEquals(0, fixture.server.requestCount)
                fixture.server.enqueue(MockResponse().setBody("{}"))
                controller.send(controller.beginWrite(PcSettingsController.Flag.VOLUME_OSD, true))
                val request = fixture.server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)!!
                assertEquals("/config", request.path)
                assertTrue(JSONObject(request.body.readUtf8()).getBoolean("volumeOsd"))
            } finally { HelperClient.pairingSource = originalSource }
        }
    }
}
