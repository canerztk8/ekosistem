package com.caner.ekosistem.core

import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * HTTPS istemcileri. Eşleşmiş cihaza giden her istek sertifika parmak izine sabitlenir
 * ([newClient]); boş ya da geçersiz parmak iziyle istemci **oluşturulamaz** (açıkgenel güven).
 * Parmak izinin henüz bilinmediği eşleşme öncesi adımlar için ayrı, adıyla bellik [newPairingClient]
 * kullanılır: orada güven, PIN ve iki ekrandaki doğrulama kodundan gelir.
 */
object Https {
    fun newClient(fingerprint: String, readTimeoutSec: Long = 120): OkHttpClient {
        val fp = fingerprint.trim().lowercase()
        require(Protocol.isFingerprint(fp)) { "a valid certificate fingerprint is required" }
        return build(PinnedTrustManager(fp), readTimeoutSec)
    }

    /** Yalnızca `/v1/info`, `/v1/pair/start`, `/v1/pair` ve `/v1/pair/verify` için; dosya aktarımında kullanılmaz. */
    fun newPairingClient(readTimeoutSec: Long = 30): OkHttpClient = build(PairingTrustManager, readTimeoutSec)

    private fun build(trust: X509TrustManager, readTimeoutSec: Long): OkHttpClient {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/** Yalnızca beklenen parmak izindeki sunucu sertifikasına güvenir; başka her sertifikaya kapalıdır. */
class PinnedTrustManager(private val fingerprint: String) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("client certificates are not used")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("no certificate")
        if (!MessageDigest.isEqual(Util.sha256Hex(leaf.encoded).toByteArray(), fingerprint.toByteArray())) {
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
