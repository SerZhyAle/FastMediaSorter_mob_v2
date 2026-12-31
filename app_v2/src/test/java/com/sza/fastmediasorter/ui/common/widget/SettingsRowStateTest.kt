package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.os.Parcelable
import android.util.SparseArray
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Rows of one kind share the ids of their inner controls; a rotation must not mix up their values. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsRowStateTest {

    private val context: Context = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext(),
        R.style.Theme_FastMediaSorter,
    )

    private fun screenOf(first: View, second: View) = LinearLayout(context).apply {
        id = SCREEN_ID
        addView(first.apply { id = FIRST_ID })
        addView(second.apply { id = SECOND_ID })
    }

    private fun rotate(from: View, to: View) {
        val state = SparseArray<Parcelable>()
        from.saveHierarchyState(state)
        to.restoreHierarchyState(state)
    }

    @Test
    fun `a switch keeps its own value and reports no change`() {
        val old = screenOf(
            SettingsToggleRow(context).apply { isChecked = true },
            SettingsToggleRow(context).apply { isChecked = false },
        )
        val reported = mutableListOf<Boolean>()
        val first = SettingsToggleRow(context).apply { setOnCheckedChangeListener { reported += it } }
        val second = SettingsToggleRow(context).apply { setOnCheckedChangeListener { reported += it } }

        rotate(old, screenOf(first, second))

        assertTrue(first.isChecked)
        assertFalse(second.isChecked)
        assertEquals(emptyList<Boolean>(), reported)
    }

    @Test
    fun `a checkbox keeps its own value`() {
        val old = screenOf(
            FormCheckboxRow(context).apply { isChecked = true },
            FormCheckboxRow(context).apply { isChecked = false },
        )
        val first = FormCheckboxRow(context)
        val second = FormCheckboxRow(context)

        rotate(old, screenOf(first, second))

        assertTrue(first.isChecked)
        assertFalse(second.isChecked)
    }

    @Test
    fun `an input keeps its own text`() {
        val old = screenOf(
            SettingsInputRow(context).apply { text = "8080" },
            SettingsInputRow(context).apply { text = "30" },
        )
        val first = SettingsInputRow(context)
        val second = SettingsInputRow(context)

        rotate(old, screenOf(first, second))

        assertEquals("8080", first.text.toString())
        assertEquals("30", second.text.toString())
    }

    @Test
    fun `a dropdown shows what its screen selected`() {
        val entries = listOf("one", "two")
        val old = screenOf(dropdown(entries, 0), dropdown(entries, 1))
        val first = dropdown(entries, 0)
        val second = dropdown(entries, 1)

        rotate(old, screenOf(first, second))

        assertEquals("one", shownValue(first))
        assertEquals("two", shownValue(second))
    }

    private fun dropdown(entries: List<String>, selected: Int) = SettingsDropdownRow(context).apply {
        setEntries(entries)
        setSelection(selected)
    }

    private fun shownValue(row: SettingsDropdownRow): String =
        row.findViewById<android.widget.TextView>(R.id.sdr_value).text.toString()

    private companion object {
        const val SCREEN_ID = 1001
        const val FIRST_ID = 1002
        const val SECOND_ID = 1003
    }
}
