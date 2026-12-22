package com.caner.ekosistem.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

class DevicesTest {
    private var clock = 1_000_000L
    private val table = DeviceTable { clock }
    private val peer = Peer("p", "Bilgisayar", "windows", "ab".repeat(32), "sir", 1L)

    private fun at(ip: String, port: Int = 43110) = Endpoint(InetAddress.getByName(ip), port)

    private fun seen(vararg at: Endpoint, viaMdns: Boolean = false) = table.seen("p", "Bilgisayar", "windows", at.toList(), viaMdns)

    @Test
    fun mdnsDeviceStaysOnlineWithoutRepeatedEvents() {
        assertTrue(seen(at("192.168.1.5"), viaMdns = true))
        // UDP görülmesi mDNS kaydını gölgelemez.
        assertFalse(seen(at("192.168.1.5")))
        clock += DeviceTable.ONLINE_WINDOW_MS * 2
        assertTrue(table.isOnline("p"))
        assertTrue(table.lost("p"))
        assertFalse(table.isOnline("p"))
        assertEquals("adres hatırlanmalı", 1, table.candidates("p").size)
    }

    @Test
    fun udpDeviceExpires() {
        seen(at("192.168.1.5"))
        assertTrue(table.isOnline("p"))
        clock += DeviceTable.ONLINE_WINDOW_MS
        assertFalse(table.isOnline("p"))
        assertTrue("yeniden görülünce liste yenilenmeli", seen(at("192.168.1.5")))
    }

    @Test
    fun addressesAreMergedAndRanked() {
        seen(at("169.254.3.4"), at("100.80.1.1"), at("fe80::1"), viaMdns = true)
        seen(at("192.168.1.5", 43111))
        table.hint("p", at("192.168.1.5", 43111))
        val c = table.candidates("p")
        assertEquals(at("192.168.1.5", 43111), c.first())
        assertEquals(at("100.80.1.1"), c[1])
        assertEquals(4, c.size)
    }

    @Test
    fun hintDoesNotMakeADeviceOnline() {
        table.hint("p", at("192.168.1.5"))
        assertFalse(table.isOnline("p"))
        assertEquals(1, table.candidates("p").size)
    }

    @Test
    fun listShowsOfflinePairedDevicesAndOnlineStrangers() {
        table.seen("yabanci", "Ayşe", "android", listOf(at("192.168.1.9")), viaMdns = false)
        val list = table.list(listOf(peer.copy(alias = "Ofis"))) { it == "p" }
        assertEquals(listOf("Ofis", "Ayşe"), list.map { it.name })
        assertTrue(list[0].paired && list[0].needsPairing && !list[0].online && !list[0].ready)
        assertNull(list[0].address)
        assertFalse(list[1].paired)
        clock += DeviceTable.ONLINE_WINDOW_MS
        assertEquals(1, table.list(listOf(peer)) { false }.size)
    }

    @Test
    fun parsesAddresses() {
        assertEquals("192.168.1.20" to 43110, Endpoint.parse(" 192.168.1.20 "))
        assertEquals("192.168.1.20" to 5000, Endpoint.parse("192.168.1.20:5000"))
        assertEquals("fe80::1" to 43110, Endpoint.parse("fe80::1"))
        assertEquals("fe80::1" to 5000, Endpoint.parse("[fe80::1]:5000"))
        for (bad in listOf("", " ", ":43110", "a:b", "1.2.3.4:0", "1.2.3.4:70000", "[::1", "[::1]x", "a b")) {
            assertNull(bad, Endpoint.parse(bad))
        }
        assertEquals("fe80::1" to 5000, Endpoint.parse(Endpoint.format("fe80::1", 5000)))
        val v6 = at("2001:db8::1", 5000)
        assertEquals(v6.host, InetAddress.getByName(Endpoint.parse(v6.toString())!!.first))
    }

    @Test
    fun missingAliasIsNotReadAsText() {
        assertNull(Peer.fromJson(peer.toJson())!!.alias)
        // Önceki sürüm, Android'in JSON null için döndürdüğü "null" metnini geri yazmış olabilir.
        assertNull(Peer.fromJson(JSONObject(peer.toJson().toString()).put("alias", "null"))!!.alias)
        assertEquals("Ofis", Peer.fromJson(peer.copy(alias = "Ofis").toJson())!!.alias)
    }

    @Test
    fun aliasSurvivesPairingAgain() {
        val dir = tempDir()
        val store = PeerStore.load(dir)
        store.add(peer)
        store.rename("p", "Ofis")
        assertEquals("Ofis", store.add(peer.copy(secret = "yeni")).displayName)
        val loaded = PeerStore.load(dir)
        assertEquals("Ofis", loaded.get("p")!!.displayName)
        assertEquals("yeni", loaded.remove("p")!!.secret)
        assertNull(loaded.remove("p"))
        assertTrue(File(dir, "peers.json").readText().contains("\"peers\": []"))
    }

    @Test
    fun totalSizeDoesNotOverflow() {
        assertEquals(6L, Protocol.totalSize(listOf(1, 2, 3)))
        assertEquals(Long.MAX_VALUE, Protocol.totalSize(listOf(Long.MAX_VALUE, 5, 7)))
    }
}
