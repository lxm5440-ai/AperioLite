package com.xlm.aperiolite.tools

import android.content.Context
import android.util.Base64
import com.xlm.aperiolite.data.SecretStore
import com.xlm.aperiolite.data.Store
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Local credential and opt-in state for AP's inbound Muse MCP endpoint.
 *
 * The raw bearer token is never written to preferences or logs. Only an
 * Android-Keystore-encrypted value is persisted. The endpoint remains disabled
 * until the user explicitly enables it; rotating the token replaces the only
 * accepted credential synchronously.
 */
object MuseMcpTokenStore {
    const val SERVER_NAME = "Muse任务代理"
    const val DEFAULT_PORT = 18790
    private const val TOKEN_KEY = "ap2_muse_mcp_bearer_enc"
    private const val ENABLED_KEY = "ap2_muse_mcp_service_enabled"
    private const val TOKEN_BYTES = 32
    private val random = SecureRandom()

    data class State(val enabled: Boolean, val hasToken: Boolean)

    fun state(context: Context): State = State(
        enabled = Store.liteBool(context, ENABLED_KEY, false),
        hasToken = readToken(context) != null
    )

    /** Creates a token once, or returns the existing token for an explicit reveal action. */
    @Synchronized
    fun revealOrCreate(context: Context): String? {
        readToken(context)?.let { return it }
        return rotate(context)
    }

    /** Generates 256 bits of entropy; the encrypted replacement invalidates the old token. */
    @Synchronized
    fun rotate(context: Context): String? {
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        val token = Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        bytes.fill(0)
        val encrypted = SecretStore.encrypt(token) ?: return null
        if (!Store.putStringSync(context, TOKEN_KEY, encrypted)) return null
        return token
    }

    /** Disabled by default. Enabling without a valid stored token is rejected. Sync commit stops in-flight auth immediately. */
    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        if (enabled && readToken(context) == null) return false
        return Store.editSync(context) { it.putBoolean(ENABLED_KEY, enabled) }
    }

    /** Constant-time bearer comparison; disabled service never authenticates. */
    fun authenticate(context: Context, supplied: String): Boolean {
        if (supplied.isBlank() || !Store.liteBool(context, ENABLED_KEY, false)) return false
        val expected = readToken(context) ?: return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            supplied.toByteArray(Charsets.UTF_8)
        )
    }

    @Synchronized
    fun disableAndRevoke(context: Context): Boolean {
        return Store.editSync(context) {
            it.putBoolean(ENABLED_KEY, false)
            it.remove(TOKEN_KEY)
        }
    }

    private fun readToken(context: Context): String? {
        val encrypted = Store.liteString(context, TOKEN_KEY, null) ?: return null
        return SecretStore.decrypt(encrypted)?.takeIf { it.length >= 40 }
    }
}
