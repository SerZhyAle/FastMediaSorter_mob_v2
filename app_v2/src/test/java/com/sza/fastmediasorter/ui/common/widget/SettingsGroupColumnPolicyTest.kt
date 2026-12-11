package com.sza.fastmediasorter.ui.common.widget

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsGroupColumnPolicyTest {

    @Test
    fun `portrait request stays one column however wide the window`() {
        assertEquals(
            1,
            SettingsGroupColumnPolicy.resolveColumns(
                contentWidthPx = 2400,
                minColumnWidthPx = 300,
                requested = 1,
                maxColumns = 4,
            ),
        )
    }

    @Test
    fun `zero content width - one column`() {
        assertEquals(
            1,
            SettingsGroupColumnPolicy.resolveColumns(
                contentWidthPx = 0,
                minColumnWidthPx = 300,
                requested = 2,
                maxColumns = 4,
            ),
        )
    }

    @Test
    fun `narrow landscape degrades two columns to one instead of vetoing`() {
        assertEquals(
            1,
            SettingsGroupColumnPolicy.resolveColumns(
                contentWidthPx = 500,
                minColumnWidthPx = 300,
                requested = 2,
                maxColumns = 4,
            ),
        )
    }

    @Test
    fun `content that fits three min-width columns grows from two to three`() {
        assertEquals(
            3,
            SettingsGroupColumnPolicy.resolveColumns(
                contentWidthPx = 900,
                minColumnWidthPx = 300,
                requested = 2,
                maxColumns = 4,
            ),
        )
    }

    @Test
    fun `very wide content stops at the cap`() {
        assertEquals(
            4,
            SettingsGroupColumnPolicy.resolveColumns(
                contentWidthPx = 2400,
                minColumnWidthPx = 300,
                requested = 2,
                maxColumns = 4,
            ),
        )
    }

    @Test
    fun `cap below the grown count caps the columns`() {
        assertEquals(
            2,
            SettingsGroupColumnPolicy.resolveColumns(
                contentWidthPx = 900,
                minColumnWidthPx = 300,
                requested = 2,
                maxColumns = 2,
            ),
        )
    }

    @Test
    fun `cap below the request still degrades to the cap`() {
        assertEquals(
            2,
            SettingsGroupColumnPolicy.resolveColumns(
                contentWidthPx = 1200,
                minColumnWidthPx = 300,
                requested = 3,
                maxColumns = 2,
            ),
        )
    }

    @Test
    fun `odd growth keeps each column at least the minimum width`() {
        assertEquals(
            3,
            SettingsGroupColumnPolicy.resolveColumns(
                contentWidthPx = 1050,
                minColumnWidthPx = 300,
                requested = 2,
                maxColumns = 4,
            ),
        )
    }
}
