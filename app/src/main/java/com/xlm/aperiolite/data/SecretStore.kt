package com.xlm.aperiolite.data

import com.xlm.aperiolite.core.AppLog

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** API 密钥用 Android Keystore（系统保险柜）AES-GCM 加密存放，从第一天就不明文。 */
object SecretStore {
    private const val ALIAS = "ap2_api_key"

    private fun keyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun generateKey(): SecretKey {
        // minSdk 28 起 StrongBox（独立安全芯片）可用：新生成密钥
        // 先试 StrongBox，本机没有/生成失败自动落回普通
        // AndroidKeyStore（TEE），不因芯片缺失存不了密钥。
        // 已有密钥不迁移（换 alias 会让旧密文解不开）
        fun build(strongBox: Boolean): SecretKey {
            val gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
            if (strongBox) spec.setIsStrongBoxBacked(true)
            gen.init(spec.build())
            return gen.generateKey()
        }
        return try {
            build(true)
        } catch (_: Exception) {
            // StrongBoxUnavailableException 等：落回普通保险柜；
            // 半成品 alias 先清掉再生成，免得撞已有条目
            runCatching { keyStore().deleteEntry(ALIAS) }.onFailure { AppLog.swallowed("SecretStore", it) }
            build(false)
        }
    }

    // 同步：首次并发调用可能重复生成同 alias 钥匙互相覆盖，
    // 已存密文就永久解不开了
    @Synchronized
    private fun key(): SecretKey {
        val ks = keyStore()
        val existing = try {
            ks.getKey(ALIAS, null) as? SecretKey
        } catch (_: UnrecoverableKeyException) {
            // 保险柜钥匙已损坏：旧密文谁也解不开，删掉重建，否则以后永远存不了新密钥
            runCatching { ks.deleteEntry(ALIAS) }.onFailure { AppLog.swallowed("SecretStore", it) }
            null
        }
        if (existing != null) return existing
        if (runCatching { ks.containsAlias(ALIAS) }.getOrDefault(false)) {
            runCatching { ks.deleteEntry(ALIAS) }.onFailure { AppLog.swallowed("SecretStore", it) }
        }
        return generateKey()
    }

    private fun encryptOnce(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ct = Base64.encodeToString(
            cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
        )
        return "$iv:$ct"
    }

    /** 返回 "iv:cipher" Base64；失败返回 null（调用方明说，不静默明文）。 */
    fun encrypt(plain: String): String? = try {
        encryptOnce(plain)
    } catch (_: KeyPermanentlyInvalidatedException) {
        // 钥匙被系统作废（如锁屏方式变更）：旧密文已解不开，换新钥匙重试一次，
        // 不然用户重填密钥也永远存不进去
        try {
            runCatching { keyStore().deleteEntry(ALIAS) }.onFailure { AppLog.swallowed("SecretStore", it) }
            encryptOnce(plain)
        } catch (_: Exception) {
            null
        }
    } catch (_: UnrecoverableKeyException) {
        try {
            runCatching { keyStore().deleteEntry(ALIAS) }.onFailure { AppLog.swallowed("SecretStore", it) }
            encryptOnce(plain)
        } catch (_: Exception) {
            null
        }
    } catch (_: Exception) {
        null
    }

    fun decrypt(stored: String): String? = try {
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) null else {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            // GCM 的 IV 固定 12 字节、密文至少含 16 字节校验码，形状不对直接判坏
            if (iv.size != 12 || ct.size < 17) null else {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                String(cipher.doFinal(ct), Charsets.UTF_8)
            }
        }
    } catch (_: Exception) {
        // 解不开（含换机、钥匙作废）一律当没有，界面提示重填，不倒英文错误
        null
    }

    /** 只查加密串形状对不对（恢复校验用），不代表本机能解开，换机仍需重填。 */
    fun isValidFormat(stored: String): Boolean = try {
        val parts = stored.split(":", limit = 2)
        parts.size == 2 &&
            Base64.decode(parts[0], Base64.NO_WRAP).size == 12 &&
            Base64.decode(parts[1], Base64.NO_WRAP).size >= 17
    } catch (_: Exception) {
        false
    }
}
