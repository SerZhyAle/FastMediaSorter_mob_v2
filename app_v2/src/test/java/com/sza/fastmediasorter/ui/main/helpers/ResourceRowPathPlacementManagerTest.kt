package com.sza.fastmediasorter.ui.main.helpers

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemResourceBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// The legacy paint shadow measures one pixel per character, so no text would ever be too wide to sit beside.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResourceRowPathPlacementManagerTest {

    private fun inflateRow(): ItemResourceBinding {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val themed = ContextThemeWrapper(base, R.style.Theme_FastMediaSorter)
        val binding = ItemResourceBinding.inflate(LayoutInflater.from(themed))
        ResourceRowPathPlacementManager(binding).attach()
        return binding
    }

    private fun measureAtPortraitWidth(binding: ItemResourceBinding) {
        val widthSpec = MeasureSpec.makeMeasureSpec(PORTRAIT_WIDTH_PX, MeasureSpec.EXACTLY)
        val heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        binding.root.measure(widthSpec, heightSpec)
    }

    private fun measureAndLayoutAtPortraitWidth(binding: ItemResourceBinding) {
        measureAtPortraitWidth(binding)
        binding.root.layout(0, 0, binding.root.measuredWidth, binding.root.measuredHeight)
    }

    @Test
    fun `narrow row with status chips stacks metadata below title and frees path and source chip`() {
        val binding = inflateRow()
        binding.tvResourceName.text = "Sorted photos"
        binding.tvFileCount.text = "Not counted yet"
        binding.tvMediaTypes.text = "IVAGTPEO"
        binding.tvDestinationBadge.visibility = View.VISIBLE
        binding.tvDestinationBadge.text = "2"
        binding.tvDestinationMark.visibility = View.VISIBLE
        binding.tvDestinationMark.text = "->"
        binding.tvAvailabilityIndicator.visibility = View.VISIBLE
        binding.tvAvailabilityIndicator.text = "Sign-in needed"
        binding.tvResourcePath.visibility = View.VISIBLE
        binding.tvResourcePath.text = "GOOGLE_DRIVE / Sorted"
        binding.tvResourceType.visibility = View.VISIBLE
        binding.tvResourceType.text = "Cloud"

        measureAtPortraitWidth(binding)

        val nameLp = binding.tvResourceName.layoutParams as ConstraintLayout.LayoutParams
        val countLp = binding.tvFileCount.layoutParams as ConstraintLayout.LayoutParams
        val pathLp = binding.tvResourcePath.layoutParams as ConstraintLayout.LayoutParams
        val chipLp = binding.tvResourceType.layoutParams as ConstraintLayout.LayoutParams

        assertEquals(R.id.barrierSideActionsStart, nameLp.endToStart)
        assertEquals(R.id.tvResourceName, countLp.topToBottom)
        assertEquals(R.id.ivResourceTypeIcon, countLp.startToEnd)
        assertEquals(R.id.barrierMetaBottom, pathLp.topToBottom)
        assertEquals(R.id.barrierSideActionsStart, pathLp.endToStart)
        assertEquals(R.id.barrierSideActionsStart, chipLp.endToStart)
    }

    @Test
    fun `narrow row without path moves source chip below barrierMetaBottom when metadata stacks`() {
        val binding = inflateRow()
        binding.tvResourceName.text = "All Documents And Books"
        binding.tvFileCount.text = "Documents open in added folders"
        binding.tvMediaTypes.text = ""
        binding.tvResourcePath.visibility = View.GONE
        binding.tvResourceType.visibility = View.VISIBLE
        binding.tvResourceType.text = "Local"

        measureAtPortraitWidth(binding)

        val countLp = binding.tvFileCount.layoutParams as ConstraintLayout.LayoutParams
        val chipLp = binding.tvResourceType.layoutParams as ConstraintLayout.LayoutParams

        assertEquals(R.id.tvResourceName, countLp.topToBottom)
        assertEquals(R.id.barrierMetaBottom, chipLp.topToBottom)
        assertEquals(R.id.barrierSideActionsStart, chipLp.endToStart)
    }

    @Test
    fun `short row with compact metadata keeps metadata beside title`() {
        val binding = inflateRow()
        binding.tvResourceName.text = "mp3"
        binding.tvFileCount.text = "18 files"
        binding.tvMediaTypes.text = "A"
        binding.tvDestinationBadge.visibility = View.GONE
        binding.tvDestinationMark.visibility = View.GONE
        binding.tvAvailabilityIndicator.visibility = View.GONE
        binding.tvResourcePath.visibility = View.GONE
        binding.tvResourceType.visibility = View.VISIBLE
        binding.tvResourceType.text = "SFTP"

        measureAtPortraitWidth(binding)

        val nameLp = binding.tvResourceName.layoutParams as ConstraintLayout.LayoutParams
        val countLp = binding.tvFileCount.layoutParams as ConstraintLayout.LayoutParams

        assertEquals(R.id.barrierNameEnd, nameLp.endToStart)
        assertEquals(R.id.tvResourceName, countLp.baselineToBaseline)
        assertEquals(ConstraintLayout.LayoutParams.UNSET, countLp.topToBottom)
    }

    @Test
    fun `wrapped title with hidden path places comment below source chip`() {
        val binding = inflateRow()
        binding.tvResourceName.text = "Recent\nMedia"
        binding.tvFileCount.text = "297 files - IVAG"
        binding.tvMediaTypes.text = "ALL"
        binding.tvResourcePath.visibility = View.GONE
        binding.tvResourceType.visibility = View.VISIBLE
        binding.tvResourceType.text = "Local"
        binding.tvResourceComment.visibility = View.VISIBLE
        binding.tvResourceComment.text = "Recently opened local media files"

        measureAndLayoutAtPortraitWidth(binding)

        val headerTop = binding.rootLayout.top
        assertTrue(binding.tvResourceComment.top >= binding.rootLayout.bottom)
        assertTrue(binding.tvResourceComment.top >= headerTop + binding.tvResourceType.bottom)
        assertTrue(binding.tvResourceComment.top >= headerTop + binding.tvResourceName.bottom)
        assertTrue(binding.tvResourceComment.top >= headerTop + binding.btnMoreActions.bottom)
    }

    @Test
    fun `stacked metadata column never overlaps the address`() {
        val binding = inflateRow()
        binding.tvResourceName.text = "FMS_SCEN_5804"
        binding.tvFileCount.text = "5 files"
        binding.tvMediaTypes.text = "ALL"
        binding.tvDestinationBadge.visibility = View.VISIBLE
        binding.tvDestinationBadge.text = "3"
        binding.tvDestinationMark.visibility = View.VISIBLE
        binding.tvDestinationMark.text = "->"
        binding.tvResourcePath.visibility = View.VISIBLE
        binding.tvResourcePath.text = "/storage/emulated/0/Download/FMS_SCEN_5804"

        measureAndLayoutAtPortraitWidth(binding)

        val pathTop = binding.tvResourcePath.top
        val pathEnd = binding.tvResourcePath.right
        listOf(binding.tvFileCount, binding.tvMediaTypes, binding.tvDestinationBadge).forEach { meta ->
            assertTrue(meta.bottom <= pathTop || meta.left >= pathEnd)
        }
    }

    private companion object {
        // 360dp at Robolectric default mdpi (1.0 density).
        const val PORTRAIT_WIDTH_PX = 360
    }
}
