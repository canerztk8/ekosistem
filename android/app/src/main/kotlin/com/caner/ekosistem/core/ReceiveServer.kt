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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Protokol hata yanıtı: `{"error": kod, "message": açıklama}`. */
class ApiError(val status: Int, val code: String, message: String) : IOException(message)

/**
 * Telefonun alıcı tarafı: docs/PROTOCOL.md uç noktalarını sunar (HTTPS, NanoHTTPD).
 * Uygulama ekranı açıkken ya da "Arka planda al" açıkken çalışır.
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

        /**
         * Doğrulama kodu ekranda gösterilir; kullanıcı iki ekrandaki kodun aynı olduğunu
         * onaylarsa true döner. Varsayılan red: arayüz sormazsa eşleşme yapılmaz.
         */
        fun onPairVerify(peerName: String, code: String): Boolean = false

        fun onPaired(peer: Peer) {}

        /** Karşı cihaz eşleşmeyi kaldırdı; kayıt burada da silindi. */
        fun onUnpaired(peer: Peer) {}

        /** Eşleşmiş cihaz geçerli sırrıyla bağlandı: bizi hâlâ tanıyor demektir. */
        fun onAuthenticated(peer: Peer) {}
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

        /** Dosyaların yazılacağı diskteki boş alan (bayt); bilinmiyorsa null ve denetim atlanır. */
        fun freeBytes(): Long? = null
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

        /** Dosyanın kaydedildiği tür; bildirilenden farklı olabilir. Null: bildirilen tür. */
        val storedMime: String? get() = null
    }

    data class ReceivedFile(val name: String, val location: String, val size: Long, val mime: String)

    class Transfer(val peer: Peer, val files: List<FileInfo>) {
        /** Son dosyanın başladığı ya da bittiği an. */
        @Volatile
        var lastActivity: Long = System.currentTimeMillis()

        /** Şu anda yazılan dosya sayısı; büyük bir dosya sürerken aktarım bayat sayılmaz. */
        val active = AtomicInteger()

        /** Gönderen iptal etti; o anda yazılan dosya da saklanmaz. */
        @Volatile
        var cancelled = false
        val received = ConcurrentHashMap<String, ReceivedFile>()
        val sinks = ConcurrentHashMap<String, Sink>()
    }

    private class PendingPair(val pin: String, val peerId: String, val peerName: String, val platform: String, val expiresAt: Long)

    /** PIN doğru girildi, doğrulama kodu bekleniyor; taahhüte göre saklanır. */
    private class PendingVerify(
        val peerId: String,
        val peerName: String,
        val platform: String,
        val initiatorFp: String,
        val ephemeral: Pairing.Ephemeral,
        val expiresAt: Long,
    )

    private val pending = HashMap<String, PendingPair>()
    private val verify = HashMap<String, PendingVerify>()
    private val transfers = ConcurrentHashMap<String, Transfer>()
    /** IP başına eşleşme başlatma zamanları (ms); spam sınırı için. */
    private val pairStarts = ConcurrentHashMap<String, MutableList<Long>>()
    private var failedPins = 0
    private var failedPinsSince = 0L

    /** Göndereni kaybolmuş aktarımları ve süresi dolmuş kayıtları temizler. */
    private val janitor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ekosistem-janitor").apply { isDaemon = true }
    }

    /**
     * İstek gövdesi. Yanıt gövde okunmadan verilirse (ör. yetkisiz istek) kalan baytlar aynı bağlantıdaki
     * sonraki isteğin başlangıcı sanılır; bu yüzden kalan kısım okunup atılır ya da bağlantı kapatılır.
     */
    private class Body(session: IHTTPSession) {
        private val input = session.inputStream

        /** `Content-Length`; başlık yoksa ya da bozuksa -1. */
        val declared: Long = session.headers["content-length"]?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: -1L
        private val closes = session.headers["connection"].equals("close", ignoreCase = true)
        private val unsized = declared < 0 && (session.headers.containsKey("transfer-encoding") || closes)
        private var consumed = 0L

        /** Boyutu bilinmeyen gövde yalnızca bağlantı istekle birlikte kapanacaksa okunabilir. */
        val readable: Boolean get() = declared >= 0 || closes

        fun read(buf: ByteArray, off: Int, len: Int): Int =
            input.read(buf, off, len).also { if (it > 0) consumed += it }

        /** Bağlantı sonraki istek için temiz mi; küçük kalanlar okunup atılır. */
        fun finish(): Boolean {
            if (declared < 0) return !unsized
            if (declared - consumed > MAX_DRAIN_BYTES) return false
            val buf = ByteArray(8 * 1024)
            return try {
                while (consumed < declared) {
                    if (read(buf, 0, minOf(buf.size.toLong(), declared - consumed).toInt()) < 0) return false
                }
                true
            } catch (e: IOException) {
                false
            }
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.substringBefore('?').trimEnd('/')
        val body = Body(session)
        val response = try {
            dispatch(session, path, body)
        } catch (e: ApiError) {
            error(e.status, e.code, e.message ?: "")
        } catch (e: Exception) {
            error(500, "internal", e.message ?: e.javaClass.simpleName)
        }
        if (!body.finish()) response.closeConnection(true)
        return response
    }

    /** Kapanırken tamamlanan dosyalar yine bildirilir; dosyalar diskte duruyor. */
    override fun stop() {
        janitor.shutdownNow()
        super.stop()
        transfers.keys.toList().forEach { id -> transfers.remove(id)?.let(::reportReceived) }
    }

    private fun dispatch(session: IHTTPSession, path: String, body: Body): Response {
        val m = session.method
        return when {
            path == "/v1/info" && m == Method.GET -> {
                val peerId = session.parameters["peer"]?.firstOrNull()
                val paired = peerId != null && peers.get(peerId) != null
                json(200, infoJson(paired))
            }
            path == "/v1/pair/start" && m == Method.POST -> pairStart(session, readJson(body))
            path == "/v1/pair" && m == Method.POST -> pair(readJson(body))
            path == "/v1/pair/verify" && m == Method.POST -> pairVerify(readJson(body))
            else -> {
                val peer = authenticate(session) ?: throw ApiError(401, "unauthorized", "not a paired device")
                hooks.onAuthenticated(peer)
                authorized(m, path, peer, body)
            }
        }
    }

    private fun infoJson(paired: Boolean): JSONObject = JSONObject()
        .put("id", identity.id)
        .put("name", identity.name)
        .put("platform", Protocol.PLATFORM)
        .put("version", Protocol.VERSION)
        .put("paired", paired)

    private fun authorized(m: Method, path: String, peer: Peer, body: Body): Response {
        if (path == "/v1/health" && m == Method.GET) return json(200, JSONObject().put("ok", true))
        if (path == "/v1/transfer/prepare" && m == Method.POST) return prepare(peer, readJson(body))
        if (path == "/v1/clipboard" && m == Method.POST) return clipboard(peer, readJson(body))
        if (path == "/v1/unpair" && m == Method.POST) return unpair(peer)
        val files = TRANSFER_FILES.matchEntire(path)
        if (files != null && m == Method.PUT) return putFile(peer, files.groupValues[1], files.groupValues[2], body)
        val done = TRANSFER_DONE.matchEntire(path)
        if (done != null && m == Method.POST) return done(peer, done.groupValues[1])
        val cancel = TRANSFER_CANCEL.matchEntire(path)
        if (cancel != null && m == Method.POST) return cancel(peer, cancel.groupValues[1])
        throw ApiError(404, "notFound", "")
    }

    // ---- eşleşme ----

    private fun pairStart(session: IHTTPSession, req: JSONObject): Response {
        val id = req.optString("id")
        val name = req.optString("name")
        val platform = req.optString("platform")
        validatePeerFields(id, name, platform)
        if (pairBlocked()) throw ApiError(429, "tooManyRequests", "")
        if (!allowPairStart(session.remoteIpAddress ?: "")) throw ApiError(429, "tooManyRequests", "")
        val pin = synchronized(pending) {
            pending.entries.removeAll { it.value.expiresAt < now() }
            // Aynı cihazın yeni isteği eskisinin yerine geçer; ekranda yalnız son kod görünür.
            pending.entries.removeAll { it.value.peerId == id }
            if (pending.size >= MAX_PENDING_PAIRS) throw ApiError(429, "tooManyRequests", "")
            var p = Util.newPin()
            while (p in pending) p = Util.newPin()
            pending[p] = PendingPair(p, id, name, platform, now() + PIN_TTL_MS)
            p
        }
        hooks.onPairRequest(name, pin)
        return json(200, JSONObject().put("pinRequired", true))
    }

    /** Bir IP, `PAIR_START_WINDOW_MS` içinde en fazla `MAX_PAIR_STARTS_PER_IP` kez eşleşme başlatabilir. */
    private fun allowPairStart(ip: String): Boolean {
        if (ip.isEmpty()) return true
        val now = now()
        val starts = pairStarts.computeIfAbsent(ip) { mutableListOf() }
        synchronized(starts) {
            starts.removeAll { it < now - PAIR_START_WINDOW_MS }
            if (starts.size >= MAX_PAIR_STARTS_PER_IP) return false
            starts.add(now)
            return true
        }
    }

    /**
     * PIN doğru girildi: taahhüt (commit) zorunludur. Yanıtta sır yoktur; yalnızca bu tarafın anlık
     * anahtarı ve nonce'ı döner. Eşleşme `/v1/pair/verify` ile kullanıcı onayından sonra tamamlanır.
     */
    private fun pair(req: JSONObject): Response {
        val id = req.optString("id")
        val name = req.optString("name")
        val platform = req.optString("platform")
        validatePeerFields(id, name, platform)
        val pin = req.optString("pin").trim()
        if (pin.length != 6 || !pin.all { it in '0'..'9' }) throw ApiError(401, "unauthorized", "")
        // Eski istemciler taahhüt göndermez; güvenli olmayan akışa düşülmez (aşağı-çekme saldırısı).
        val commit = req.optString("commit").trim().lowercase()
        if (Pairing.parseHex(commit, 32) == null) {
            throw ApiError(400, "updateRequired", "update Ekosistem on this device to pair")
        }
        val initiatorFp = req.optString("certFp").trim().lowercase()
        if (!Protocol.isFingerprint(initiatorFp)) throw ApiError(400, "badRequest", "invalid certFp")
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
        val ephemeral = Pairing.Ephemeral()
        synchronized(verify) {
            verify.entries.removeAll { it.value.expiresAt < now() || it.value.peerId == id }
            if (verify.size >= MAX_PENDING_PAIRS) throw ApiError(429, "tooManyRequests", "")
            verify[commit] = PendingVerify(id, name, platform, initiatorFp, ephemeral, now() + VERIFY_TTL_MS)
        }
        return json(
            200,
            JSONObject()
                .put("id", identity.id)
                .put("name", identity.name)
                .put("platform", Protocol.PLATFORM)
                .put("certFp", identity.fingerprint)
                .put("publicKey", Util.hex(ephemeral.publicKey))
                .put("nonce", Util.hex(ephemeral.nonce)),
        )
    }

    /**
     * Başlatan, anlık genel anahtarını açıklar. İki taraf aynı kodu hesaplar; kullanıcı bu ekranda
     * "kod aynı" derse eşleşme kaydedilir ve sır iki tarafta da aynı girdilerden türetilir.
     */
    private fun pairVerify(req: JSONObject): Response {
        val commit = req.optString("commit").trim().lowercase()
        val entry = synchronized(verify) {
            verify.entries.removeAll { it.value.expiresAt < now() }
            verify.remove(commit)
        } ?: throw ApiError(401, "unauthorized", "")
        if (entry.peerId != req.optString("id")) throw ApiError(401, "unauthorized", "")
        val publicKey = Pairing.parseHex(req.optString("publicKey"), 65)
        val nonce = Pairing.parseHex(req.optString("nonce"), 32)
        val commitBytes = Pairing.parseHex(commit, 32)
        if (publicKey == null || nonce == null || commitBytes == null) {
            throw ApiError(400, "badRequest", "invalid key or nonce")
        }
        // Taahhüt, başlatanın genel anahtarını görmeden önce verilmiş olmalı.
        if (!MessageDigest.isEqual(Pairing.commitOf(publicKey, nonce), commitBytes)) {
            throw ApiError(400, "badRequest", "commitment mismatch")
        }
        val shared = try {
            entry.ephemeral.agree(publicKey)
        } catch (e: Exception) {
            throw ApiError(400, "badRequest", "invalid public key")
        }
        val code = Pairing.code(shared, nonce, entry.ephemeral.nonce, entry.initiatorFp, identity.fingerprint)
        val confirmed = hooks.onPairVerify(entry.peerName, code)
        if (!confirmed) throw ApiError(409, "declined", "")
        val secret = Pairing.secret(
            shared, nonce, entry.ephemeral.nonce, entry.initiatorFp, identity.fingerprint, entry.peerId, identity.id,
        )
        val fresh = Peer(
            id = entry.peerId,
            name = entry.peerName,
            platform = entry.platform,
            fingerprint = entry.initiatorFp,
            secret = secret,
            pairedAt = now(),
        )
        hooks.onPaired(peers.add(fresh))
        return json(200, JSONObject().put("ok", true))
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
            f.copy(name = Util.sanitizeFileName(f.name))
        }
        if (!Protocol.isFileListValid(files)) throw ApiError(400, "badRequest", "invalid file info")
        // Disk doluysa aktarıma başlanmaz: yarım kalan dosya ve boşuna harcanan trafik engellenir.
        val required = Protocol.totalSize(files.map { it.size } + MIN_FREE_BYTES)
        val free = sinks.freeBytes()
        if (free != null && free < required) throw ApiError(507, "insufficientStorage", "")
        purgeStale()
        val id = UUID.randomUUID().toString().replace("-", "")
        transfers[id] = Transfer(peer, files)
        return json(200, JSONObject().put("transferId", id).put("accepted", true))
    }

    private fun putFile(peer: Peer, tid: String, fid: String, body: Body): Response {
        // Aktarımı yalnız sahibi olan cihaz kullanabilir.
        val t = transfers[tid]?.takeIf { it.peer.id == peer.id } ?: throw ApiError(404, "notFound", "no such transfer")
        val desc = t.files.firstOrNull { it.id == fid } ?: throw ApiError(404, "notFound", "no such file")
        // Boyutu bilinmeyen gövde keep-alive bağlantıda güvenle okunamaz.
        if (!body.readable) throw ApiError(411, "lengthRequired", "content-length required")
        // Bildirilenden büyük gövde reddedilir: eşleşmiş cihaz bile diski dolduramaz.
        if (body.declared >= 0 && body.declared != desc.size) {
            throw ApiError(400, "badRequest", "content-length does not match the announced size")
        }
        t.active.incrementAndGet()
        try {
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
                val sha = copy(body, desc.size, sink) { done ->
                    // Aktarım dosya gelirken iptal edildiyse kalanı beklemeden bırakılır.
                    if (t.cancelled) throw ApiError(404, "notFound", "no such transfer")
                    hooks.onProgress(peer.displayName, desc.name, done, desc.size)
                }
                sink.commit()
                t.sinks[fid] = sink
                if (t.cancelled) throw ApiError(404, "notFound", "no such transfer")
                t.received[fid] = ReceivedFile(desc.name, sink.location(), sink.written, sink.storedMime ?: desc.mime)
                return json(200, JSONObject().put("sha256", sha))
            } catch (e: Exception) {
                sink.delete()
                hooks.onFailed(peer.displayName, desc.name)
                throw e as? ApiError ?: ApiError(500, "internal", "could not receive the file: ${e.message}")
            }
        } finally {
            t.lastActivity = now()
            t.active.decrementAndGet()
        }
    }

    /**
     * Gövdeyi akış halinde dosyaya yazar. Keep-alive bağlantıda akış kendiliğinden kapanmaz;
     * bu yüzden tam olarak bildirilen boyut kadar bayt okunur.
     */
    private fun copy(body: Body, size: Long, sink: Sink, onProgress: (Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val out = sink.stream
        val buf = ByteArray(256 * 1024)
        var total = 0L
        var lastReport = 0L
        while (total < size) {
            val n = body.read(buf, 0, minOf(buf.size.toLong(), size - total).toInt())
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
        if (total != size) throw IOException("size mismatch ($total / $size)")
        onProgress(total)
        return Util.hex(digest.digest())
    }

    private fun takeTransfer(peer: Peer, tid: String): Transfer {
        val t = transfers[tid]?.takeIf { it.peer.id == peer.id && transfers.remove(tid, it) }
        return t ?: throw ApiError(404, "notFound", "no such transfer")
    }

    private fun done(peer: Peer, tid: String): Response {
        reportReceived(takeTransfer(peer, tid))
        return json(200, JSONObject().put("ok", true))
    }

    /** Aktarımda tamamlanan dosyaları bildirir; hiçbiri tamamlanmadıysa sessiz kalır. */
    private fun reportReceived(t: Transfer) {
        val files = t.files.mapNotNull { f -> t.received[f.id] }
        if (files.isNotEmpty()) hooks.onReceived(t.peer.displayName, files)
    }

    private fun cancel(peer: Peer, tid: String): Response {
        discard(takeTransfer(peer, tid))
        return json(200, JSONObject().put("ok", true))
    }

    /** İptal edilen aktarımın dosyalarını siler ve arayüze bildirir. */
    private fun discard(t: Transfer) {
        t.cancelled = true
        t.sinks.values.forEach { runCatching { it.delete() } }
        t.files.forEach { hooks.onFailed(t.peer.displayName, it.name) }
    }

    /**
     * Uzun süre hiç dosya gelmeyen aktarımları kapatır. Tamamlanan dosyalar saklanır ve kullanıcıya
     * bildirilir: gönderen kaybolmuş olsa da dosyalar telefona inmiştir.
     */
    private fun purgeStale() {
        val cutoff = now() - TRANSFER_IDLE_MS
        transfers.entries.filter { it.value.active.get() == 0 && it.value.lastActivity < cutoff }.forEach { e ->
            if (transfers.remove(e.key, e.value)) reportReceived(e.value)
        }
        synchronized(pending) { pending.entries.removeAll { it.value.expiresAt < now() } }
        synchronized(verify) { verify.entries.removeAll { it.value.expiresAt < now() } }
        pairStarts.entries.removeAll { (_, starts) ->
            synchronized(starts) { starts.none { it >= now() - PAIR_START_WINDOW_MS } }
        }
    }

    /** Karşı cihaz eşleşmeyi kaldırdı. Yoksa telefon "Eşleşmiş" gösterir ama her gönderim reddedilir. */
    private fun unpair(peer: Peer): Response {
        peers.remove(peer.id)
        hooks.onUnpaired(peer)
        return json(200, JSONObject().put("ok", true))
    }

    private fun clipboard(peer: Peer, req: JSONObject): Response {
        val text = req.optString("text")
        if (text.codePointCount(0, text.length) > Protocol.MAX_TEXT_CHARS) throw ApiError(400, "badRequest", "text is too long")
        hooks.onClipboard(peer.displayName, text)
        return json(200, JSONObject().put("ok", true))
    }

    // ---- yardımcılar ----

    private fun readJson(body: Body): JSONObject {
        if (body.declared < 0) throw ApiError(400, "badRequest", "missing content-length")
        if (body.declared > MAX_BODY_BYTES) throw ApiError(400, "badRequest", "body too large")
        val length = body.declared.toInt()
        val bytes = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = body.read(bytes, off, length - off)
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

    /** NanoHTTPD 507 gibi bazı kodları tanımaz (`lookup` null döner); onlar için durum satırı elle verilir. */
    private fun status(code: Int): Response.IStatus = Response.Status.lookup(code) ?: object : Response.IStatus {
        override fun getRequestStatus() = code
        override fun getDescription() = "$code Error"
    }

    /** Devam eden aktarım sayısı (tanılama için). */
    fun activeTransfers(): Int = transfers.size

    private fun now(): Long = System.currentTimeMillis()

    companion object {
        const val PIN_TTL_MS = 120_000L
        /** Doğrulama kodunun girilmesi için verilen süre. */
        const val VERIFY_TTL_MS = 120_000L
        /** Bu süre hiç dosya gelmeyen aktarım kapatılır. */
        const val TRANSFER_IDLE_MS = 15 * 60_000L
        private const val JANITOR_PERIOD_SEC = 60L
        /** Okunmadan yanıtlanan gövdenin bu kadarı okunup atılır; fazlası için bağlantı kapatılır. */
        private const val MAX_DRAIN_BYTES = 1L shl 20
        const val MAX_PENDING_PAIRS = 3
        /** Ardışık hatalı PIN sayısı; aşılırsa 10 dakika eşleşme kapatılır. */
        const val MAX_FAILED_PINS = 5
        /** Bir IP 10 dakikada en fazla bu kadar eşleşme başlatabilir. */
        const val MAX_PAIR_STARTS_PER_IP = 6
        const val PAIR_START_WINDOW_MS = 600_000L
        /** Aktarım başlangıcında diskte en az bu kadar boş alan kalmalıdır. */
        const val MIN_FREE_BYTES = 200L * 1024 * 1024
        const val MAX_BODY_BYTES = Protocol.MAX_JSON_BODY_BYTES
        private const val PROGRESS_STEP = 512L * 1024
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
            server.start(SOCKET_TIMEOUT_MS, true)
            server.janitor.scheduleWithFixedDelay(
                { runCatching { server.purgeStale() } },
                JANITOR_PERIOD_SEC,
                JANITOR_PERIOD_SEC,
                TimeUnit.SECONDS,
            )
            return server
        }

        /** Bu süre hiç veri gelmeyen bağlantı kapanır; yarım kalan dosya bu sırada silinir. */
        const val SOCKET_TIMEOUT_MS = 60_000
    }
}
