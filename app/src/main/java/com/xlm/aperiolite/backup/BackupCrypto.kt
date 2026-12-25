package com.xlm.aperiolite.backup

import android.util.Base64
import com.xlm.aperiolite.core.AppLog
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password-protected backup envelope. PBKDF2-HMAC-SHA256 + AES-256-GCM.
 * The optional digest is checked after authenticated decryption; envelopes
 * without it remain readable for backward compatibility.
 */
internal object BackupCrypto {
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val VERSION = 2

    fun encrypt(plain: String, password: String): String? = runCatching {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val key = derive(password, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(plain.toByteArray(Charsets.UTF_8))
        JSONObject()
            .put("v", VERSION)
            .put("createdAt", System.currentTimeMillis())
            .put("iterations", ITERATIONS)
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("ciphertext", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .put("sha256", digest.joinToString("") { "%02x".format(it.toInt() and 0xff) })
            .toString()
    }.onFailure { AppLog.swallowed("BackupCrypto", it) }.getOrNull()

    fun decryptChecked(envelope: String, password: String): Triple<String?, String, Boolean> {
        return try {
            val obj = JSONObject(envelope)
            val salt = Base64.decode(obj.getString("salt"), Base64.DEFAULT)
            val iv = Base64.decode(obj.getString("iv"), Base64.DEFAULT)
            val cipherText = Base64.decode(
                obj.optString("ciphertext").ifBlank { obj.getString("data") },
                Base64.DEFAULT
            )
            val iterations = obj.optInt("iterations", ITERATIONS)
            if (salt.size != 16 || iv.size != 12 ||
                iterations !in 100_000..1_000_000 || cipherText.size < 16) {
                return Triple(null, "format", false)
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, derive(password, salt, iterations),
                GCMParameterSpec(TAG_BITS, iv))
            val plain = String(cipher.doFinal(cipherText), Charsets.UTF_8)
            val expected = obj.optString("sha256")
            if (expected.isNotBlank()) {
                val actual = MessageDigest.getInstance("SHA-256")
                    .digest(plain.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                if (!MessageDigest.isEqual(
                        expected.toByteArray(Charsets.US_ASCII),
                        actual.toByteArray(Charsets.US_ASCII))) {
                    return Triple(null, "integrity", false)
                }
                Triple(plain, "", true)
            } else {
                Triple(plain, "", false)
            }
        } catch (error: org.json.JSONException) {
            AppLog.swallowed("BackupCrypto", error)
            Triple(null, "format", false)
        } catch (error: javax.crypto.AEADBadTagException) {
            // 错误密码是正常用户输入错误，不记入运行日志。
            Triple(null, "password", false)
        } catch (error: Exception) {
            AppLog.swallowed("BackupCrypto", error)
            Triple(null, "password", false)
        }
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            try { SecretKeySpec(raw, "AES") }
            finally { raw.fill(0) }
        } finally {
            spec.clearPassword()
        }
    }
}
