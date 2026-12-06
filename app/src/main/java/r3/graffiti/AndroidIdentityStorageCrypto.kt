package r3.graffiti

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AndroidIdentityStorageCrypto : IdentityStorageCrypto {
	companion object {
		private const val ANDROID_KEYSTORE = "AndroidKeyStore"
		private const val KEY_ALIAS = "graffiti_identity_master_key"
		private const val TRANSFORMATION = "AES/GCM/NoPadding"
		private const val GCM_TAG_BITS = 128
		private const val GCM_IV_BYTES = 12
		private val MAGIC = byteArrayOf('G'.code.toByte(), 'K'.code.toByte(), 'S'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
		private val keyLock = Any()
	}

	private fun getOrCreateSecretKey(): SecretKey {
		synchronized(keyLock) {
			val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
			val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
			if (existing != null) return existing

			val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
			val spec = KeyGenParameterSpec.Builder(
				KEY_ALIAS,
				KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
			)
				.setBlockModes(KeyProperties.BLOCK_MODE_GCM)
				.setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
				.setKeySize(256)
				.build()
			keyGenerator.init(spec)
			return keyGenerator.generateKey()
		}
	}

	override fun encrypt(plain: ByteArray): ByteArray {
		val cipher = Cipher.getInstance(TRANSFORMATION)
		cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
		val iv = cipher.iv
		require(iv.size == GCM_IV_BYTES) { "Unexpected Keystore GCM IV length: ${iv.size}" }
		val ciphertext = cipher.doFinal(plain)
		val out = ByteArray(MAGIC.size + GCM_IV_BYTES + ciphertext.size)
		System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
		System.arraycopy(iv, 0, out, MAGIC.size, GCM_IV_BYTES)
		System.arraycopy(ciphertext, 0, out, MAGIC.size + GCM_IV_BYTES, ciphertext.size)
		return out
	}

	override fun decrypt(stored: ByteArray): ByteArray {
		require(stored.size >= MAGIC.size + GCM_IV_BYTES + 16) {
			"Encrypted identity payload too short: ${stored.size}"
		}
		for (i in MAGIC.indices) {
			if (stored[i] != MAGIC[i]) {
				throw SecurityException("Invalid encrypted identity header")
			}
		}
		val iv = stored.copyOfRange(MAGIC.size, MAGIC.size + GCM_IV_BYTES)
		val cipher = Cipher.getInstance(TRANSFORMATION)
		cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
		return cipher.doFinal(stored, MAGIC.size + GCM_IV_BYTES, stored.size - MAGIC.size - GCM_IV_BYTES)
	}
}
