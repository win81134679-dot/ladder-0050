package app.ladder.update

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * update.sig 的驗證，跟 Rust `ladder-core::crypto` 同格式：公鑰是 64 位元組 x‖y、簽章是 64 位元組 r‖s（Windows BCrypt 的原生格式），
 * 都用 hex 字串；被簽的內容是 `LADDER-UPDATE\0` 前綴＋update.json 的原始位元組，SHA-256＋ECDSA P-256。
 * Java 的 SHA256withECDSA 要 DER 簽章與 X.509 公鑰，這裡負責轉換。
 */
object UpdateVerifier {
  val DOMAIN: ByteArray = "LADDER-UPDATE\u0000".toByteArray(Charsets.US_ASCII)

  /** 公鑰、簽章格式不對一律回 false，不丟例外。 */
  fun verify(publicKeyHex: String, message: ByteArray, signatureHex: String): Boolean {
    val pub = unhex(publicKeyHex) ?: return false
    val sig = unhex(signatureHex.trim()) ?: return false
    if (pub.size != 64 || sig.size != 64) return false
    return runCatching {
      val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(P256_SPKI_PREFIX + pub))
      Signature.getInstance("SHA256withECDSA").run {
        initVerify(key)
        update(DOMAIN)
        update(message)
        verify(rawToDer(sig))
      }
    }.getOrDefault(false)
  }

  fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

  fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

  fun unhex(text: String): ByteArray? {
    val t = text.trim()
    if (t.length % 2 != 0) return null
    return runCatching { ByteArray(t.length / 2) { t.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
  }

  internal fun rawToDer(raw: ByteArray): ByteArray {
    fun intBytes(b: ByteArray): ByteArray = BigInteger(1, b).toByteArray()
    val r = intBytes(raw.copyOfRange(0, 32))
    val s = intBytes(raw.copyOfRange(32, 64))
    val body = ByteArrayOutputStream().apply {
      write(0x02); write(r.size); write(r)
      write(0x02); write(s.size); write(s)
    }.toByteArray()
    return byteArrayOf(0x30, body.size.toByte()) + body
  }

  /** DER → r‖s；測試簽章用（正式的簽章由 Windows 端產生）。 */
  internal fun derToRaw(der: ByteArray): ByteArray {
    var i = 2
    fun next(): ByteArray {
      require(der[i].toInt() == 0x02)
      val len = der[i + 1].toInt()
      val v = der.copyOfRange(i + 2, i + 2 + len)
      i += 2 + len
      val unsigned = BigInteger(1, v).toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }
      return ByteArray(32 - unsigned.size) + unsigned
    }
    return next() + next()
  }

  /** SubjectPublicKeyInfo 的固定開頭：id-ecPublicKey＋prime256v1，後面接 0x04（未壓縮點）。 */
  private val P256_SPKI_PREFIX: ByteArray =
    unhex("3059301306072a8648ce3d020106082a8648ce3d03010703420004")!!
}
