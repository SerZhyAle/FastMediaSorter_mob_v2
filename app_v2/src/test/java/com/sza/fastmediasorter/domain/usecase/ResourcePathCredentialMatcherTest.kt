package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.usecase.ResourcePathCredentialMatcher.ResourceRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResourcePathCredentialMatcherTest {

    private val resources = listOf(
        ResourceRef("smb://nas/share", "share-user"),
        ResourceRef("smb://nas/share/private", "private-user"),
        ResourceRef("sftp://host:2222/home/alice/", "alice"),
        ResourceRef("sftp://host:2222/home/bob", "bob"),
        ResourceRef("ftp://box/pub", null)
    )

    @Test
    fun `longest matching resource path wins`() {
        assertEquals("private-user", ResourcePathCredentialMatcher.match("smb://nas/share/private/a.jpg", resources))
        assertEquals("share-user", ResourcePathCredentialMatcher.match("smb://nas/share/other/a.jpg", resources))
    }

    @Test
    fun `prefix must end on a path segment boundary`() {
        assertEquals("share-user", ResourcePathCredentialMatcher.match("smb://nas/share/privateer/a.jpg", resources))
        assertNull(ResourcePathCredentialMatcher.match("smb://nas/shared/a.jpg", resources))
    }

    @Test
    fun `default port and host case are ignored`() {
        assertEquals("share-user", ResourcePathCredentialMatcher.match("smb://NAS:445/share/a.jpg", resources))
    }

    @Test
    fun `users on the same server get their own rows`() {
        assertEquals("alice", ResourcePathCredentialMatcher.match("sftp://host:2222/home/alice/x.mp4", resources))
        assertEquals("bob", ResourcePathCredentialMatcher.match("sftp://host:2222/home/bob/x.mp4", resources))
    }

    @Test
    fun `user prefix and folded scheme separator are ignored`() {
        assertEquals("bob", ResourcePathCredentialMatcher.match("sftp://bob@host:2222/home/bob/x.mp4", resources))
        assertEquals("share-user", ResourcePathCredentialMatcher.match("smb:/nas/share/a.jpg", resources))
    }

    @Test
    fun `resource path itself matches`() {
        assertEquals("bob", ResourcePathCredentialMatcher.match("sftp://host:2222/home/bob/", resources))
    }

    @Test
    fun `no match returns null`() {
        assertNull(ResourcePathCredentialMatcher.match("sftp://host:22/home/bob/x.mp4", resources))
        assertNull(ResourcePathCredentialMatcher.match("ftp://nas/share/a.jpg", resources))
        assertNull(ResourcePathCredentialMatcher.match("ftp://box/pub/a.jpg", resources))
        assertNull(ResourcePathCredentialMatcher.match("/storage/emulated/0/a.jpg", resources))
    }
}
