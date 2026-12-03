package com.caner.ekosistem.core

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * GitHub Releases'teki en son sürümü bulur ve APK'yı indirir. Sürüm numaraları
 * `v0.1.2` ya da `0.1.2` biçimindedir ve uygulamanın `versionName` değeriyle karşılaştırılır.
 * Mesajlar İngilizce üretir; arayüz katmanı çevirir.
 */
object Updates {
    const val OWNER = "canerztk8"
    const val REPO = "ekosistem"
    private const val API = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$OWNER/$REPO/releases"

    data class Release(
        val version: String,
        val notes: String,
        val pageUrl: String,
        val apkUrl: String?,
        /** GitHub'ın APK için verdiği özet (`sha256:…`); eski yüklemelerde yoktur. */
        val apkSha256: String?,
    )

    /** Sürüm numaralarını karşılaştırır: `a` büyükse pozitif, eşitse sıfır. */
    fun compare(a: String, b: String): Int {
        val pa = parts(a)
        val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i) ?: 0
            val y = pb.getOrNull(i) ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    private fun parts(version: String): List<Int> =
        version.trim().removePrefix("v").substringBefore('-').substringBefore('+')
            .split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }

    fun isNewer(candidate: String, current: String): Boolean = compare(candidate, current) > 0

    /** `releases/latest` yanıtını okur; sürüm etiketi yoksa null. */
    fun parse(json: String): Release? = try {
        val o = JSONObject(json)
        val tag = o.optString("tag_name", "")
        if (tag.isEmpty()) {
            null
        } else {
            val assets = o.optJSONArray("assets")
            val apk = assets?.let { arr ->
                (0 until arr.length()).map(arr::optJSONObject)
                    .firstOrNull { it?.optString("name", "")?.endsWith(".apk") == true }
            }
            Release(
                version = tag.removePrefix("v"),
                notes = o.optString("body", "").trim().take(600),
                pageUrl = o.optString("html_url", ""),
                apkUrl = apk?.optString("browser_download_url")?.takeIf { it.isNotEmpty() },
                apkSha256 = apk?.optString("digest")?.takeIf { it.startsWith("sha256:") },
            )
        }
    } catch (e: Exception) {
        null
    }

    /** En son sürümü GitHub'dan okur; ağ hatasında exception fırlatır. */
    fun latest(http: OkHttpClient): Release? {
        val request = Request.Builder().url(API).header("User-Agent", "Ekosistem-Android").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return parse(response.body?.string() ?: "")
        }
    }

    /**
     * Dosyayı `to`ye indirir ve ilerlemeyi bildirir. Özet verildiyse indirilen dosya
     * onunla karşılaştırılır; uyuşmazsa dosya silinir ve hata verilir.
     */
    fun download(
        http: OkHttpClient,
        url: String,
        to: File,
        expectedSha256: String?,
        onProgress: (done: Long, total: Long?) -> Unit,
    ): File {
        // Yarım kalan indirme tamamlanmış sanılmasın: önce .part dosyasına yazılır, doğrulanınca adı değişir.
        to.parentFile?.mkdirs()
        val tmp = File(to.parentFile, to.name + ".part")
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty response")
            val total = body.contentLength().takeIf { it > 0 }
            val digest = MessageDigest.getInstance("SHA-256")
            body.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            }
            if (expectedSha256 != null) {
                val actual = "sha256:" + Util.hex(digest.digest())
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    tmp.delete()
                    throw IOException("checksum mismatch")
                }
            }
            to.delete()
            if (!tmp.renameTo(to)) {
                tmp.delete()
                throw IOException("could not save the download")
            }
        }
        return to
    }
}
