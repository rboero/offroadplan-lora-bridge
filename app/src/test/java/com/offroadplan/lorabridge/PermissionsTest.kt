package com.offroadplan.lorabridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionsTest {
    private val scan = "android.permission.BLUETOOTH_SCAN"
    private val connect = "android.permission.BLUETOOTH_CONNECT"
    private val notifications = "android.permission.POST_NOTIFICATIONS"

    @Test fun the_set_follows_the_android_version() {
        assertEquals(emptyList<String>(), Permissions.wanted(30))
        assertEquals(listOf(scan, connect), Permissions.wanted(32))
        assertEquals(listOf(scan, connect, notifications), Permissions.wanted(33))
        assertEquals(listOf(scan, connect, notifications), Permissions.wanted(37))
    }

    @Test fun only_what_is_not_granted_is_asked() {
        assertEquals(listOf(notifications), Permissions.missing(36) { it != notifications })
        assertTrue(Permissions.missing(36) { true }.isEmpty())
    }

    @Test fun settings_open_when_nothing_answered_or_the_request_cannot_be_asked_again() {
        val left = listOf(scan, connect)
        assertTrue("no answer at all", Permissions.needsSettings(true, left) { true })
        assertTrue("refused for good: no rationale for any", Permissions.needsSettings(false, left) { false })
        assertFalse("refused once: the dialog can come again", Permissions.needsSettings(false, left) { it == scan })
        assertFalse("nothing left", Permissions.needsSettings(true, emptyList()) { false })
    }

    @Test fun the_screen_says_what_is_missing() {
        assertEquals("Nearby devices: allowed\nNotifications: NOT allowed", Permissions.summary(36) { it != notifications })
        assertEquals("Nearby devices: NOT allowed\nNotifications: NOT allowed", Permissions.summary(37) { false })
        assertTrue(Permissions.summary(30) { false }.startsWith("Permissions: nothing"))
    }
}
