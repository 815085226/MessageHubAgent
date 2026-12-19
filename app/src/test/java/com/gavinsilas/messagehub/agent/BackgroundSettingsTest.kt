package com.gavinsilas.messagehub.agent

import org.junit.Assert.*
import org.junit.Test

class BackgroundSettingsTest {
    @Test fun regularSyncIsDueAtFiveMinutes() {
        assertEquals(300000L, nextSyncDelay(0, 0))
        assertEquals(1L, nextSyncDelay(0, 299999))
        assertEquals(0L, nextSyncDelay(0, 300000))
        assertEquals(0L, nextSyncDelay(0, 900000))
    }

    @Test fun recentFullSyncPostponesTimer() {
        assertEquals(290000L, nextSyncDelay(290000, 300000))
        assertEquals(300000L, nextSyncDelay(310000, 300000))
    }

    @Test fun vendorSettingsAreSpecificToPageAndBrand() {
        assertTrue(vendorPages("OPPO", BackgroundPage.Startup).isNotEmpty())
        assertTrue(vendorPages("OPPO", BackgroundPage.Power).isEmpty())
        assertTrue(vendorPages("VILLAON", BackgroundPage.Startup).isEmpty())
        assertTrue(vendorPages("vivo", BackgroundPage.Power).single().startsWith("com.vivo.abe/"))
    }
}
