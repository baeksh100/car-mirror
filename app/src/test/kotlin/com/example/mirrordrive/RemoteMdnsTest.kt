package com.example.mirrordrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress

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

    private fun v6(s: String) = InetAddress.getByName(s) as Inet6Address

    @Test fun announcesStableGlobalAddressInsteadOfLinkLocal() {
        val ll = v6("fe80::2082:6aff:fea8:4d63")
        val temp = v6("2001:e60:ce34:1fcd:1111:2222:3333:4444")
        val stable = v6("2001:e60:ce34:1fcd:2082:6aff:fea8:4d63")
        assertEquals(stable, pickGlobalV6(ll, listOf(ll, temp, stable)))
        assertEquals(temp, pickGlobalV6(ll, listOf(ll, temp)))
        assertNull(pickGlobalV6(ll, listOf(ll)))
    }
}
