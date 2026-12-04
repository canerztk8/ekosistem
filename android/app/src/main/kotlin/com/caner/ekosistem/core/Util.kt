package com.caner.ekosistem.core

import java.security.MessageDigest
import java.security.SecureRandom

object Util {
    private val HEX = "0123456789abcdef".toCharArray()
    private val random = SecureRandom()
    private val BAD_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}\u202A-\u202E\u2066-\u2069\u200B-\u200F\uFEFF]")
    private const val MAX_NAME_CHARS = 255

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

    /** Karşı taraftan gelen adı dosya adı olarak güvenli hale getirir; en fazla 255 Unicode karakter. */
    fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(BAD_CHARS, "_").trim().trim('.', ' ')
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "file"
        val count = cleaned.codePointCount(0, cleaned.length)
        if (count <= MAX_NAME_CHARS) return cleaned
        // Kod noktası sınırında kesilir; emoji yarısı kalmaz.
        return cleaned.substring(0, cleaned.offsetByCodePoints(0, MAX_NAME_CHARS))
    }

    fun nowMillis(): Long = System.currentTimeMillis()

    private val WHITESPACE = Regex("[\\s\\p{Z}]")

    /**
     * Metindeki ilk web bağlantısı. Yalnızca `http(s)://` ile başlayan adresler sayılır; cümle içine
     * yazılmış bağlantının başındaki parantez ve sonundaki noktalama ayıklanır. Windows'taki
     * `first_link` ile aynı kuraldadır.
     */
    fun firstLink(text: String): String? = text
        .split(WHITESPACE)
        .asSequence()
        .map { raw ->
            raw.trimStart('(', '<').trimEnd { c -> c in ".,;:!?\"'>]" || (c == ')' && !raw.contains('(')) }
        }
        .firstOrNull { isHttpLink(it) }

    private fun isHttpLink(s: String): Boolean {
        val lower = s.lowercase()
        val rest = when {
            lower.startsWith("https://") -> lower.substring(8)
            lower.startsWith("http://") -> lower.substring(7)
            else -> return false
        }
        return rest.isNotEmpty() && !rest.startsWith('/') && s.length <= 2048 &&
            s.none { it.isISOControl() || it == '"' || it == '<' || it == '>' || it == '`' || it == '\\' }
    }
}
