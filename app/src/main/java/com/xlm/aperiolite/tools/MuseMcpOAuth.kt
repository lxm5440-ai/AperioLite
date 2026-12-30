package com.xlm.aperiolite.tools

/**
 * Retired compatibility stub.
 *
 * Muse-specific OAuth 2.0 Authorization Code + PKCE browser authorization,
 * redirect handling, and legacy pairing codes have been removed in favor of
 * direct Bearer-token authentication managed by [MuseMcpTokenStore] and
 * served by [MuseMcpServer].
 *
 * Other connectors' OAuth flows (Gmail, Outlook, GitHub) are untouched.
 * This file can safely be deleted once no external branch references it.
 */
@Deprecated("Muse OAuth is retired; use MuseMcpTokenStore and MuseMcpServer instead.")
object MuseMcpOAuth {
    const val SERVER_NAME: String = MuseMcpTokenStore.SERVER_NAME
}
