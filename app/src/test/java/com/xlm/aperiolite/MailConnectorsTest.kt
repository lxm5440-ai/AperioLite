package com.xlm.aperiolite

import com.xlm.aperiolite.tools.MailConnectorFacade
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MailConnectorsTest {

    @Test fun buildAuthorizeUrlReturnsNullWhenClientIdBlank() {
        val cfg = MailConnectorFacade.OAuthConfig(
            provider = MailConnectorFacade.Provider.GMAIL,
            clientId = "   "
        )
        val pkce = MailConnectorFacade.PkcePair("verifier", "challenge", "state")
        assertNull(MailConnectorFacade.buildAuthorizeUrl(cfg, pkce))
    }

    @Test fun buildAuthorizeUrlUsesPkceAndReadonlyScopesForGmail() {
        val cfg = MailConnectorFacade.OAuthConfig(
            provider = MailConnectorFacade.Provider.GMAIL,
            clientId = "google-client-123"
        )
        val pkce = MailConnectorFacade.PkcePair("v1", "c1", "s1")
        val url = MailConnectorFacade.buildAuthorizeUrl(cfg, pkce)
        assertNotNull(url)
        assertTrue(url!!.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        assertTrue("code_challenge=c1" in url)
        assertTrue("code_challenge_method=S256" in url)
        assertTrue("gmail.readonly" in url)
    }

    @Test fun buildAuthorizeUrlUsesTenantForOutlook() {
        val cfg = MailConnectorFacade.OAuthConfig(
            provider = MailConnectorFacade.Provider.OUTLOOK,
            clientId = "ms-client-456",
            tenantId = "organizations"
        )
        val pkce = MailConnectorFacade.PkcePair("v2", "c2", "s2")
        val url = MailConnectorFacade.buildAuthorizeUrl(cfg, pkce)
        assertNotNull(url)
        assertEquals(true, url!!.startsWith("https://login.microsoftonline.com/organizations/oauth2/v2.0/authorize?"))
        assertTrue("Mail.Read" in url)
    }
    @Test fun connectionChecksUseEachProvidersExistingReadonlyPermission() {
        assertTrue(MailConnectorFacade.connectionCheckUrl(MailConnectorFacade.Provider.GMAIL)
            .startsWith("https://gmail.googleapis.com/gmail/v1/users/me/profile"))
        assertTrue(MailConnectorFacade.connectionCheckUrl(MailConnectorFacade.Provider.OUTLOOK)
            .startsWith("https://graph.microsoft.com/v1.0/me/messages?"))
        assertEquals("访问令牌无效或已撤销，请重新授权",
            MailConnectorFacade.connectionError(MailConnectorFacade.Provider.GMAIL, 401))
        assertTrue(MailConnectorFacade.connectionError(MailConnectorFacade.Provider.OUTLOOK, 403)
            .contains("Outlook"))
    }

    @Test fun sanitizeEmailHeaderValueRemovesCrLfInjection() {
        assertEquals("safe subject injected", MailConnectorFacade.sanitizeEmailHeaderValue("safe subject\r\ninjected"))
    }

    @Test fun recipientValidationRejectsWhitespaceAndMalformedAddresses() {
        assertTrue(MailConnectorFacade.isValidRecipientAddress("user@example.com"))
        assertTrue(!MailConnectorFacade.isValidRecipientAddress("user@example.com\r\nBcc:attacker@example.com"))
        assertTrue(!MailConnectorFacade.isValidRecipientAddress("not-an-email"))
    }
}

