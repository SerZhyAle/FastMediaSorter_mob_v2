package com.sza.fastmediasorter.data.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unit tests for [CloudLocations]: the single parser of `cloud://<provider>[~<account>]/<rest>`. Pure JVM. */
class CloudLocationTest {

    @Test
    fun `account-less location parses with a null account`() {
        val location = CloudLocations.parse("cloud://dropbox/Photos/a.jpg")!!
        assertEquals(CloudProvider.DROPBOX, location.provider)
        assertNull(location.accountKey)
        assertEquals("Photos/a.jpg", location.rest)
    }

    @Test
    fun `dropbox account id round trips`() {
        val formatted = CloudLocations.format(CloudProvider.DROPBOX, "dbid:AAAA-bbb", "Photos/a.jpg")
        val parsed = CloudLocations.parse(formatted)!!
        assertEquals("dbid:AAAA-bbb", parsed.accountKey)
        assertEquals("Photos/a.jpg", parsed.rest)
        assertEquals(CloudProvider.DROPBOX, parsed.provider)
    }

    @Test
    fun `e-mail key with at sign plus and dot round trips`() {
        val key = "first.last+tag@example.com"
        val formatted = CloudLocations.format(CloudProvider.GOOGLE_DRIVE, key, "folderId/fileId")
        assertEquals(key, CloudLocations.accountOf(formatted))
        assertEquals("folderId/fileId", CloudLocations.parse(formatted)!!.rest)
    }

    @Test
    fun `key containing the delimiter round trips`() {
        val key = "weird~key"
        val formatted = CloudLocations.format(CloudProvider.ONEDRIVE, key, "id")
        assertEquals(key, CloudLocations.accountOf(formatted))
        assertEquals(CloudProvider.ONEDRIVE, CloudLocations.parse(formatted)!!.provider)
    }

    @Test
    fun `every provider alias parses`() {
        val googleAliases = listOf("google_drive", "googledrive", "gdrive", "google", "GOOGLE_DRIVE")
        for (alias in googleAliases) {
            assertEquals(CloudProvider.GOOGLE_DRIVE, CloudLocations.parse("cloud://$alias/x")!!.provider)
        }
        assertEquals(CloudProvider.DROPBOX, CloudLocations.parse("cloud://DROPBOX/x")!!.provider)
        for (alias in listOf("onedrive", "msdrive")) {
            assertEquals(CloudProvider.ONEDRIVE, CloudLocations.parse("cloud://$alias/x")!!.provider)
        }
    }

    @Test
    fun `alias with account still resolves the provider`() {
        val parsed = CloudLocations.parse("cloud://GoogleDrive~a%40b.com/x")!!
        assertEquals(CloudProvider.GOOGLE_DRIVE, parsed.provider)
        assertEquals("a@b.com", parsed.accountKey)
    }

    @Test
    fun `single slash scheme is normalised`() {
        val parsed = CloudLocations.parse("cloud:/dropbox/Photos")!!
        assertEquals(CloudProvider.DROPBOX, parsed.provider)
        assertEquals("Photos", parsed.rest)
    }

    @Test
    fun `withAccount replaces an existing account and stripAccount removes it`() {
        val first = CloudLocations.withAccount("cloud://dropbox/Photos/a.jpg", "dbid:ONE")
        assertEquals("dbid:ONE", CloudLocations.accountOf(first))
        val second = CloudLocations.withAccount(first, "dbid:TWO")
        assertEquals("dbid:TWO", CloudLocations.accountOf(second))
        assertEquals("cloud://dropbox/Photos/a.jpg", CloudLocations.stripAccount(second))
    }

    @Test
    fun `two accounts with the same path give different locations`() {
        val one = CloudLocations.withAccount("cloud://dropbox/Photos/a.jpg", "dbid:ONE")
        val two = CloudLocations.withAccount("cloud://dropbox/Photos/a.jpg", "dbid:TWO")
        assertNotEquals(one, two)
        assertEquals(CloudLocations.parse(one)!!.rest, CloudLocations.parse(two)!!.rest)
    }

    @Test
    fun `legacy doubled slash in a dropbox path survives a round trip`() {
        val formatted = CloudLocations.format(CloudProvider.DROPBOX, null, "/Photos/a.jpg")
        assertEquals("cloud://dropbox//Photos/a.jpg", formatted)
        assertEquals("/Photos/a.jpg", CloudLocations.parse(formatted)!!.rest)
    }

    @Test
    fun `non cloud and unknown provider strings are not locations`() {
        assertNull(CloudLocations.parse("smb://server/share"))
        assertNull(CloudLocations.parse("cloud://nowhere/x"))
        assertEquals("smb://server/share", CloudLocations.withAccount("smb://server/share", "key"))
        assertNull(CloudLocations.accountOf("/local/file.jpg"))
    }

    @Test
    fun `broken percent escape reads as an unknown location`() {
        assertNull(CloudLocations.parse("cloud://dropbox~%ZZ/x"))
    }

    @Test
    fun `splitAuthority separates provider and account`() {
        assertEquals("dropbox" to "dbid:X", CloudLocations.splitAuthority("dropbox~dbid%3AX"))
        assertEquals("dropbox" to null, CloudLocations.splitAuthority("dropbox"))
    }
}
