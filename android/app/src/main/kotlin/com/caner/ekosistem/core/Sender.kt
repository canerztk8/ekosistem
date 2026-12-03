package com.caner.ekosistem.core

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.security.MessageDigest

/** Karşı taraf aktarımı reddetti (HTTP 409). */
class Declined : IOException("karşı cihaz aktarımı reddetti")

class SenderException(message: String, val status: Int = 0, cause: Throwable? = null) : IOException(message, cause)

class Outgoing(val name: String, val size: Long, val mime: String, val open: () -> InputStream)

data class SendProgress(
    val fileName: String,
    val fileSent: Long,
    val fileSize: Long,
    val totalSent: Long,
    val totalSize: Long,
)

data class SendSummary(val files: List<String>, val totalBytes: Long)

/** Eşleşmiş (ya da eşleşmek üzere olan) bir cihaza dosya gönderen istemci. */
class Sender(private val http: OkHttpClient, host: InetAddress, port: Int, private val secret: String?) {
    private val base = "https://${hostForUrl(host)}:$port"

    fun info(myId: String): DeviceInfo = DeviceInfo.fromJson(call("GET", "/v1/info?peer=$myId"))

    /** Eşleşme başlatır; karşı cihaz ekranda PIN gösterir. */
    fun pairStart(me: Identity) {
        call(
            "POST", "/v1/pair/start",
            JSONObject().put("id", me.id).put("name", me.name).put("platform", Protocol.PLATFORM),
        )
    }

    fun pair(me: Identity, pin: String): PairResult {
        val res = call(
            "POST", "/v1/pair",
            JSONObject()
                .put("id", me.id)
                .put("name", me.name)
                .put("platform", Protocol.PLATFORM)
                .put("pin", pin.trim())
                .put("certFp", me.fingerprint),
        )
        return PairResult.fromJson(res)
    }

    fun sendClipboard(text: String) {
        call("POST", "/v1/clipboard", JSONObject().put("text", text))
    }

    /** Dosyaları sırayla gönderir; özet uyuşmazsa dosyayı bir kez yeniden dener. */
    fun send(files: List<Outgoing>, onProgress: (SendProgress) -> Unit = {}): SendSummary {
        if (files.isEmpty()) throw SenderException("gönderilecek dosya yok")
        val descs = JSONArray()
        files.forEachIndexed { i, f ->
            descs.put(
                JSONObject().put("id", "f$i").put("name", f.name).put("size", f.size).put("mime", f.mime),
            )
        }
        val prep = call("POST", "/v1/transfer/prepare", JSONObject().put("files", descs))
        if (!prep.optBoolean("accepted", false)) throw Declined()
        val tid = prep.getString("transferId")
        val totalSize = files.sumOf { it.size }
        var base = 0L
        try {
            files.forEachIndexed { i, f ->
                val report: (Long) -> Unit = { sent -> onProgress(SendProgress(f.name, sent, f.size, base + sent, totalSize)) }
                var (remote, mine) = putFile(tid, "f$i", f, report)
                if (!remote.equals(mine, ignoreCase = true)) {
                    val again = putFile(tid, "f$i", f, report)
                    remote = again.first
                    mine = again.second
                    if (!remote.equals(mine, ignoreCase = true)) {
                        throw SenderException("'${f.name}' karşı tarafa bozuk ulaştı; aktarım iptal edildi")
                    }
                }
                base += f.size
            }
            call("POST", "/v1/transfer/$tid/done")
        } catch (e: Exception) {
            runCatching { call("POST", "/v1/transfer/$tid/cancel") }
            throw e
        }
        return SendSummary(files.map { it.name }, totalSize)
    }

    private fun putFile(tid: String, fid: String, file: Outgoing, report: (Long) -> Unit): Pair<String, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var sent = 0L
        val body = object : RequestBody() {
            override fun contentType() = file.mime.toMediaTypeOrNull()
            override fun contentLength(): Long = file.size
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                file.open().use { input ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        sink.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        sent += n
                        report(sent)
                    }
                }
            }
        }
        val request = Request.Builder()
            .url("$base/v1/transfer/$tid/files/$fid")
            .header("Authorization", "Bearer ${secret ?: ""}")
            .put(body)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (response.code == 409) throw Declined()
            if (!response.isSuccessful) {
                throw SenderException("'${file.name}' gönderilemedi (${response.code}): ${text.take(200)}", response.code)
            }
            return JSONObject(text).getString("sha256") to Util.hex(digest.digest())
        }
    }

    private fun call(method: String, path: String, body: JSONObject? = null): JSONObject {
        val builder = Request.Builder().url(base + path)
        if (secret != null) builder.header("Authorization", "Bearer $secret")
        // OkHttp, GET dışında gövde ister; gövdesiz POST için boş gövde verilir.
        val requestBody = body?.toString()?.toRequestBody(JSON)
            ?: if (method == "GET") null else EMPTY_BODY
        builder.method(method, requestBody)
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (response.code == 409) throw Declined()
            if (!response.isSuccessful) {
                throw SenderException("karşı cihaz ${response.code} döndürdü: ${text.take(200)}", response.code)
            }
            return try {
                JSONObject(text)
            } catch (e: Exception) {
                throw SenderException("geçersiz yanıt: ${text.take(120)}", response.code, e)
            }
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaTypeOrNull()
        private val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)

        fun hostForUrl(host: InetAddress): String =
            if (host is Inet6Address) "[${host.hostAddress.substringBefore('%')}]" else host.hostAddress
    }
}
