package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class VlcPollHealthTest {
    @Test fun contributesToFallbackBeforeNoticeAndDoesNotMaskPairAgain() {
        assertEquals(HelperPollMiss(1, 0, false, false), helperPollMiss(0, 0, false, false, 1000))
        assertEquals(HelperPollMiss(2, 2000, true, false), helperPollMiss(1, 0, false, false, 2000))
        assertFalse(helperPollMiss(2, 2000, true, false, 6999).showNotice)
        assertTrue(helperPollMiss(2, 2000, true, false, 7000).showNotice)
        assertFalse(helperPollMiss(2, 2000, true, true, 7000).showNotice)
    }
}
