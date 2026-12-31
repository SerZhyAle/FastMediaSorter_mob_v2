package com.sza.fastmediasorter.ui.common

import com.sza.fastmediasorter.domain.model.HostPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IpAddressInputFilterTest {

    @Test
    fun `splits a host and port entry`() {
        assertEquals(HostPort("127.0.0.1", 4445), IpAddressInputFilter.splitHostPort("127.0.0.1:4445"))
        assertEquals(HostPort("nas", 445), IpAddressInputFilter.splitHostPort(" nas:445 "))
    }

    @Test
    fun `leaves anything that is not one host and one port as it is`() {
        listOf("127.0.0.1", "127.0.0.1:", ":445", "nas:port", "nas:70000", "fe80::1").forEach { entry ->
            assertNull(entry, IpAddressInputFilter.splitHostPort(entry))
        }
    }
}
