package com.caner.ekosistem.core

import java.security.MessageDigest
import java.security.SecureRandom

object Util {
    private val HEX = "0123456789abcdef".toCharArray()
    private val random = SecureRandom()
    private val BAD_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

    fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return out.toString()
    }

    fun sha256Hex(data: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(data))

    fun newPin(): String {
        val n = random.nextInt(1_000_000)
        val s = n.toString()
        return "0".repeat(6 - s.length) + s
    }

    fun randomSecret(): String = hex(ByteArray(32).also { random.nextBytes(it) })

    /** Karşı taraftan gelen adı dosya adı olarak güvenli hale getirir. */
    fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(BAD_CHARS, "_").trim().trim('.', ' ')
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "dosya" else cleaned.take(200)
    }

    fun nowMillis(): Long = System.currentTimeMillis()
}
