package com.sza.fastmediasorter.data.cloud.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DropboxAccountKeysTest {

    @Test
    fun `an account id is recognised by its documented prefix`() {
        assertTrue(DropboxAccountKeys.isAccountId(ACCOUNT_ID))
    }

    @Test
    fun `an e-mail key written by an older build is not an account id`() {
        assertFalse(DropboxAccountKeys.isAccountId(EMAIL))
        assertFalse(DropboxAccountKeys.isAccountId(null))
        assertFalse(DropboxAccountKeys.isAccountId(""))
    }

    @Test
    fun `a personal account is labelled by its e-mail alone`() {
        assertEquals(EMAIL, DropboxAccountKeys.label(EMAIL, null))
        assertEquals(EMAIL, DropboxAccountKeys.label(EMAIL, " "))
    }

    @Test
    fun `a team account adds its team so two accounts of one e-mail read differently`() {
        assertEquals("$EMAIL (Acme)", DropboxAccountKeys.label(EMAIL, "Acme"))
    }

    private companion object {
        const val ACCOUNT_ID = "dbid:AAH4f99T0taONIb-OurWxbNQ6ywGRopQngc"
        const val EMAIL = "user@example.com"
    }
}
