package r3.encryption

import r3.pke.Password256
import r3.util.srnd
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private const val GCM_NONCE_SIZE = 12
private const val GCM_TAG_BITS = 128

fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
	val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
	val mac = Mac.getInstance("HmacSHA256")
	mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
	return mac.doFinal(ikm)
}

fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
	require(length in 1..(255 * 32)) { "Invalid HKDF output length: $length" }
	val mac = Mac.getInstance("HmacSHA256")
	val prkSpec = SecretKeySpec(prk, "HmacSHA256")
	val result = ByteArray(length)
	var t = ByteArray(0)
	var offset = 0
	var counter = 1
	while (offset < length) {
		mac.init(prkSpec)
		mac.update(t)
		mac.update(info)
		mac.update(counter.toByte())
		t = mac.doFinal()
		val toCopy = minOf(t.size, length - offset)
		System.arraycopy(t, 0, result, offset, toCopy)
		offset += toCopy
		counter++
	}
	return result
}

fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
	val prk = hkdfExtract(salt, ikm)
	return hkdfExpand(prk, info, length)
}

fun pbkdf2Sha256(
	password: CharArray,
	salt: ByteArray,
	iterations: Int = 210_000,
	keyLengthBytes: Int = 32
): ByteArray {
	val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
	val spec = PBEKeySpec(password, salt, iterations, keyLengthBytes * 8)
	return try {
		factory.generateSecret(spec).encoded
	} finally {
		spec.clearPassword()
	}
}

fun aesGcmEncrypt(
	key: ByteArray,
	plaintext: ByteArray,
	aad: ByteArray = ByteArray(0),
	nonce: ByteArray = srnd.getByteArray(GCM_NONCE_SIZE)
): ByteArray {
	require(key.size == 32) { "AES-256-GCM key must be 32 bytes, got ${key.size}" }
	require(nonce.size == GCM_NONCE_SIZE) { "GCM nonce must be $GCM_NONCE_SIZE bytes, got ${nonce.size}" }
	val cipher = Cipher.getInstance("AES/GCM/NoPadding")
	cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
	if (aad.isNotEmpty()) {
		cipher.updateAAD(aad)
	}
	val ct = cipher.doFinal(plaintext)
	val out = ByteArray(GCM_NONCE_SIZE + ct.size)
	System.arraycopy(nonce, 0, out, 0, GCM_NONCE_SIZE)
	System.arraycopy(ct, 0, out, GCM_NONCE_SIZE, ct.size)
	return out
}

fun aesGcmDecrypt(
	key: ByteArray,
	nonceAndCiphertext: ByteArray,
	aad: ByteArray = ByteArray(0)
): ByteArray {
	require(key.size == 32) { "AES-256-GCM key must be 32 bytes, got ${key.size}" }
	require(nonceAndCiphertext.size >= GCM_NONCE_SIZE + 16) {
		"GCM ciphertext too short: ${nonceAndCiphertext.size}"
	}
	val nonce = nonceAndCiphertext.copyOfRange(0, GCM_NONCE_SIZE)
	val cipher = Cipher.getInstance("AES/GCM/NoPadding")
	cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
	if (aad.isNotEmpty()) {
		cipher.updateAAD(aad)
	}
	return cipher.doFinal(nonceAndCiphertext, GCM_NONCE_SIZE, nonceAndCiphertext.size - GCM_NONCE_SIZE)
}

fun deriveSubPassword(master: Password256, domain: String): Password256 {
	val derived = hkdfSha256(
		ikm = master.arr,
		salt = "graffiti-v2-subkey".toByteArray(Charsets.UTF_8),
		info = domain.toByteArray(Charsets.UTF_8),
		length = 32
	)
	return Password256(derived)
}

fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

fun constantTimeEquals(a: String, b: String): Boolean =
	MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
