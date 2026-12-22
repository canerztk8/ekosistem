package com.caner.ekosistem.core.scan

import com.caner.ekosistem.core.Protocol
import com.caner.ekosistem.core.Util
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Taranmış belgenin bir sayfası. Düzenleme yıkıcı değildir: orijinal çekim (`<id>.jpg`) saklanır;
 * kırpma köşeleri, dönüş açısı ve filtre parametre olarak tutulur.
 *
 * @property corners kırpma köşeleri (döndürülmüş görüntüye göre normalleştirilmiş); null = tam çerçeve
 * @property rotation orijinale uygulanacak saat yönünde dönüş (0, 90, 180, 270)
 */
data class ScanPage(
    val id: String,
    val corners: FloatArray?,
    val rotation: Int,
    val filter: ScanFilter,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("corners", corners?.let { JSONArray(it.toList()) } ?: JSONObject.NULL)
        .put("rotation", rotation)
        .put("filter", filter.name)

    companion object {
        fun fromJson(o: JSONObject): ScanPage {
            val arr = o.optJSONArray("corners")
            val corners = if (arr == null || arr.length() != 8) null else FloatArray(8) { arr.getDouble(it).toFloat() }
            val rotation = o.optInt("rotation", 0)
            return ScanPage(
                id = o.optString("id", ""),
                corners = corners,
                rotation = ((rotation % 360) + 360) % 360,
                filter = ScanFilter.fromName(o.optString("filter", "")),
            )
        }
    }
}

data class ScanDocument(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pages: List<ScanPage>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("version", ScanStore.FORMAT_VERSION)
        .put("id", id)
        .put("title", title)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .put("pages", JSONArray().also { a -> pages.forEach { a.put(it.toJson()) } })
}

/** Uygulamanın özel alanında belge saklama (`filesDir/scans`). Yalnızca java.io kullanır. */
class ScanStore(val root: File) {
    init {
        root.mkdirs()
    }

    fun dir(id: String): File = File(root, id)
    fun docFile(id: String): File = File(dir(id), "doc.json")
    fun pageFile(id: String, pageId: String): File = File(dir(id), "$pageId.jpg")
    fun thumbFile(id: String, pageId: String): File = File(dir(id), "$pageId.thumb.jpg")
    fun textFile(id: String, pageId: String): File = File(dir(id), "$pageId.txt")
    fun pdfFile(id: String): File = File(dir(id), "document.pdf")

    /** En son değiştirilen önce. Okunamayan klasörler atlanır. */
    fun list(): List<ScanDocument> =
        root.listFiles { f -> f.isDirectory }.orEmpty()
            .mapNotNull { load(it.name) }
            .sortedByDescending { it.updatedAt }

    fun load(id: String): ScanDocument? {
        val file = docFile(id)
        if (!file.isFile) return null
        return try {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            val pages = o.optJSONArray("pages") ?: JSONArray()
            ScanDocument(
                id = o.optString("id", id),
                title = o.optString("title", ""),
                createdAt = o.optLong("createdAt", 0L),
                updatedAt = o.optLong("updatedAt", 0L),
                pages = (0 until pages.length()).map { ScanPage.fromJson(pages.getJSONObject(it)) },
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Önce geçici dosyaya yazıp adını değiştirir; yarı yazılmış belge kaydı oluşmaz. */
    @Throws(IOException::class)
    fun save(doc: ScanDocument) {
        val dir = dir(doc.id)
        dir.mkdirs()
        val target = docFile(doc.id)
        val tmp = File(dir, "doc.json.tmp")
        tmp.writeText(doc.toJson().toString(), Charsets.UTF_8)
        // Eski kayıt yenisi yerine geçene kadar silinmez: arada kesilirse belge "yarım" sanılıp temizlenirdi.
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            tmp.delete()
            throw IOException("could not save the document", e)
        }
    }

    fun delete(id: String): Boolean = dir(id).deleteRecursively()

    /** `doc.json`'ı olmayan yarım klasörleri (kesilen kaydetme) kaldırır. */
    fun cleanupOrphans() {
        root.listFiles { f -> f.isDirectory }.orEmpty()
            .filter { !docFile(it.name).isFile }
            .forEach { it.deleteRecursively() }
    }

    /** Belge adından gönderim/paylaşım için dosya adı yapar. */
    fun fileNameFor(title: String): String {
        val clean = Util.sanitizeFileName(title)
        // Uzantıyla birlikte protokolün ad sınırında kalmalı.
        val keep = minOf(Protocol.MAX_FILE_NAME_CHARS - 4, clean.codePointCount(0, clean.length))
        return clean.substring(0, clean.offsetByCodePoints(0, keep)) + ".pdf"
    }

    companion object {
        const val FORMAT_VERSION = 1
        fun newId(): String = UUID.randomUUID().toString()
        fun newPageId(): String = UUID.randomUUID().toString().substring(0, 8)
    }
}
