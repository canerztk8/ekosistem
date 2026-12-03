package com.caner.ekosistem.core

import okhttp3.OkHttpClient
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Sertifika sabitlemeli HTTPS istemcisi. Parmak izi yoksa eşleşme adımı için her sertifikaya güvenilir. */
object Https {
    fun newClient(fingerprint: String?, readTimeoutSec: Long = 120): OkHttpClient {
        val trust = PinnedTrustManager(fingerprint?.takeIf { it.isNotBlank() })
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

class PinnedTrustManager(private val fingerprint: String?) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("client certificates are not used")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val expected = fingerprint ?: return
        val leaf = chain.firstOrNull() ?: throw CertificateException("no certificate")
        if (!Util.sha256Hex(leaf.encoded).equals(expected, ignoreCase = true)) {
            throw CertificateException("the device certificate changed (fingerprint mismatch)")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
