package com.caner.ekosistem.core

import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Protokol hata yanıtı: `{"error": kod, "message": açıklama}`. */
class ApiError(val status: Int, val code: String, message: String) : IOException(message)

/**
 * Telefonun alıcı tarafı: docs/PROTOCOL.md uç noktalarını sunar (HTTPS, NanoHTTPD).
 * Yalnızca uygulama ekranı açıkken çalışır; arka plan servisi yoktur.
 */
class ReceiveServer private constructor(
    private val identity: Identity,
    private val peers: PeerStore,
    private val sinks: SinkFactory,
    private val hooks: Hooks,
    port: Int,
) : NanoHTTPD(port) {

    interface Hooks {
        /** Bir cihaz eşleşmek istiyor; `pin` ekranda gösterilir. */
        fun onPairRequest(peerName: String, pin: String) {}
        fun onPaired(peer: Peer) {}
        fun onReceived(peerName: String, files: List<ReceivedFile>) {}
        fun onClipboard(peerName: String, text: String) {}
        fun onProgress(peerName: String, fileName: String, received: Long, size: Long) {}

        /** Bir dosya alınamadı (karşı taraf iptal etti ya da bağlantı koptu); yarım dosya silinir. */
        fun onFailed(peerName: String, fileName: String) {}
    }

    object NoHooks : Hooks

    /** Alınan dosyanın nereye yazılacağını belirler (MediaStore, test için geçici dizin vb.). */
    interface SinkFactory {
        fun create(name: String, mime: String, size: Long): Sink
    }

    interface Sink : Closeable {
        val stream: OutputStream
        var written: Long
        /** Tamamlandı: dosyayı kalıcı ve görünür yapar. */
        fun commit()
        /** Yarım kalan ya da iptal edilen dosyayı kaldırır (commit sonrası da çalışır). */
        fun delete()
        /** Açmak için kullanılabilecek konum (content:// ya da dosya yolu). */
        fun location(): String = ""
    }

    data class ReceivedFile(val name: String, val location: String, val size: Long, val mime: String)

    class Transfer(val peer: Peer, val files: List<FileInfo>, val createdAt: Long) {
        val received = ConcurrentHashMap<String, ReceivedFile>()
        val sinks = ConcurrentHashMap<String, Sink>()
    }

    private class PendingPair(val pin: String, val peerId: String, val peerName: String, val platform: String, val expiresAt: Long)

    private val pending = HashMap<String, PendingPair>()
    private val transfers = ConcurrentHashMap<String, Transfer>()
    private var failedPins = 0
    private var failedPinsSince = 0L

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.substringBefore('?').trimEnd('/')
        return try {
            dispatch(session, path)
        } catch (e: ApiError) {
            error(e.status, e.code, e.message ?: "")
        } catch (e: Exception) {
            error(500, "internal", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun dispatch(session: IHTTPSession, path: String): Response {
        val m = session.method
        return when {
            path == "/v1/info" && m == Method.GET -> {
                val peerId = session.parameters["peer"]?.firstOrNull()
                val paired = peerId != null && peers.get(peerId) != null
                json(200, infoJson(paired))
            }
            path == "/v1/pair/start" && m == Method.POST -> pairStart(readJson(session))
            path == "/v1/pair" && m == Method.POST -> pair(readJson(session))
            else -> {
                val peer = authenticate(session) ?: throw ApiError(401, "unauthorized", "not a paired device")
                authorized(session, path, peer)
            }
        }
    }

    private fun infoJson(paired: Boolean): JSONObject = JSONObject()
        .put("id", identity.id)
        .put("name", identity.name)
        .put("platform", Protocol.PLATFORM)
        .put("version", Protocol.VERSION)
        .put("paired", paired)

    private fun authorized(session: IHTTPSession, path: String, peer: Peer): Response {
        val m = session.method
        if (path == "/v1/health" && m == Method.GET) return json(200, JSONObject().put("ok", true))
        if (path == "/v1/transfer/prepare" && m == Method.POST) return prepare(peer, readJson(session))
        if (path == "/v1/clipboard" && m == Method.POST) return clipboard(peer, readJson(session))
        val files = TRANSFER_FILES.matchEntire(path)
        if (files != null && m == Method.PUT) return putFile(peer, files.groupValues[1], files.groupValues[2], session)
        val done = TRANSFER_DONE.matchEntire(path)
        if (done != null && m == Method.POST) return done(peer, done.groupValues[1])
        val cancel = TRANSFER_CANCEL.matchEntire(path)
        if (cancel != null && m == Method.POST) return cancel(peer, cancel.groupValues[1])
        throw ApiError(404, "notFound", "")
    }

    // ---- eşleşme ----

    private fun pairStart(req: JSONObject): Response {
        val id = req.optString("id")
        val name = req.optString("name")
        val platform = req.optString("platform")
        validatePeerFields(id, name, platform)
        if (pairBlocked()) throw ApiError(429, "tooManyRequests", "")
        val pin = synchronized(pending) {
            pending.entries.removeAll { it.value.expiresAt < now() }
            if (pending.size >= MAX_PENDING_PAIRS) throw ApiError(429, "tooManyRequests", "")
            val p = Util.newPin()
            pending[p] = PendingPair(p, id, name, platform, now() + PIN_TTL_MS)
            p
        }
        hooks.onPairRequest(name, pin)
        return json(200, JSONObject().put("pinRequired", true))
    }

    private fun pair(req: JSONObject): Response {
        val id = req.optString("id")
        val name = req.optString("name")
        val platform = req.optString("platform")
        validatePeerFields(id, name, platform)
        val pin = req.optString("pin").trim()
        if (pin.length != 6 || !pin.all { it in '0'..'9' }) throw ApiError(401, "unauthorized", "")
        if (pairBlocked()) {
            synchronized(pending) { pending.clear() }
            throw ApiError(429, "tooManyRequests", "")
        }
        val found = synchronized(pending) {
            pending.entries.removeAll { it.value.expiresAt < now() }
            pending.remove(pin)
        }
        if (found == null || found.peerId != id) {
            registerFailedPin()
            throw ApiError(401, "unauthorized", "")
        }
        val secret = Util.randomSecret()
        val peer = Peer(
            id = id,
            name = name,
            platform = platform,
            fingerprint = req.optString("certFp").trim().lowercase(),
            secret = secret,
            pairedAt = now(),
        )
        peers.add(peer)
        hooks.onPaired(peer)
        return json(
            200,
            JSONObject()
                .put("secret", secret)
                .put("id", identity.id)
                .put("name", identity.name)
                .put("platform", Protocol.PLATFORM)
                .put("certFp", identity.fingerprint),
        )
    }

    private fun pairBlocked(): Boolean = synchronized(pending) {
        failedPins > MAX_FAILED_PINS && now() - failedPinsSince < 600_000L
    }

    private fun registerFailedPin() = synchronized(pending) {
        if (now() - failedPinsSince > PIN_TTL_MS) {
            failedPins = 0
            failedPinsSince = now()
        }
        failedPins++
    }

    private fun validatePeerFields(id: String, name: String, platform: String) {
        if (id.isBlank() || id.length > 64) throw ApiError(400, "badRequest", "invalid id")
        if (name.isBlank() || name.codePointCount(0, name.length) > 32) throw ApiError(400, "badRequest", "invalid name")
        if (platform.isBlank() || platform.length > 16) throw ApiError(400, "badRequest", "invalid platform")
    }

    private fun authenticate(session: IHTTPSession): Peer? {
        val header = session.headers["authorization"] ?: return null
        val secret = header.removePrefix("Bearer").trim()
        return secret.takeIf { it.isNotEmpty() }?.let { peers.bySecret(it) }
    }

    // ---- aktarım ----

    private fun prepare(peer: Peer, req: JSONObject): Response {
        val arr = req.optJSONArray("files") ?: throw ApiError(400, "badRequest", "missing file list")
        if (arr.length() == 0 || arr.length() > Protocol.MAX_FILES_PER_TRANSFER) {
            throw ApiError(400, "badRequest", "invalid file count")
        }
        val files = (0 until arr.length()).map { i ->
            val f = FileInfo.fromJson(arr.optJSONObject(i) ?: throw ApiError(400, "badRequest", "invalid file info"))
            if (!FILE_ID.matches(f.id) || f.name.isBlank()) throw ApiError(400, "badRequest", "invalid file info")
            f.copy(name = Util.sanitizeFileName(f.name))
        }
        purgeStale()
        val id = UUID.randomUUID().toString().replace("-", "")
        transfers[id] = Transfer(peer, files, now())
        return json(200, JSONObject().put("transferId", id).put("accepted", true))
    }

    private fun putFile(peer: Peer, tid: String, fid: String, session: IHTTPSession): Response {
        val t = transfers[tid] ?: throw ApiError(404, "notFound", "no such transfer")
        val desc = t.files.firstOrNull { it.id == fid } ?: throw ApiError(404, "notFound", "no such file")
        val declared = session.headers["content-length"]?.trim()?.toLongOrNull() ?: -1L
        if (declared < 0 && !session.headers["connection"].equals("close", ignoreCase = true)) {
            // Boyutu bilinmeyen gövde keep-alive bağlantıda güvenle okunamaz.
            throw ApiError(411, "lengthRequired", "content-length required")
        }
        // Aynı dosya yeniden gönderiliyorsa (özet uyuşmazlığı) önceki kopyayı kaldır.
        t.sinks.remove(fid)?.let { prev ->
            t.received.remove(fid)
            prev.delete()
        }
        val sink = try {
            sinks.create(desc.name, desc.mime, desc.size)
        } catch (e: Exception) {
            throw ApiError(500, "internal", "could not create the file: ${e.message}")
        }
        try {
            val sha = copy(session.inputStream, declared, sink) { done -> hooks.onProgress(peer.name, desc.name, done, desc.size) }
            sink.commit()
            t.received[fid] = ReceivedFile(desc.name, sink.location(), sink.written, desc.mime)
            t.sinks[fid] = sink
            return json(200, JSONObject().put("sha256", sha))
        } catch (e: Exception) {
            sink.delete()
            hooks.onFailed(peer.name, desc.name)
            throw ApiError(500, "internal", "could not receive the file: ${e.message}")
        }
    }

    /**
     * Gövdeyi akış halinde dosyaya yazar. Keep-alive bağlantıda akış kendiliğinden kapanmaz;
     * bu yüzden `Content-Length` belirtilmişse tam o kadar bayt okunur.
     */
    private fun copy(input: InputStream, declared: Long, sink: Sink, onProgress: (Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val out = sink.stream
        val buf = ByteArray(256 * 1024)
        var total = 0L
        var lastReport = 0L
        while (true) {
            if (declared >= 0 && total >= declared) break
            val want = if (declared >= 0) minOf(buf.size.toLong(), declared - total).toInt() else buf.size
            val n = input.read(buf, 0, want)
            if (n < 0) break
            if (n == 0) continue
            out.write(buf, 0, n)
            digest.update(buf, 0, n)
            total += n
            if (total - lastReport >= PROGRESS_STEP) {
                lastReport = total
                onProgress(total)
            }
        }
        out.flush()
        sink.written = total
        if (declared >= 0 && total != declared) throw IOException("size mismatch ($total / $declared)")
        onProgress(total)
        return Util.hex(digest.digest())
    }

    private fun done(peer: Peer, tid: String): Response {
        val t = transfers.remove(tid) ?: throw ApiError(404, "notFound", "no such transfer")
        val files = t.files.mapNotNull { f -> t.received[f.id] }
        hooks.onReceived(peer.name, files)
        return json(200, JSONObject().put("ok", true))
    }

    private fun cancel(peer: Peer, tid: String): Response {
        val t = transfers.remove(tid) ?: throw ApiError(404, "notFound", "no such transfer")
        discard(peer, t)
        return json(200, JSONObject().put("ok", true))
    }

    /** Aktarımın henüz tamamlanmamış dosyalarını siler ve arayüze bildirir. */
    private fun discard(peer: Peer, t: Transfer) {
        t.sinks.values.forEach { runCatching { it.delete() } }
        t.files.filter { !t.received.containsKey(it.id) }.forEach { hooks.onFailed(peer.name, it.name) }
    }

    private fun purgeStale() {
        val cutoff = now() - STALE_TRANSFER_MS
        transfers.entries.filter { it.value.createdAt < cutoff }.forEach { e ->
            if (transfers.remove(e.key, e.value)) discard(e.value.peer, e.value)
        }
    }

    private fun clipboard(peer: Peer, req: JSONObject): Response {
        val text = req.optString("text")
        if (text.codePointCount(0, text.length) > 100_000) throw ApiError(400, "badRequest", "text is too long")
        hooks.onClipboard(peer.name, text)
        return json(200, JSONObject().put("ok", true))
    }

    // ---- yardımcılar ----

    private fun readJson(session: IHTTPSession): JSONObject {
        val length = session.headers["content-length"]?.trim()?.toIntOrNull()
            ?: throw ApiError(400, "badRequest", "missing content-length")
        if (length < 0 || length > MAX_BODY_BYTES) throw ApiError(400, "badRequest", "body too large")
        val bytes = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = session.inputStream.read(bytes, off, length - off)
            if (n < 0) break
            off += n
        }
        if (off != length) throw ApiError(400, "badRequest", "incomplete body")
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw ApiError(400, "badRequest", "invalid json")
        }
    }

    private fun json(status: Int, body: JSONObject): Response =
        newFixedLengthResponse(status(status), "application/json; charset=utf-8", body.toString())

    private fun error(status: Int, code: String, message: String): Response =
        json(status, JSONObject().put("error", code).put("message", message))

    private fun status(code: Int): Response.Status = Response.Status.lookup(code)

    /** Devam eden aktarım sayısı (tanılama için). */
    fun activeTransfers(): Int = transfers.size

    private fun now(): Long = System.currentTimeMillis()

    companion object {
        const val PIN_TTL_MS = 120_000L
        const val STALE_TRANSFER_MS = 3_600_000L
        const val MAX_PENDING_PAIRS = 3
        const val MAX_FAILED_PINS = 20
        const val MAX_BODY_BYTES = 1 shl 20
        private const val PROGRESS_STEP = 512L * 1024
        private val FILE_ID = Regex("^[A-Za-z0-9_-]{1,128}$")
        private val TRANSFER_FILES = Regex("^/v1/transfer/([A-Za-z0-9_-]{1,64})/files/([A-Za-z0-9_-]{1,128})$")
        private val TRANSFER_DONE = Regex("^/v1/transfer/([A-Za-z0-9_-]{1,64})/done$")
        private val TRANSFER_CANCEL = Regex("^/v1/transfer/([A-Za-z0-9_-]{1,64})/cancel$")

        /** Tercih edilen kapı meşgulse sıradaki dokuzunu dener; olmazsa sistemden boş kapı ister. */
        fun start(
            identity: Identity,
            peers: PeerStore,
            sinks: SinkFactory,
            hooks: Hooks,
            preferred: Int = Protocol.DEFAULT_PORT,
        ): ReceiveServer {
            var last: IOException? = null
            for (port in preferred until preferred + 10) {
                try {
                    return create(identity, peers, sinks, hooks, port)
                } catch (e: BindException) {
                    last = e
                }
            }
            try {
                return create(identity, peers, sinks, hooks, 0)
            } catch (e: BindException) {
                throw last ?: e
            }
        }

        private fun create(identity: Identity, peers: PeerStore, sinks: SinkFactory, hooks: Hooks, port: Int): ReceiveServer {
            val server = ReceiveServer(identity, peers, sinks, hooks, port)
            server.makeSecure(identity.serverContext().serverSocketFactory, null)
            server.start(SOCKET_TIMEOUT_MS, false)
            return server
        }

        private const val SOCKET_TIMEOUT_MS = 60_000
    }
}
