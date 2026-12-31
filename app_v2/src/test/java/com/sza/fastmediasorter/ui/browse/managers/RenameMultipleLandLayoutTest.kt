package com.sza.fastmediasorter.ui.browse.managers

import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogRenameMultipleBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The room for typing several names on a phone in landscape. The sizes are the ones measured on a 2400x1080
 * screen with the keyboard up: the dialog is [DIALOG_PX] high and its title row takes [TITLE_PX] of that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w914dp-h411dp-land-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RenameMultipleLandLayoutTest {

    private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_FastMediaSorter)

    @Test
    fun `a whole field fits above the buttons once the title gave way`() {
        val natural = laidOut(ROOMY_PX).etRenamePattern.height
        val binding = laidOut(DIALOG_PX) { root ->
            root.updatePadding(top = 0, bottom = root.resources.getDimensionPixelSize(R.dimen.padding_tiny))
        }

        assertEquals("the field must not be squeezed", natural, binding.etRenamePattern.height)
        val field = binding.etRenamePattern.boundsIn(binding)
        val rowBottom = (binding.tilRenamePattern.parent as View).bottom
        assertTrue("the field ends at ${field.bottom}, its row at $rowBottom", field.bottom <= rowBottom)
        assertTrue("the buttons stay in the window", binding.btnApply.boundsIn(binding).bottom <= DIALOG_PX)
    }

    @Test
    fun `beside the title the fields get no whole line`() {
        val binding = laidOut(DIALOG_PX - TITLE_PX)

        val row = binding.tilRenamePattern.parent as View
        assertTrue("the row is ${row.height}px", row.height < binding.btnApply.height)
    }

    private fun laidOut(heightPx: Int, prepare: (View) -> Unit = {}): DialogRenameMultipleBinding {
        val binding = DialogRenameMultipleBinding.inflate(LayoutInflater.from(context))
        binding.rvFileNames.layoutManager = LinearLayoutManager(context)
        binding.rvFileNames.adapter = BrowseRenameFilesAdapter(mutableListOf("pic_blue.jpg", "pic_red.jpg"))
        prepare(binding.root)
        binding.root.measure(
            View.MeasureSpec.makeMeasureSpec(WIDTH_PX, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.AT_MOST),
        )
        binding.root.layout(0, 0, binding.root.measuredWidth, binding.root.measuredHeight)
        return binding
    }

    private fun View.boundsIn(binding: DialogRenameMultipleBinding): Rect = Rect().also { bounds ->
        getDrawingRect(bounds)
        binding.root.offsetDescendantRectToMyCoords(this, bounds)
    }

    private companion object {
        const val WIDTH_PX = 1425
        const val DIALOG_PX = 306
        const val TITLE_PX = 178
        const val ROOMY_PX = 1000
    }
}
