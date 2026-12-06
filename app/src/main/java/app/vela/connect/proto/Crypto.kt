package app.vela.connect.proto

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The standard primitives of PROTOCOL.md: P-256 ECDH, HKDF-SHA256, HMAC-SHA256, AES-256-GCM. */
object Crypto {
    const val PUB_LEN = 65

    private val params: ECParameterSpec by lazy {
        val g = KeyPairGenerator.getInstance("EC")
        g.initialize(ECGenParameterSpec("secp256r1"))
        (g.generateKeyPair().public as ECPublicKey).params
    }

    fun newKeyPair(random: SecureRandom): KeyPair {
        val g = KeyPairGenerator.getInstance("EC")
        g.initialize(ECGenParameterSpec("secp256r1"), random)
        return g.generateKeyPair()
    }

    /** A key pair from a fixed private scalar (test vectors only). */
    fun keyPairFromPrivate(scalarHex: String): KeyPair {
        val s = BigInteger(scalarHex, 16)
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(ECPrivateKeySpec(s, params)) as ECPrivateKey
        // Public point = s * G, computed by a throwaway agreement-free path: derive via the curve math.
        val pub = kf.generatePublic(ECPublicKeySpec(EcMath.multiplyG(s), params))
        return KeyPair(pub, priv)
    }

    /** X9.63 uncompressed point, 65 bytes. */
    fun encodePublic(key: java.security.PublicKey): ByteArray {
        val w = (key as ECPublicKey).w
        return byteArrayOf(4) + fixed32(w.affineX) + fixed32(w.affineY)
    }

    fun decodePublic(b: ByteArray): java.security.PublicKey {
        require(b.size == PUB_LEN && b[0] == 4.toByte()) { "bad point" }
        val x = BigInteger(1, b.copyOfRange(1, 33))
        val y = BigInteger(1, b.copyOfRange(33, 65))
        val point = ECPoint(x, y)
        require(EcMath.onCurve(point)) { "point not on curve" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
    }

    fun ecdh(own: java.security.PrivateKey, peer: java.security.PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(own)
        ka.doPhase(peer, true)
        return ka.generateSecret()
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val d = MessageDigest.getInstance("SHA-256")
        parts.forEach { d.update(it) }
        return d.digest()
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { m.update(it) }
        return m.doFinal()
    }

    /** RFC 5869. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < length) {
            t = hmac(prk, t, info, byteArrayOf(i.toByte()))
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(length)
    }

    fun sealGcm(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        return c.doFinal(plain)
    }

    /** Null when the tag does not verify. */
    fun openGcm(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        c.doFinal(sealed)
    }.getOrNull()

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    private fun fixed32(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }
}

/** Just enough P-256 arithmetic to check a received point is on the curve and, for the test
 *  vectors, to derive a public key from a fixed private scalar. Not used for any secret operation
 *  in production (the platform's KeyAgreement does the ECDH). */
internal object EcMath {
    private val p = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val a = p.subtract(BigInteger.valueOf(3))
    private val b = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
    private val gx = BigInteger("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296", 16)
    private val gy = BigInteger("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5", 16)

    fun onCurve(pt: ECPoint): Boolean {
        val x = pt.affineX; val y = pt.affineY
        if (x.signum() < 0 || x >= p || y.signum() < 0 || y >= p) return false
        return y.modPow(BigInteger.valueOf(2), p) == x.modPow(BigInteger.valueOf(3), p).add(a.multiply(x)).add(b).mod(p)
    }

    fun multiplyG(k: BigInteger): ECPoint {
        var r: Pair<BigInteger, BigInteger>? = null
        var q: Pair<BigInteger, BigInteger>? = gx to gy
        for (i in 0 until k.bitLength()) {
            if (k.testBit(i)) r = add(r, q)
            q = add(q, q)
        }
        val res = r!!
        return ECPoint(res.first, res.second)
    }

    private fun add(u: Pair<BigInteger, BigInteger>?, v: Pair<BigInteger, BigInteger>?): Pair<BigInteger, BigInteger>? {
        if (u == null) return v
        if (v == null) return u
        val (x1, y1) = u; val (x2, y2) = v
        val l = if (x1 == x2) {
            if (y1.add(y2).mod(p).signum() == 0) return null
            x1.pow(2).multiply(BigInteger.valueOf(3)).add(a).multiply(y1.shiftLeft(1).modInverse(p)).mod(p)
        } else {
            y2.subtract(y1).multiply(x2.subtract(x1).modInverse(p)).mod(p)
        }
        val x3 = l.pow(2).subtract(x1).subtract(x2).mod(p)
        val y3 = l.multiply(x1.subtract(x3)).subtract(y1).mod(p)
        return x3 to y3
    }
}
