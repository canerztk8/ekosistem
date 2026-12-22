package com.caner.ekosistem.core

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Cihaz kimliği: kalıcı kimlik numarası + kendinden imzalı sunucu sertifikası.
 * Sertifikanın SHA-256 özeti (parmak izi) eşleşme sırasında karşı tarafa verilir ve
 * sonraki her bağlantıda doğrulanır; bu yüzden sertifika hiçbir zaman değişmemelidir.
 */
class Identity(
    val id: String,
    @Volatile var name: String,
    val cert: X509Certificate,
    val key: PrivateKey,
    /**
     * Sertifika dosyası vardı ama okunamadı ve yenisi üretildi. Eski parmak izi geçersiz olduğu için
     * bütün eşleşmeler karşı tarafta "sertifika değişti" diye reddedilir; kullanıcıya bildirilmelidir.
     */
    val regenerated: Boolean = false,
) {
    val fingerprint: String by lazy { Util.sha256Hex(cert.encoded) }

    /** Sunucu (alıcı) tarafı için TLS bağlamı. */
    fun serverContext(): SSLContext {
        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("ekosistem", key, KS_PASSWORD, arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, KS_PASSWORD)
        }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    companion object {
        private const val KS_FILE = "identity.p12"
        private const val ID_FILE = "identity.id"
        private val KS_PASSWORD = "ekosistem".toCharArray()

        fun loadOrCreate(dir: File, name: String): Identity {
            dir.mkdirs()
            val idFile = File(dir, ID_FILE)
            val id = if (idFile.exists() && idFile.readText().trim().isNotEmpty()) {
                idFile.readText().trim()
            } else {
                UUID.randomUUID().toString().also { idFile.writeText(it) }
            }
            val ksFile = File(dir, KS_FILE)
            var regenerated = false
            var pair = if (ksFile.exists()) load(ksFile) else null
            if (pair == null) {
                if (ksFile.exists()) {
                    // Bozuk dosyanın üzerine yazılmaz; yenisi üretilir ve durum arayüze bildirilir.
                    runCatching { ksFile.renameTo(File(dir, "$KS_FILE.corrupt-${System.currentTimeMillis()}")) }
                    regenerated = true
                }
                pair = generate(id)
                save(ksFile, pair)
            }
            return Identity(id, name, pair.first, pair.second, regenerated)
        }

        private fun generate(id: String): Pair<X509Certificate, PrivateKey> {
            val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(256) }
            val kp = kpg.generateKeyPair()
            val now = System.currentTimeMillis()
            val notBefore = Date(now - DAY_MILLIS)
            val notAfter = Date(now + 30L * 365 * DAY_MILLIS)
            val subject = X500Name("CN=Ekosistem $id")
            val serial = BigInteger(64, SecureRandom()).add(BigInteger.ONE)
            val builder = JcaX509v3CertificateBuilder(subject, serial, notBefore, notAfter, subject, kp.public)
            builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment))
            builder.addExtension(
                Extension.extendedKeyUsage, false,
                ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth),
            )
            val signer = JcaContentSignerBuilder("SHA256withECDSA").build(kp.private)
            val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))
            return cert to kp.private
        }

        private fun save(file: File, pair: Pair<X509Certificate, PrivateKey>) {
            val ks = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("ekosistem", pair.second, KS_PASSWORD, arrayOf(pair.first))
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { ks.store(it, KS_PASSWORD) }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }

        private fun load(file: File): Pair<X509Certificate, PrivateKey>? = try {
            val ks = KeyStore.getInstance("PKCS12")
            FileInputStream(file).use { ks.load(it, KS_PASSWORD) }
            val key = ks.getKey("ekosistem", KS_PASSWORD) as? PrivateKey ?: return null
            val cert = ks.getCertificate("ekosistem") as? X509Certificate ?: return null
            cert to key
        } catch (e: Exception) {
            null
        }

        private const val DAY_MILLIS = 24L * 3600 * 1000
    }
}
