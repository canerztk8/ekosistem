package com.caner.ekosistem.core

import org.json.JSONArray
import org.json.JSONObject

/** docs/PROTOCOL.md ile aynı kurallar; alan adları camelCase. */
object Protocol {
    /** Sürüm 2: eşleşme doğrulama kodu ve taahhütle yapılır; iki uygulama birlikte güncellenmelidir. */
    const val VERSION = 2
    const val DEFAULT_PORT = 43110
    const val UDP_PORT = 43111
    const val SERVICE_TYPE = "_ekosistem._tcp"
    const val PLATFORM = "android"
    const val MAX_FILES_PER_TRANSFER = 2000
    /** Kimlik doğrulamasız uç noktalarda gövde üst sınırı (bayt). */
    const val MAX_JSON_BODY_BYTES = 1 shl 20
    const val MAX_TEXT_CHARS = 100_000
    const val MAX_FILE_NAME_CHARS = 255
    const val MAX_MIME_CHARS = 128
    const val MAX_DEVICE_NAME_CHARS = 32

    /** Bildirilen boyutların toplamı; bozuk ya da kötü niyetli boyutlar taşarak küçük görünemez. */
    fun totalSize(sizes: Iterable<Long>): Long =
        sizes.fold(0L) { sum, n -> if (n > Long.MAX_VALUE - sum) Long.MAX_VALUE else sum + n }

    private val FILE_ID = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val FINGERPRINT = Regex("^[0-9a-f]{64}$")

    fun isFileId(id: String): Boolean = FILE_ID.matches(id)

    /** 64 küçük harf onaltılık karakterli sertifika parmak izi; eşleşme kayıtlarına yalnızca bu kabul edilir. */
    fun isFingerprint(s: String): Boolean = FINGERPRINT.matches(s)

    /** `prepare` gövdesindeki bir dosya kaydının uzunluk ve biçim kuralları (Windows tarafıyla aynı). */
    fun isFileDescValid(id: String, name: String, mime: String): Boolean =
        isFileId(id) && name.isNotBlank() &&
            name.codePointCount(0, name.length) <= MAX_FILE_NAME_CHARS &&
            mime.codePointCount(0, mime.length) <= MAX_MIME_CHARS

    /** Alınan dosya listesi geçerli mi: boyutlar negatif olamaz, kimlikler yinelenemez. */
    fun isFileListValid(files: List<FileInfo>): Boolean =
        files.all { it.size >= 0 && isFileDescValid(it.id, it.name, it.mime) } &&
            files.distinctBy { it.id }.size == files.size

    /** Cihaz adı: en fazla 32 Unicode karakter; fazlası kırpılır. */
    fun boundedName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "Unknown"
        val end = trimmed.offsetByCodePoints(0, minOf(MAX_DEVICE_NAME_CHARS, trimmed.codePointCount(0, trimmed.length)))
        return trimmed.substring(0, end)
    }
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
        /**
         * Takma ad yoksa dosyada JSON `null` durur; Android'in `optString`'i bunu "null" metni olarak
         * döndürür. Önceki sürümler bu metni ad olarak geri yazmış olabilir, o da yok sayılır.
         */
        private fun readAlias(o: JSONObject): String? =
            if (o.isNull("alias")) null else o.optString("alias", "").takeIf { it.isNotBlank() && it != "null" }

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
                alias = readAlias(o),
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
            name = Protocol.boundedName(o.optString("name", "Unknown")),
            platform = o.optString("platform", ""),
            version = o.optInt("version", 1),
            paired = o.optBoolean("paired", false),
        )
    }
}

/**
 * `/v1/pair` yanıtı: karşı tarafın kimliği, sertifika parmak izi ve eşleşme anlık anahtarı.
 * Sır yanıtta **yoktur**; iki taraf da ortak ECDH sırrından türetir.
 */
data class PairChallenge(
    val peerId: String,
    val peerName: String,
    val platform: String,
    val certFp: String,
    /** X9.62 sıkıştırılmamış P-256 genel anahtarı (65 bayt). */
    val publicKey: ByteArray,
    val nonce: ByteArray,
) {
    companion object {
        fun fromJson(o: JSONObject): PairChallenge {
            val certFp = o.optString("certFp", "")
            if (!Protocol.isFingerprint(certFp)) {
                throw SenderException("the other device did not present a valid certificate fingerprint")
            }
            val publicKey = Pairing.parseHex(o.optString("publicKey", ""), 65)
                ?: throw SenderException("invalid public key in the pairing response")
            val nonce = Pairing.parseHex(o.optString("nonce", ""), 32)
                ?: throw SenderException("invalid nonce in the pairing response")
            return PairChallenge(
                peerId = o.optString("id", ""),
                peerName = o.optString("name", "Unknown"),
                platform = o.optString("platform", ""),
                certFp = certFp,
                publicKey = publicKey,
                nonce = nonce,
            )
        }
    }
}

/** Eşleşme tamamlandığında oluşan kayıt; `remoteCertFp` sonraki bağlantılarda sabitlenir. */
data class PairResult(val peer: Peer, val remoteCertFp: String)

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
            if (id.isEmpty() || id.length > 64 || port !in 1..65535) return null
            return UdpHello(
                id = id,
                // Ağdan gelen ad kırpılır; 500 karakterlik "ad" ile bildirim/liste şişirilemez.
                name = Protocol.boundedName(o.optString("name", "Unknown")),
                platform = o.optString("platform", "").take(16),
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
