package com.xlm.aperiolite.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailConnectorSecurityTest {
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
