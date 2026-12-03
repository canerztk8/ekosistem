package com.caner.ekosistem.core

import okhttp3.Call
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

/**
 * Files are sent to a paired (or about-to-be-paired) device over HTTPS.
 *
 * Messages that may reach the user are English (the default language); the UI layer
 * translates them.
 */
class Sender(private val http: OkHttpClient, host: InetAddress, port: Int, private val secret: String?) {
    private val base = "https://${hostForUrl(host)}:$port"

    /** Set by [cancel]; the request in progress is aborted by OkHttp. */
    @Volatile
    private var cancelled = false

    @Volatile
    private var current: Call? = null

    /** The user cancelled the transfer. */
    class Cancelled : IOException("transfer cancelled")

    /** Karşı taraf aktarımı reddetti (HTTP 409). */
    class Declined : IOException("the other device declined the transfer")

    val isCancelled: Boolean get() = cancelled

    /** Aborts the request in progress; subsequent requests fail immediately. */
    fun cancel() {
        cancelled = true
        current?.cancel()
    }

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

    /**
     * Sends the files one by one; if the digests disagree the file is retried once.
     * After any failure the receiver is asked to delete what it has so far.
     */
    fun send(files: List<Outgoing>, onProgress: (SendProgress) -> Unit = {}): SendSummary {
        if (files.isEmpty()) throw SenderException("no files to send")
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
                checkCancelled()
                val report: (Long) -> Unit = { sent -> onProgress(SendProgress(f.name, sent, f.size, base + sent, totalSize)) }
                var (remote, mine) = putFile(tid, "f$i", f, report)
                if (!remote.equals(mine, ignoreCase = true)) {
                    checkCancelled()
                    val again = putFile(tid, "f$i", f, report)
                    remote = again.first
                    mine = again.second
                    if (!remote.equals(mine, ignoreCase = true)) {
                        throw SenderException("'${f.name}' arrived corrupted on the other device; the transfer was cancelled")
                    }
                }
                base += f.size
            }
            call("POST", "/v1/transfer/$tid/done")
        } catch (e: Exception) {
            runCatching { cancelRemote(tid) }
            throw if (cancelled) Cancelled() else e
        }
        return SendSummary(files.map { it.name }, totalSize)
    }

    private fun checkCancelled() {
        if (cancelled) throw Cancelled()
    }

    private fun putFile(tid: String, fid: String, file: Outgoing, report: (Long) -> Unit): Pair<String, String> {
        checkCancelled()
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
                        if (cancelled) throw Cancelled()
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
        val text = execute(request)
        return JSONObject(text).getString("sha256") to Util.hex(digest.digest())
    }

    private fun call(method: String, path: String, body: JSONObject? = null): JSONObject {
        checkCancelled()
        val builder = Request.Builder().url(base + path)
        if (secret != null) builder.header("Authorization", "Bearer $secret")
        // OkHttp, GET dışında gövde ister; gövdesiz POST için boş gövde verilir.
        val requestBody = body?.toString()?.toRequestBody(JSON)
            ?: if (method == "GET") null else EMPTY_BODY
        builder.method(method, requestBody)
        val text = execute(builder.build())
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            throw SenderException("invalid response: ${text.take(120)}", 0, e)
        }
    }

    /** Runs the request as the current (cancellable) call and checks the response. */
    private fun execute(request: Request): String {
        val call = http.newCall(request)
        current = call
        // cancel() bu atamadan hemen önce çağrılmış olabilir; yeni çağrıyı da kes.
        if (cancelled) call.cancel()
        try {
            call.execute().use { response ->
                val text = response.body?.string() ?: ""
                if (response.code == 409) throw Declined()
                if (!response.isSuccessful) {
                    throw SenderException("the other device returned ${response.code}: ${text.take(200)}", response.code)
                }
                return text
            }
        } catch (e: IOException) {
            if (cancelled) throw Cancelled()
            throw e
        } finally {
            if (current === call) current = null
        }
    }

    /** Asks the receiver to delete the transfer; runs even after [cancel]. */
    private fun cancelRemote(tid: String) {
        val request = Request.Builder()
            .url("$base/v1/transfer/$tid/cancel")
            .header("Authorization", "Bearer ${secret ?: ""}")
            .method("POST", EMPTY_BODY)
            .build()
        http.newCall(request).execute().use { it.close() }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaTypeOrNull()
        private val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)

        fun hostForUrl(host: InetAddress): String {
            val address = host.hostAddress ?: ""
            return if (host is Inet6Address) "[${address.substringBefore('%')}]" else address
        }
    }
}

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
