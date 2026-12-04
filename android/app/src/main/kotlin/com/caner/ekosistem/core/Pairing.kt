package com.caner.ekosistem.core

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * Eşleşme kriptografisi (protokol v2). Windows tarafındaki `core/src/pairing.rs` ile **bayt bayt**
 * aynı türetmeleri yapar; iki taraf da ekranda gösterilen 6 basamaklı kodu ortak ECDH sırrından
 * hesaplar. Sır ağda hiç iletilmez.
 *
 * - Taahhüt: `SHA-256(genel anahtar ‖ nonce)`; karşı tarafın anahtarı görülmeden önce gönderilir.
 * - Kod: `SHA-256("ekosistem-pair-code-v2" ‖ shared ‖ nonceI ‖ nonceR ‖ fpI ‖ fpR)` ilk 8 baytı
 *   (büyük uçlu) mod 1.000.000, altı basamak.
 * - Sır: aynı girdiler `"ekosistem-pair-secret-v2"` etiketiyle, ardından kimlikler (u32 LE uzunluk
 *   öneki ile) özetlenir; 64 onaltılık karakter.
 */
object Pairing {
    private const val CODE_LABEL = "ekosistem-pair-code-v2"
    private const val SECRET_LABEL = "ekosistem-pair-secret-v2"

    /** Alıcı tarafta kullanıcının kodu onaylaması için beklenecek üst sınır. */
    const val CONFIRM_TIMEOUT_MS = 20_000L

    private val secureRandom = SecureRandom()

    /** secp256r1 (NIST P-256) parametreleri. */
    private val p256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
    }

    /** Eşleşme tarafının anlık P-256 anahtarı; ortak sır yalnızca [agree] ile açığa çıkar. */
    class Ephemeral {
        private val privateKey: PrivateKey
        private var used = false

        /** X9.62 sıkıştırılmamış genel anahtar: `04 ‖ x ‖ y` (65 bayt). */
        val publicKey: ByteArray

        val nonce: ByteArray = ByteArray(32).also { secureRandom.nextBytes(it) }

        init {
            val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            val pair = generator.generateKeyPair()
            privateKey = pair.private
            publicKey = encodePoint(pair.public as ECPublicKey)
        }

        /** `SHA-256(genel anahtar ‖ nonce)`; aynı değeri verir. */
        val commit: ByteArray by lazy { commitOf(publicKey, nonce) }

        /**
         * Anlık özel anahtarla ECDH; 32 baytlık ortak sır (x koordinatı). Özel anahtar tek kullanımlıktır.
         */
        @Synchronized
        fun agree(peerPublicKey: ByteArray): ByteArray {
            check(!used) { "the pairing key was already used" }
            used = true
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(privateKey)
            agreement.doPhase(decodePoint(peerPublicKey), true)
            val raw = agreement.generateSecret()
            require(raw.size <= 32) { "unexpected shared secret length" }
            // Sağlayıcı baştaki sıfırları atabilir; Windows ile aynı olması için 32 bayta hizalanır.
            return ByteArray(32 - raw.size) + raw
        }
    }

    fun commitOf(publicKey: ByteArray, nonce: ByteArray): ByteArray = sha256(publicKey + nonce)

    /** İki ekranda gösterilen 6 basamaklı kod. */
    fun code(
        shared: ByteArray,
        initiatorNonce: ByteArray,
        acceptorNonce: ByteArray,
        initiatorFp: String,
        acceptorFp: String,
    ): String {
        val input = sharedInput(CODE_LABEL, shared, initiatorNonce, acceptorNonce, initiatorFp, acceptorFp)
        val value = BigInteger(1, sha256(input).copyOf(8)).mod(BigInteger.valueOf(1_000_000L)).toInt()
        return value.toString().padStart(6, '0')
    }

    /** Bearer sırrı (64 onaltılık); iki taraf da aynı girdilerden türetir. */
    fun secret(
        shared: ByteArray,
        initiatorNonce: ByteArray,
        acceptorNonce: ByteArray,
        initiatorFp: String,
        acceptorFp: String,
        initiatorId: String,
        acceptorId: String,
    ): String {
        val input = sharedInput(SECRET_LABEL, shared, initiatorNonce, acceptorNonce, initiatorFp, acceptorFp)
        val out = ByteArrayOutputStream(input.size + 64)
        out.write(input)
        // Kimlikler değişken uzunlukta: uzunluk öneki ile eklenir ki "ab"+"c" ile "a"+"bc" ayrışsın.
        for (id in listOf(initiatorId, acceptorId)) {
            val bytes = id.toByteArray(Charsets.UTF_8)
            val len = bytes.size
            out.write(len and 0xff)
            out.write((len ushr 8) and 0xff)
            out.write((len ushr 16) and 0xff)
            out.write((len ushr 24) and 0xff)
            out.write(bytes)
        }
        return Util.hex(sha256(out.toByteArray()))
    }

    private fun sharedInput(
        label: String,
        shared: ByteArray,
        initiatorNonce: ByteArray,
        acceptorNonce: ByteArray,
        initiatorFp: String,
        acceptorFp: String,
    ): ByteArray {
        val out = ByteArrayOutputStream(label.length + 32 * 3 + 128)
        out.write(label.toByteArray(Charsets.US_ASCII))
        out.write(shared)
        out.write(initiatorNonce)
        out.write(acceptorNonce)
        out.write(initiatorFp.lowercase().toByteArray(Charsets.US_ASCII))
        out.write(acceptorFp.lowercase().toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    /** Onaltılık metnin tam `size` bayta karşılık gelmesini bekler. */
    fun parseHex(s: String, size: Int): ByteArray? {
        if (s.length != size * 2) return null
        val out = ByteArray(size)
        for (i in 0 until size) {
            val hi = Character.digit(s[i * 2], 16)
            val lo = Character.digit(s[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** 65 baytlık sıkıştırılmamış noktayı doğrular (önek, eğri üzerinde olma) ve genel anahtara çevirir. */
    fun decodePoint(encoded: ByteArray): PublicKey {
        require(encoded.size == 65 && encoded[0] == 4.toByte()) { "invalid public key" }
        val x = BigInteger(1, encoded.copyOfRange(1, 33))
        val y = BigInteger(1, encoded.copyOfRange(33, 65))
        val p = (p256.curve.field as ECFieldFp).p
        require(x.signum() >= 0 && x < p && y.signum() >= 0 && y < p) { "invalid public key" }
        // Eğri üzerinde mi: y² = x³ + a·x + b (mod p). Sağlayıcıya güvenmeden açıkça denetlenir.
        val left = y.multiply(y).mod(p)
        val right = x.multiply(x).multiply(x).add(p256.curve.a.multiply(x)).add(p256.curve.b).mod(p)
        require(left == right) { "invalid public key" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), p256))
    }

    private fun encodePoint(key: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        // BigInteger.toByteArray() işaret baytı ya da baştaki sıfırları bırakabilir; 32 bayta hizalanır.
        for ((index, value) in listOf(key.w.affineX, key.w.affineY).withIndex()) {
            val bytes = value.toByteArray()
            val used = minOf(32, bytes.size)
            System.arraycopy(bytes, bytes.size - used, out, 1 + index * 32 + (32 - used), used)
        }
        return out
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
}
