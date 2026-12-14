package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class MouseButtonOwnersTest {
    @Test fun releaseNeverRecapturesTheCurrentlySelectedOwner() {
        val events = mutableListOf<String>()
        val owners = MouseButtonOwners()
        val epoch = owners.epoch()
        fun target(label: String): (String, Boolean) -> Boolean = { button, down -> events.add("$label:$button:$down"); true }
        owners.send(epoch, "left", true) { target("first") }
        owners.send(epoch, "left", false) { error("a release must not capture") }
        owners.send(epoch, "right", true) { target("first") }
        val retired = owners.invalidate()
        owners.send(epoch, "right", false) { error("obsolete release must not capture") }
        owners.releaseBefore(retired)
        owners.send(retired, "right", true) { target("second") }
        owners.releaseBefore(retired)
        owners.send(retired, "right", false) { error("a release must not capture") }
        assertEquals(listOf("first:left:true", "first:left:false", "first:right:true", "first:right:false", "second:right:true", "second:right:false"), events)
    }

    @Test fun droppedPressDoesNotCreateARelease() {
        val owners = MouseButtonOwners()
        owners.send(owners.epoch(), "left", true) { { _, down -> assertTrue(down); false } }
        owners.releaseBefore(owners.invalidate())
    }

    @Test fun failedReleaseCanBeRetriedOnlyToItsOriginalOwner() {
        val owners = MouseButtonOwners()
        val epoch = owners.epoch()
        val sent = mutableListOf<Boolean>()
        owners.send(epoch, "left", true) {
            { _, down -> sent.add(down); down || sent.size == 3 }
        }
        owners.send(epoch, "left", false) { error("never recapture on release") }
        owners.send(epoch, "left", true) { error("do not overwrite a still-held owner") }
        owners.send(epoch, "left", false) { error("never recapture on release") }
        assertEquals(listOf(true, false, false), sent)
    }
}
