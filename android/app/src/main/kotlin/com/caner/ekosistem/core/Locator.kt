package com.caner.ekosistem.core

import okhttp3.OkHttpClient
import java.net.InetAddress
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** Eşleşmiş bir cihazın aranmasının sonucu. */
sealed interface Located {
    data class Ready(val at: Endpoint) : Located

    /** Cihaz yanıt verdi ama eşleşmeyi tanımıyor. */
    data object PairingLost : Located
    data object NotFound : Located
}

/**
 * Bir cihaza ulaşılabilen adresi arar: adayların hepsi aynı anda yoklanır, ilk uygun yanıt kullanılır.
 * Yoklamalar bloke eder; ana iş parçacığından çağrılmaz.
 */
class Locator(
    private val myId: String,
    /** Yerel ağa bağlanan soketler (bkz. LanNetwork); null ise varsayılan ağ kullanılır. */
    private val sockets: (InetAddress) -> SocketFactory? = { null },
) {
    /**
     * Eşleşmeyi tanıyan ilk adres. Adaylardan biri başka bir cihaza ait olabileceğinden (adresler
     * değişir) kimlik de denetlenir.
     */
    fun locatePaired(peer: Peer, candidates: List<Endpoint>): Located {
        var result: Located = Located.NotFound
        race(candidates, { probePaired(peer, it) }) { found ->
            if (found != Located.NotFound) result = found
            found is Located.Ready
        }
        return result
    }

    /** Eşleşme adımı için: sertifika henüz bilinmediğinden yalnız kimlik denetlenir. */
    fun locate(deviceId: String, candidates: List<Endpoint>): Endpoint? {
        var result: Endpoint? = null
        race(candidates, { at -> at.takeIf { identify(it)?.id == deviceId } }) { found ->
            result = found
            found != null
        }
        return result
    }

    /** Bu adreste çalışan Ekosistem; yanıt yoksa null. */
    fun identify(at: Endpoint): DeviceInfo? = try {
        probe(Https.newPairingClient(callTimeoutMs = PROBE_TIMEOUT_MS, sockets = sockets(at.host)), at, null) { it.info(myId) }
            .takeIf { it.id.isNotEmpty() }
    } catch (e: Exception) {
        null
    }

    private fun probePaired(peer: Peer, at: Endpoint): Located {
        try {
            val client = Https.newClient(peer.fingerprint, callTimeoutMs = PROBE_TIMEOUT_MS, sockets = sockets(at.host))
            return probe(client, at, peer.secret) { sender ->
                // `info` herkese açıktır; sırrın hâlâ geçerli olduğunu yalnız yetkili istek gösterir.
                if (sender.info(myId).id == peer.id) {
                    sender.health()
                    Located.Ready(at)
                } else {
                    Located.NotFound
                }
            }
        } catch (e: SenderException) {
            return when {
                e.kind == SendError.CERT_CHANGED -> {
                    // Adres artık başka bir cihazın olabilir; yalnız aynı kimlik "yenilenmiş" sayılır.
                    if (identify(at)?.id == peer.id) Located.PairingLost else Located.NotFound
                }
                e.kind == SendError.PAIRING_LOST -> Located.PairingLost
                // Kimliği ve sertifikası doğrulanmış cihaz başka bir hata verdi: gönderim yine denenir.
                e.status != 0 -> Located.Ready(at)
                else -> Located.NotFound
            }
        } catch (e: Exception) {
            return Located.NotFound
        }
    }

    private fun <T> probe(client: OkHttpClient, at: Endpoint, secret: String?, block: (Sender) -> T): T {
        val sender = Sender(client, at.host, at.port, secret)
        try {
            return block(sender)
        } finally {
            sender.close()
        }
    }

    /** `accept` true dönene ya da bütün yoklamalar bitene kadar sonuçları sırayla verir. */
    private fun <T> race(candidates: List<Endpoint>, probe: (Endpoint) -> T, accept: (T) -> Boolean) {
        val service = ExecutorCompletionService<T>(pool)
        candidates.forEach { at -> service.submit { probe(at) } }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROBE_TIMEOUT_MS * 3 + 1000)
        repeat(candidates.size) {
            val done = service.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return
            if (accept(done.get())) return
        }
    }

    private companion object {
        const val PROBE_TIMEOUT_MS = 3_000L
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "ekosistem-probe").apply { isDaemon = true } }
    }
}
