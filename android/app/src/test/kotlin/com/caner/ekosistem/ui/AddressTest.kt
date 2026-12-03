package com.caner.ekosistem.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AddressTest {
    @Test
    fun parsesIpv4WithAndWithoutPort() {
        assertEquals("192.168.1.20" to 43110, parseAddress("192.168.1.20:43110"))
        assertEquals("192.168.1.20" to 43110, parseAddress(" 192.168.1.20 "))
        assertNull(parseAddress("192.168.1.20:0"))
        assertNull(parseAddress("192.168.1.20:70000"))
        assertNull(parseAddress(""))
    }

    @Test
    fun parsesBracketedIpv6() {
        assertEquals("fe80::1" to 43110, parseAddress("[fe80::1]:43110"))
        assertEquals("fe80::1" to 43110, parseAddress("[fe80::1]"))
        assertNull(parseAddress("[fe80::1"))
    }
}
