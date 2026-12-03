package com.caner.ekosistem.core

import org.json.JSONArray
import org.json.JSONObject

/** docs/PROTOCOL.md ile aynı kurallar; alan adları camelCase. */
object Protocol {
    const val VERSION = 1
    const val DEFAULT_PORT = 43110
    const val UDP_PORT = 43111
    const val SERVICE_TYPE = "_ekosistem._tcp"
    const val PLATFORM = "android"
    const val MAX_FILES_PER_TRANSFER = 2000
}

data class Peer(
    val id: String,
    val name: String,
    val platform: String,
    val fingerprint: String,
    val secret: String,
    val pairedAt: Long,
    /** Kullanıcının bu cihaza verdiği ad; null ya da boşsa cihazın bildirdiği ad gösterilir. */
    val alias: String? = null,
) {
    /** Arayüzde gösterilecek ad: varsa takma ad, yoksa cihazın bildirdiği ad. */
    val displayName: String
        get() = alias?.trim()?.takeIf { it.isNotEmpty() } ?: name

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("platform", platform)
        .put("fingerprint", fingerprint)
        .put("secret", secret)
        .put("pairedAt", pairedAt)
        .put("alias", alias ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject): Peer? {
            val id = o.optString("id", "")
            val secret = o.optString("secret", "")
            if (id.isEmpty() || secret.isEmpty()) return null
            return Peer(
                id = id,
                name = o.optString("name", "Unknown"),
                platform = o.optString("platform", ""),
                fingerprint = o.optString("fingerprint", ""),
                secret = secret,
                pairedAt = o.optLong("pairedAt", 0L),
                alias = o.optString("alias", "").takeIf { it.isNotEmpty() },
            )
        }
    }
}

data class FileInfo(val id: String, val name: String, val size: Long, val mime: String) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("size", size)
        .put("mime", mime)

    companion object {
        fun fromJson(o: JSONObject): FileInfo = FileInfo(
            id = o.optString("id", ""),
            name = o.optString("name", ""),
            size = o.optLong("size", 0L),
            mime = o.optString("mime", "application/octet-stream"),
        )
    }
}

data class DeviceInfo(
    val id: String,
    val name: String,
    val platform: String,
    val version: Int,
    val paired: Boolean,
) {
    companion object {
        fun fromJson(o: JSONObject) = DeviceInfo(
            id = o.optString("id", ""),
            name = o.optString("name", "Unknown"),
            platform = o.optString("platform", ""),
            version = o.optInt("version", 1),
            paired = o.optBoolean("paired", false),
        )
    }
}

/** `/v1/pair` yanıtından eşleşmiş cihaz kaydı. */
data class PairResult(val peer: Peer, val remoteCertFp: String) {
    companion object {
        fun fromJson(o: JSONObject): PairResult {
            val peer = Peer(
                id = o.getString("id"),
                name = o.optString("name", "Unknown"),
                platform = o.optString("platform", ""),
                fingerprint = o.optString("certFp", ""),
                secret = o.getString("secret"),
                pairedAt = Util.nowMillis(),
            )
            return PairResult(peer, o.optString("certFp", ""))
        }
    }
}

/** UDP yayın duyurusu (`reply` true ise karşılıklı duyuru zinciri oluşmaz). */
data class UdpHello(
    val id: String,
    val name: String,
    val platform: String,
    val port: Int,
    val reply: Boolean,
) {
    fun encode(): ByteArray = JSONObject()
        .put("t", "hello")
        .put("id", id)
        .put("name", name)
        .put("platform", platform)
        .put("port", port)
        .put("v", Protocol.VERSION)
        .put("reply", reply)
        .toString()
        .toByteArray(Charsets.UTF_8)

    companion object {
        fun decode(bytes: ByteArray, length: Int): UdpHello? {
            val o = try {
                JSONObject(String(bytes, 0, length, Charsets.UTF_8))
            } catch (e: Exception) {
                return null
            }
            if (o.optString("t") != "hello") return null
            val id = o.optString("id")
            val port = o.optInt("port", 0)
            if (id.isEmpty() || port !in 1..65535) return null
            return UdpHello(
                id = id,
                name = o.optString("name", "Unknown"),
                platform = o.optString("platform", ""),
                port = port,
                reply = o.optBoolean("reply", false),
            )
        }
    }
}

internal fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).map { optString(it, "") }.filter { it.isNotEmpty() }
}
