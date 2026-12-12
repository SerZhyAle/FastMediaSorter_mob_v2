package com.sza.fastmediasorter.ui.launcher.helpers

import android.view.ContextThemeWrapper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.sza.fastmediasorter.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * S5206: in edit mode the whole pinned taskbar icon slot is the unpin target and focus stop, while
 * the corner badge stays a purely decorative cue.
 */
@Suppress("FunctionNaming") // backtick test names, project convention
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherTaskbarIconAdapterTest {

    @Test
    fun `edit mode routes unpin click and description to full slot and keeps badge decorative`() {
        var clicked: LauncherTaskbarIcon? = null
        var removed: LauncherTaskbarIcon? = null
        val adapter = LauncherTaskbarIconAdapter(
            onIconClick = { clicked = it },
            onRemoveClick = { removed = it },
        )
        val context = themedContext()
        val holder = createIconHolder(adapter, context)
        val icon = sampleIcon()

        holder.bind(LauncherTaskbarRow.Icon(icon, editing = true))

        val root = holder.itemView
        val badge = root.findViewById<View>(R.id.taskbarUnpinBadge)
        assertTrue(root.isClickable)
        assertTrue(root.isFocusable)
        assertFalse(root.isLongClickable)
        assertEquals(
            context.getString(R.string.launcher_edit_unpin_named, icon.label),
            root.contentDescription,
        )
        assertEquals(View.VISIBLE, badge.visibility)
        assertFalse(badge.isClickable)
        assertFalse(badge.isFocusable)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, badge.importantForAccessibility)

        root.performClick()

        assertEquals(icon, removed)
        assertEquals(null, clicked)
    }

    @Test
    fun `normal mode restores launch click, long click, label and hides badge on recycled holder`() {
        var clicked: LauncherTaskbarIcon? = null
        var longClicked: LauncherTaskbarIcon? = null
        var removed: LauncherTaskbarIcon? = null
        val adapter = LauncherTaskbarIconAdapter(
            onIconClick = { clicked = it },
            onIconLongClick = { _, item ->
                longClicked = item
                true
            },
            onRemoveClick = { removed = it },
        )
        val context = themedContext()
        val holder = createIconHolder(adapter, context)
        val icon = sampleIcon()

        holder.bind(LauncherTaskbarRow.Icon(icon, editing = true))
        holder.bind(LauncherTaskbarRow.Icon(icon, editing = false))

        val root = holder.itemView
        val badge = root.findViewById<View>(R.id.taskbarUnpinBadge)
        assertEquals(View.GONE, badge.visibility)
        assertTrue(root.isClickable)
        assertEquals(icon.label, root.contentDescription)

        root.performClick()
        assertTrue(root.performLongClick())

        assertEquals(icon, clicked)
        assertEquals(icon, longClicked)
        assertEquals(null, removed)
    }

    @Test
    fun `taskbar slot dimensions meet the ordinary 48 dp touch floor on both axes`() {
        val resources = themedContext().resources
        val floor = resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        val slotAlong = resources.getDimensionPixelSize(R.dimen.launcher_taskbar_icon_size) +
            BOTH_SIDES * resources.getDimensionPixelSize(R.dimen.launcher_taskbar_item_spacing)
        val slotAcross = resources.getDimensionPixelSize(R.dimen.launcher_taskbar_height)

        assertTrue("slot along-bar extent ($slotAlong) below touch floor ($floor)", slotAlong >= floor)
        assertTrue("slot across-bar extent ($slotAcross) below touch floor ($floor)", slotAcross >= floor)
    }

    @Test
    fun `long-press menu adapter renders header row disabled with hidden icon and resets recycled action rows`() {
        val context = themedContext()
        val headerLabel = context.getString(R.string.exchange_clipboard_send_label)
        val launchLabel = context.getString(R.string.launcher_app_action_launch)
        val adapter = LauncherAppShortcutAdapter(
            context,
            listOf(
                LauncherAppMenuRow.Header(headerLabel),
                LauncherAppMenuRow.Action(launchLabel, R.drawable.ic_open_in_browse) {},
            ),
        )
        val parent = FrameLayout(context)

        assertFalse(adapter.areAllItemsEnabled())
        assertFalse(adapter.isEnabled(0))
        assertTrue(adapter.isEnabled(1))

        val headerView = adapter.getView(0, null, parent)
        assertEquals(View.GONE, headerView.findViewById<View>(R.id.shortcutIcon).visibility)
        assertEquals(headerLabel, headerView.findViewById<TextView>(R.id.shortcutLabel).text)

        val recycledActionView = adapter.getView(1, headerView, parent)
        assertEquals(View.VISIBLE, recycledActionView.findViewById<View>(R.id.shortcutIcon).visibility)
        assertEquals(launchLabel, recycledActionView.findViewById<TextView>(R.id.shortcutLabel).text)
    }

    private fun themedContext(): ContextThemeWrapper =
        ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_FastMediaSorter)

    private fun createIconHolder(
        adapter: LauncherTaskbarIconAdapter,
        context: ContextThemeWrapper,
    ): LauncherTaskbarIconAdapter.IconViewHolder =
        adapter.onCreateViewHolder(FrameLayout(context), VIEW_TYPE_ICON) as LauncherTaskbarIconAdapter.IconViewHolder

    private fun sampleIcon(): LauncherTaskbarIcon = LauncherTaskbarIcon(
        id = SAMPLE_ID,
        label = SAMPLE_LABEL,
        iconRes = R.drawable.ic_launcher_mode,
        iconDrawable = null,
        position = 0,
    )

    private companion object {
        const val VIEW_TYPE_ICON = 0
        const val BOTH_SIDES = 2
        const val SAMPLE_ID = "app:com.example.clock"
        const val SAMPLE_LABEL = "Clock"
    }
}
