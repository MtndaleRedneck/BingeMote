package com.bingemote

import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class HelperIdentityTest {
    @Test fun helperPortsAndDiscoveryIdentityStayProductSpecific() {
        assertEquals(8490, HelperClient.DEFAULT_PORT)
        assertEquals(8489, HelperClient.DISCOVERY_PORT)
        assertEquals("BINGEMOTE_HERE_V1", HelperClient.REPLY_MAGIC)
    }

    @Test fun helperSendsOnlyItsOwnHeader() {
        TlsFixture().use { fixture ->
            val restore = fixture.install()
            try {
                fixture.server.enqueue(MockResponse().setBody("{}"))
                HelperClient.configHeld(fixture.credential())
                val request = fixture.server.takeRequest(3, TimeUnit.SECONDS)!!
                assertEquals(fixture.token, request.getHeader("X-BingeMote-Token"))
                assertNull(request.getHeader("X-Zephyr-VLC-Remote-Token"))
            } finally { restore() }
        }
    }
}
