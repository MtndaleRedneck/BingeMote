package com.bingemote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VolumeReadingParseTest {
    @Test fun waitingUpdateComesThrough() {
        val r = HelperClient.parseVolumeReading("""{"volume":42,"mute":false,"updateVersion":"1.13.0"}""")
        assertEquals(42, r.volume)
        assertEquals(false, r.mute)
        assertEquals("1.13.0", r.updateVersion)
    }

    @Test fun noUpdateIsNull() {
        val r = HelperClient.parseVolumeReading("""{"volume":42,"mute":true,"updateVersion":null}""")
        assertNull(r.updateVersion)
    }

    @Test fun anOlderHelperWithoutTheFieldReadsAsNoUpdate() {
        val r = HelperClient.parseVolumeReading("""{"volume":7,"mute":false}""")
        assertEquals(7, r.volume)
        assertNull(r.updateVersion)
    }

    @Test fun aBlankVersionReadsAsNoUpdate() {
        val r = HelperClient.parseVolumeReading("""{"volume":7,"mute":false,"updateVersion":"  "}""")
        assertNull(r.updateVersion)
    }
}
