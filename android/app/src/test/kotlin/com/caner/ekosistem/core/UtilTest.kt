package com.caner.ekosistem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class UtilTest {
    @Test
    fun pinIsSixDigits() {
        repeat(100) { pin ->
            assertTrue(Util.newPin().matches(Regex("\\d{6}")))
            assertEquals(6, Util.newPin().length)
        }
    }

    @Test
    fun sanitizesFileNames() {
        assertEquals("a_b__c.txt", Util.sanitizeFileName("a:b?*c.txt"))
        assertEquals("file", Util.sanitizeFileName("  ..  "))
        assertEquals("klasor_ad", Util.sanitizeFileName("klasor\\ad"))
        assertEquals(200, Util.sanitizeFileName("x".repeat(500)).length)
    }

    @Test
    fun udpHelloRoundTrip() {
        val hello = UdpHello("id-1", "Telefon", "android", 43110, reply = true)
        val bytes = hello.encode()
        assertEquals(hello, UdpHello.decode(bytes, bytes.size))
        assertNull(UdpHello.decode("<html>".toByteArray(), 5))
        assertNull(UdpHello.decode(UdpHello("", "x", "android", 1, false).encode(), 40))
    }

    @Test
    fun ipv6HostsAreBracketedForUrls() {
        assertEquals("192.168.1.20", Sender.hostForUrl(java.net.InetAddress.getByName("192.168.1.20")))
        val v6 = java.net.InetAddress.getByName("fe80::1%1") as java.net.Inet6Address
        val bracketed = Sender.hostForUrl(v6)
        assertTrue(bracketed, bracketed.startsWith("[") && bracketed.endsWith("]") && '%' !in bracketed)
    }

    @Test
    fun peerAliasOverridesReportedName() {
        val peer = Peer("id", "DESKTOP-ABC", "windows", "fp", "secret", 1L)
        assertEquals("DESKTOP-ABC", peer.displayName)
        assertEquals("Ev bilgisayari", peer.copy(alias = " Ev bilgisayari ").displayName)
        assertEquals("DESKTOP-ABC", peer.copy(alias = "   ").displayName)
    }

    @Test
    fun hexIsLowerAndStable() {
        assertEquals("00ff10", Util.hex(byteArrayOf(0, -1, 16)))
        assertEquals(64, Util.randomSecret().length)
    }
}

class IdentityTest {
    @Test
    fun persistsAcrossLoads() {
        val dir = Files.createTempDirectory("eks-identity").toFile()
        val first = Identity.loadOrCreate(dir, "Telefon")
        val second = Identity.loadOrCreate(dir, "Telefon")
        assertEquals(first.id, second.id)
        assertEquals(first.fingerprint, second.fingerprint)
        assertEquals(64, first.fingerprint.length)
        assertTrue(first.fingerprint.matches(Regex("[0-9a-f]{64}")))
        assertTrue(dir.resolve("identity.p12").exists())
    }
}
