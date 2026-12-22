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
class Sender(
    /** Eşleşme öncesi adımlarda parmak izi bilinmez; `pair` yanıttaki parmak izine istemciyi sabitler. */
    private var http: OkHttpClient,
    host: InetAddress,
    port: Int,
    private val secret: String?,
) {
    private val base = "https://${hostForUrl(host)}:$port"

    /** Set by [cancel]; the request in progress is aborted by OkHttp. */
    @Volatile
    private var cancelled = false

    @Volatile
    private var current: Call? = null

    /** PIN gönderilmiş, doğrulama kodu gösterilmiş; kullanıcı onayından sonra tamamlanır. */
    private var pairing: PendingPairing? = null

    private class PendingPairing(
        val ephemeral: Pairing.Ephemeral,
        val challenge: PairChallenge,
        val shared: ByteArray,
        val initiatorFp: String,
        val initiatorId: String,
    )

    /** The user cancelled the transfer. */
    class Cancelled : IOException("transfer cancelled")

    /** Karşı taraf aktarımı reddetti (HTTP 409). */
    class Declined : IOException("the other device declined the transfer")

    /** Boştaki bağlantıyı kapatır; gönderici yine de kullanılabilir. */
    fun close() = http.connectionPool.evictAll()

    /** Eşleşmenin karşı tarafta hâlâ geçerli olduğunu doğrular. */
    fun health() {
        call("GET", "/v1/health")
    }

    /** Karşı cihazdaki kaydı da siler; eski sürümler bu uç noktayı tanımaz (404). */
    fun unpair() {
        call("POST", "/v1/unpair")
    }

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

    /**
     * PIN'i (taahhütle) gönderir; iki ekranda gösterilecek doğrulama kodunu döner. Karşı tarafın
     * sertifikası artık bilindiği için istemci o parmak izine sabitlenir: [confirmPair] ondan
     * başkasına gitmez.
     */
    fun pair(me: Identity, pin: String): String {
        val ephemeral = Pairing.Ephemeral()
        val res = call(
            "POST", "/v1/pair",
            JSONObject()
                .put("id", me.id)
                .put("name", me.name)
                .put("platform", Protocol.PLATFORM)
                .put("pin", pin.trim())
                .put("certFp", me.fingerprint)
                .put("commit", Util.hex(ephemeral.commit)),
        )
        val challenge = PairChallenge.fromJson(res)
        http = Https.newClient(challenge.certFp)
        val shared = try {
            ephemeral.agree(challenge.publicKey)
        } catch (e: Exception) {
            throw SenderException("the other device's pairing key is invalid", 0, e)
        }
        val code = Pairing.code(shared, ephemeral.nonce, challenge.nonce, me.fingerprint, challenge.certFp)
        pairing = PendingPairing(ephemeral, challenge, shared, me.fingerprint, me.id)
        return code
    }

    /** Kullanıcı iki ekrandaki kodun aynı olduğunu gördükten sonra çağrılır. */
    fun confirmPair(me: Identity): PairResult {
        val p = pairing ?: throw SenderException("pairing was not started")
        pairing = null
        call(
            "POST", "/v1/pair/verify",
            JSONObject()
                .put("id", me.id)
                .put("commit", Util.hex(p.ephemeral.commit))
                .put("publicKey", Util.hex(p.ephemeral.publicKey))
                .put("nonce", Util.hex(p.ephemeral.nonce)),
        )
        val secret = Pairing.secret(
            p.shared, p.ephemeral.nonce, p.challenge.nonce, p.initiatorFp, p.challenge.certFp, p.initiatorId, p.challenge.peerId,
        )
        val peer = Peer(
            id = p.challenge.peerId,
            name = p.challenge.peerName,
            platform = p.challenge.platform,
            fingerprint = p.challenge.certFp,
            secret = secret,
            pairedAt = Util.nowMillis(),
        )
        return PairResult(peer, p.challenge.certFp)
    }

    fun sendClipboard(text: String) {
        call("POST", "/v1/clipboard", JSONObject().put("text", text))
    }

    /**
     * Sends the files one by one; if the digests disagree the file is retried once.
     * Kullanıcı iptali ya da bozuk ulaşma: karşı taraftaki her şey silinir. Ağ hatası (bağlantı
     * koptu, süreç kapandı) ise tamamlanan dosyalar kalır ve "tamamlandı" bildirimiyle alıcı bunları
     * listeler; %99'da kopan aktarım geri kalanı kaybetmesin.
     */
    fun send(files: List<Outgoing>, onProgress: (SendProgress) -> Unit = {}): SendSummary {
        if (files.isEmpty()) throw SenderException("no files to send", kind = SendError.NOTHING_TO_SEND)
        val descs = JSONArray()
        files.forEachIndexed { i, f ->
            descs.put(
                JSONObject().put("id", "f$i").put("name", f.name).put("size", f.size).put("mime", f.mime),
            )
        }
        val prep = call("POST", "/v1/transfer/prepare", JSONObject().put("files", descs))
        if (!prep.optBoolean("accepted", false)) throw Declined()
        val tid = prep.getString("transferId")
        val totalSize = Protocol.totalSize(files.map { it.size })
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
                        throw SenderException(
                            "'${f.name}' arrived corrupted on the other device; the transfer was cancelled",
                            kind = SendError.CORRUPTED,
                        )
                    }
                }
                base += f.size
            }
            call("POST", "/v1/transfer/$tid/done")
        } catch (e: Exception) {
            val discard = cancelled || e is Declined || (e is SenderException && e.kind == SendError.CORRUPTED)
            runCatching { if (discard) cancelRemote(tid) else finishRemote(tid) }
            throw if (cancelled) Cancelled() else e
        }
        return SendSummary(files.map { it.name }, totalSize)
    }

    /** Ağ hatasında tamamlanan dosyaların alıcıya bildirilmesini sağlar (`done`). */
    private fun finishRemote(tid: String) = remote(tid, "done")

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
                val source = try {
                    file.open()
                } catch (e: Exception) {
                    throw SenderException("could not open '${file.name}'", 0, e, SendError.FILE_UNREADABLE)
                }
                source.use { input ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (cancelled) throw Cancelled()
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        if (sent + n > file.size) throw fileChanged(file)
                        sink.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        sent += n
                        report(sent)
                    }
                }
                if (sent != file.size) throw fileChanged(file)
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

    /** Bildirilen boyut ile okunan boyut uyuşmadı (dosya bu sırada yazılıyor ya da sağlayıcı yanlış boyut verdi). */
    private fun fileChanged(file: Outgoing) =
        SenderException("'${file.name}' changed while it was being sent", kind = SendError.FILE_CHANGED)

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
                if (!response.isSuccessful) throw httpError(response.code, text)
                return text
            }
        } catch (e: IOException) {
            if (cancelled) throw Cancelled()
            if ((http.x509TrustManager as? PinnedTrustManager)?.mismatch == true) {
                throw SenderException("the device certificate changed; pair again", 0, e, SendError.CERT_CHANGED)
            }
            throw e
        } finally {
            if (current === call) current = null
        }
    }

    /** Kullanıcıya doğrudan anlatılabilen yanıtlar türüyle işaretlenir; arayüz metni bu türe göre seçer. */
    private fun httpError(status: Int, body: String): SenderException {
        val kind = when {
            body.contains("\"updateRequired\"") -> SendError.UPDATE_REQUIRED
            body.contains("\"insufficientStorage\"") -> SendError.NO_SPACE
            status == 401 && secret != null -> SendError.PAIRING_LOST
            status == 429 -> SendError.TOO_MANY_REQUESTS
            else -> SendError.OTHER
        }
        return SenderException("the other device returned $status: ${body.take(200)}", status, kind = kind)
    }

    /** Asks the receiver to delete the transfer; runs even after [cancel]. */
    private fun cancelRemote(tid: String) = remote(tid, "cancel")

    private fun remote(tid: String, action: String) {
        val request = Request.Builder()
            .url("$base/v1/transfer/$tid/$action")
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

enum class SendError {
    OTHER,
    /** Karşı cihaz bu telefonu artık tanımıyor (401). */
    PAIRING_LOST,
    /** Karşı cihazın sertifikası eşleşmedeki değil. */
    CERT_CHANGED,
    UNREACHABLE,
    UPDATE_REQUIRED,
    NO_SPACE,
    TOO_MANY_REQUESTS,
    CORRUPTED,
    FILE_UNREADABLE,
    FILE_CHANGED,
    NOTHING_TO_SEND,
}

class SenderException(
    message: String,
    val status: Int = 0,
    cause: Throwable? = null,
    val kind: SendError = SendError.OTHER,
) : IOException(message, cause) {
    /** Yeniden eşleşmeden düzelmeyecek hata. */
    val needsPairing: Boolean get() = kind == SendError.PAIRING_LOST || kind == SendError.CERT_CHANGED
}

class Outgoing(val name: String, val size: Long, val mime: String, val open: () -> InputStream)

data class SendProgress(
    val fileName: String,
    val fileSent: Long,
    val fileSize: Long,
    val totalSent: Long,
    val totalSize: Long,
)

data class SendSummary(val files: List<String>, val totalBytes: Long)
