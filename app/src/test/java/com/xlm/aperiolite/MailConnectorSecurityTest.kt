package com.xlm.aperiolite.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailConnectorSecurityTest {
    @Test fun mailSendPermissionIsOptInForBothProviders() {
        val gmailReadOnly = MailConnectorFacade.OAuthConfig(
            MailConnectorFacade.Provider.GMAIL, "client"
        )
        assertFalse(MailConnectorFacade.hasSendPermission(gmailReadOnly))
        assertTrue(MailConnectorFacade.hasSendPermission(
            gmailReadOnly.copy(scopes = gmailReadOnly.scopes + "https://www.googleapis.com/auth/gmail.send")
        ))

        val outlookReadOnly = MailConnectorFacade.OAuthConfig(
            MailConnectorFacade.Provider.OUTLOOK, "client"
        )
        assertFalse(MailConnectorFacade.hasSendPermission(outlookReadOnly))
        assertTrue(MailConnectorFacade.hasSendPermission(
            outlookReadOnly.copy(scopes = outlookReadOnly.scopes + "https://graph.microsoft.com/Mail.Send")
        ))
    }
    @Test fun foldsHeaderLineBreaksIntoSingleLine() {
        assertEquals("hello Bcc: attacker@example.com",
            MailConnectorFacade.sanitizeEmailHeaderValue("hello\r\nBcc: attacker@example.com"))
    }
    @Test fun rejectsCrLfInjectedRecipientAtLowestValidationLayer() {
        assertTrue(MailConnectorFacade.isValidRecipientAddress("user+tag@example.com"))
        assertFalse(MailConnectorFacade.isValidRecipientAddress("user@example.com\r\nBcc: attacker@example.com"))
        assertFalse(MailConnectorFacade.isValidRecipientAddress("not-an-email"))
        assertFalse(MailConnectorFacade.isValidRecipientAddress("user @example.com"))
    }
}
