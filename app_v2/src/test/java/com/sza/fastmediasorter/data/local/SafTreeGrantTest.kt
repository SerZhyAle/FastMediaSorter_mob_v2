package com.sza.fastmediasorter.data.local

import android.net.Uri
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafTreeGrantTest {

    private val provider = "content://com.android.externalstorage.documents"
    private val tree = Uri.parse("$provider/tree/primary%3ADownload%2FWalk")

    @Test
    fun `grant covers the picked folder`() {
        assertTrue(isCoveredByGrant(tree, tree))
    }

    @Test
    fun `grant covers a folder two levels down`() {
        val nested = Uri.parse("$tree/document/primary%3ADownload%2FWalk%2Fa%2Fb")

        assertTrue(isCoveredByGrant(tree, nested))
    }

    @Test
    fun `grant does not cover a folder of another tree`() {
        val other = Uri.parse(
            "$provider/tree/primary%3APictures/document/primary%3APictures%2Fa"
        )

        assertFalse(isCoveredByGrant(tree, other))
    }

    @Test
    fun `single document grant covers only itself`() {
        val document = Uri.parse("$provider/document/primary%3Aa.jpg")
        val sibling = Uri.parse("$provider/document/primary%3Ab.jpg")

        assertTrue(isCoveredByGrant(document, document))
        assertFalse(isCoveredByGrant(document, sibling))
    }
}
