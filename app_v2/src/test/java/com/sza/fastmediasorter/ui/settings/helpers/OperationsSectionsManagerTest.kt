package com.sza.fastmediasorter.ui.settings.helpers

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.local.preferences.CollapsibleSectionStore
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OperationsSectionsManagerTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun scrollDescendantToTop_scrollsNestedScrollViewToTargetTop() {
        val scrollView = NestedScrollView(context)
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val target = View(context)
        card.addView(target)
        content.addView(card)
        scrollView.addView(content)

        scrollView.layout(0, 0, VIEWPORT_WIDTH, VIEWPORT_HEIGHT)
        content.layout(0, 0, VIEWPORT_WIDTH, CONTENT_HEIGHT)
        card.layout(0, CARD_TOP, VIEWPORT_WIDTH, CONTENT_HEIGHT)
        target.layout(0, TARGET_TOP_IN_CARD, VIEWPORT_WIDTH, TARGET_TOP_IN_CARD + TARGET_HEIGHT)

        val scrolled = OperationsSectionsManager.scrollDescendantToTop(target)

        assertTrue(scrolled)
        assertEquals(CARD_TOP + TARGET_TOP_IN_CARD, scrollView.scrollY)
    }

    @Test
    fun scrollDescendantToTop_scrollsScrollViewToTargetTop() {
        val scrollView = ScrollView(context)
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val target = View(context)
        card.addView(target)
        content.addView(card)
        scrollView.addView(content)

        scrollView.layout(0, 0, VIEWPORT_WIDTH, VIEWPORT_HEIGHT)
        content.layout(0, 0, VIEWPORT_WIDTH, CONTENT_HEIGHT)
        card.layout(0, CARD_TOP, VIEWPORT_WIDTH, CONTENT_HEIGHT)
        target.layout(0, TARGET_TOP_IN_CARD, VIEWPORT_WIDTH, TARGET_TOP_IN_CARD + TARGET_HEIGHT)

        val scrolled = OperationsSectionsManager.scrollDescendantToTop(target)

        assertTrue(scrolled)
        assertEquals(CARD_TOP + TARGET_TOP_IN_CARD, scrollView.scrollY)
    }

    @Test
    fun scrollDescendantToTop_returnsFalseWhenNoScrollAncestorExists() {
        val container = LinearLayout(context)
        val target = View(context)
        container.addView(target)
        container.layout(0, 0, VIEWPORT_WIDTH, VIEWPORT_HEIGHT)
        target.layout(0, 0, VIEWPORT_WIDTH, TARGET_HEIGHT)

        val scrolled = OperationsSectionsManager.scrollDescendantToTop(target)

        assertFalse(scrolled)
    }

    @Test
    fun expandImmediately_expandsCollapsedSectionAndPersistsWithoutAnimation() {
        val values = mutableMapOf<String, Boolean>()
        val store = object : CollapsibleSectionStore {
            override fun isExpanded(key: String, default: Boolean): Boolean =
                values[key] ?: default

            override fun setExpanded(key: String, expanded: Boolean) {
                values[key] = expanded
            }

            override fun clearKeysWithPrefix(prefix: String) {
                values.keys.removeAll { it.startsWith(prefix) }
            }
        }
        val manager = CollapsibleSectionsManager(store)
        // The header layout resolves theme attributes that the bare application context does not carry.
        val header = CollapsibleSectionHeader(ContextThemeWrapper(context, R.style.Theme_FastMediaSorter))
        val container = LinearLayout(context)
        var anyExpanded: Boolean? = null
        manager.onAnyExpandedChanged = { anyExpanded = it }

        manager.register(header, container, "operations__additional_programs", defaultExpanded = false)
        assertFalse(container.isVisible)

        val expanded = manager.expandImmediately(header)

        assertTrue(expanded)
        assertTrue(header.isExpanded())
        assertTrue(container.isVisible)
        assertEquals(true, values["operations__additional_programs"])
        assertEquals(true, anyExpanded)
    }

    private companion object {
        const val VIEWPORT_WIDTH = 1080
        const val VIEWPORT_HEIGHT = 800
        const val CONTENT_HEIGHT = 3000
        const val CARD_TOP = 900
        const val TARGET_TOP_IN_CARD = 20
        const val TARGET_HEIGHT = 120
    }
}
