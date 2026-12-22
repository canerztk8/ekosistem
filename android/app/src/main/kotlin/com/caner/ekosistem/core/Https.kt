package com.caner.ekosistem.core

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.net.Proxy
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * HTTPS istemcileri. Eşleşmiş cihaza giden her istek sertifika parmak izine sabitlenir
 * ([newClient]); boş ya da geçersiz parmak iziyle istemci **oluşturulamaz** (açıkgenel güven).
 * Parmak izinin henüz bilinmediği eşleşme öncesi adımlar için ayrı, adıyla belli [newPairingClient]
 * kullanılır: orada güven, PIN ve iki ekrandaki doğrulama kodundan gelir.
 */
object Https {
    fun newClient(
        fingerprint: String,
        readTimeoutSec: Long = 120,
        callTimeoutMs: Long = 0,
        sockets: SocketFactory? = null,
    ): OkHttpClient {
        val fp = fingerprint.trim().lowercase()
        require(Protocol.isFingerprint(fp)) { "a valid certificate fingerprint is required" }
        return build(PinnedTrustManager(fp), readTimeoutSec, callTimeoutMs, sockets)
    }

    /** Yalnızca `/v1/info`, `/v1/pair/start`, `/v1/pair` ve `/v1/pair/verify` için; dosya aktarımında kullanılmaz. */
    fun newPairingClient(
        readTimeoutSec: Long = PAIR_READ_TIMEOUT_SEC,
        callTimeoutMs: Long = 0,
        sockets: SocketFactory? = null,
    ): OkHttpClient = build(PairingTrustManager, readTimeoutSec, callTimeoutMs, sockets)

    /** Karşı tarafta kullanıcının kodu onaylaması bu süre içinde beklenir ([Pairing.CONFIRM_TIMEOUT_MS] daha kısadır). */
    const val PAIR_READ_TIMEOUT_SEC = 30L

    private fun build(trust: X509TrustManager, readTimeoutSec: Long, callTimeoutMs: Long, sockets: SocketFactory?): OkHttpClient {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder()
            // Cihazlar aynı yerel ağdadır; sistemde ayarlı bir vekil sunucu onlara ulaşamaz.
            .proxy(Proxy.NO_PROXY)
            .apply { sockets?.let { socketFactory(it) } }
            .sslSocketFactory(ssl.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .connectionPool(ConnectionPool(1, 30, TimeUnit.SECONDS))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }
}

/** Yalnızca beklenen parmak izindeki sunucu sertifikasına güvenir; başka her sertifikaya kapalıdır. */
class PinnedTrustManager(private val fingerprint: String) : X509TrustManager {
    /** Sunucu başka bir sertifika gösterdi. TLS kitaplığı özel durumu sarıp nedenini gizleyebildiği için ayrıca tutulur. */
    @Volatile
    var mismatch = false
        private set

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("client certificates are not used")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("no certificate")
        if (!MessageDigest.isEqual(Util.sha256Hex(leaf.encoded).toByteArray(), fingerprint.toByteArray())) {
            mismatch = true
            throw CertificateException("the device certificate changed (fingerprint mismatch)")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Eşleşme öncesi adımlar: kimlik doğrulaması PIN + doğrulama kodu ile yapılır, sertifikayla değil. */
private object PairingTrustManager : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("client certificates are not used")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
