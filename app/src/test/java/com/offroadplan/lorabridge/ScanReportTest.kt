package com.offroadplan.lorabridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanReportTest {
    @Test fun anAndroidErrorIsNamedOnTheScreen() {
        val text = ScanReport(0, emptyList(), error = 6).describe("10:00:00")
        assertTrue(text, text.startsWith("Last scan 10:00:00: failed, scanning too frequently (6). no node by service"))
    }

    @Test fun aFallbackThatSawNothingSaysSo_andOneThatSawNamesListsThem() {
        assertEquals("Last scan 1: no node by service; by name: nothing at all; none paired or connected at system level.", ScanReport(0, emptyList(), fallbackRan = true).describe("1"))
        assertEquals("Last scan 1: no node by service; by name: Meshtastic 5cd0, (no name); none paired or connected at system level.", ScanReport(0, emptyList(), listOf("Meshtastic 5cd0", "(no name)"), true).describe("1"))
    }

    @Test fun aNodeFoundByServiceIsListed() {
        assertEquals("Last scan 1: nodes by service: Meshtastic 5cd0; none paired or connected at system level.", ScanReport(0, listOf("Meshtastic 5cd0")).describe("1"))
    }

    @Test fun aNodeTheSystemAlreadyHoldsIsListedWithItsAddress() {
        val text = ScanReport(0, emptyList(), known = listOf("Meshtastic 5cd0 FC:EA:B6:AF:5C:D0")).describe("1")
        assertTrue(text, text.endsWith("paired or connected: Meshtastic 5cd0 FC:EA:B6:AF:5C:D0."))
    }

    @Test fun onlyMeshtasticNamesLookLikeNodes() {
        assertTrue(ScanReport.looksLikeNode("Meshtastic 5cd0"))
        assertFalse(ScanReport.looksLikeNode("Galaxy Buds"))
        assertFalse(ScanReport.looksLikeNode(null))
    }

    @Test fun ourOwnCodesAreNamed() {
        assertTrue(ScanReport.errorName(100).contains("Bluetooth is off"))
        assertTrue(ScanReport.errorName(101).contains("permission"))
    }
}
