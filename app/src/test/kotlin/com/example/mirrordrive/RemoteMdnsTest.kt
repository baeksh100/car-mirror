package com.example.mirrordrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteMdnsTest {
    @Test fun signatureIgnoresOrderAndDuplicates() {
        assertEquals(netSignature(listOf("wlan0=b", "wlan0=a")), netSignature(listOf("wlan0=a", "wlan0=b", "wlan0=a")))
    }

    @Test fun newDriveChangesSignatureEvenWithSameLinkLocal() {
        val day1 = netSignature(listOf("wlan0=fe80::1%wlan0", "wlan0=2001:db8::10"))
        val day2 = netSignature(listOf("wlan0=fe80::1%wlan0", "wlan0=2001:db8::20"))
        assertNotEquals(day1, day2)
    }

    @Test fun restartRules() {
        assertNull(needsRestart(netChanged = true, addrsChanged = true, ageMs = 0, running = false))
        assertEquals("network", needsRestart(true, false, 0, true))
        assertEquals("addresses", needsRestart(false, true, 0, true))
        assertEquals("age", needsRestart(false, false, RemoteMdns.MAX_AGE_MS, true))
        assertNull(needsRestart(false, false, 1000, true))
    }
}
