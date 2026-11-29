package app.ladder.store

import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 把小段祕密（Firebase 密碼、refresh token）加密後才落地。打不開（例如備份還原到另一台、金鑰不在）就丟例外。 */
interface SecretBox {
  fun seal(plain: ByteArray): ByteArray
  fun open(sealed: ByteArray): ByteArray
}

/**
 * Android Keystore 的 AES-256-GCM；輸出＝12 位元組 IV＋密文。
 * androidx.security:security-crypto（EncryptedSharedPreferences）1.1.0 起整套棄用、不再出新版，
 * 官方建議改用 AndroidKeyStore 的 KeyGenerator：https://developer.android.com/jetpack/androidx/releases/security
 */
class KeystoreSecretBox(private val alias: String = "ladder-secrets") : SecretBox {
  override fun seal(plain: ByteArray): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, key())
    return cipher.iv + cipher.doFinal(plain)
  }

  override fun open(sealed: ByteArray): ByteArray {
    require(sealed.size > IV_BYTES) { "密文太短" }
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, IV_BYTES))
    return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
  }

  private fun key(): SecretKey {
    val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
    (ks.getKey(alias, null) as? SecretKey)?.let { return it }
    val spec = android.security.keystore.KeyGenParameterSpec.Builder(
      alias,
      android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
    )
      .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
      .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
      .setKeySize(256)
      .build()
    return KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
      init(spec)
      generateKey()
    }
  }

  private companion object {
    const val PROVIDER = "AndroidKeyStore"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val IV_BYTES = 12
  }
}
