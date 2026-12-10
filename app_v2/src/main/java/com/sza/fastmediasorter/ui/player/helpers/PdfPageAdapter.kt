package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import android.graphics.ColorFilter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * RecyclerView adapter for vertical PDF scroll mode.
 * Renders PDF pages on demand using [PdfRendererWrapper] with [PdfBitmapCache].
 *
 * Design:
 * - Each ViewHolder displays one page as an ImageView
 * - Pages are rendered lazily when they become visible
 * - LruCache keeps most recent pages in memory
 * - All rendering goes through PdfRendererWrapper (Mutex-protected)
 */
class PdfPageAdapter(
    private val rendererWrapper: PdfRendererWrapper,
    private val bitmapCache: PdfBitmapCache,
    private val coroutineScope: CoroutineScope,
    private var renderWidth: Int,
    private val pageViewListener: PageViewListener? = null,
) : RecyclerView.Adapter<PdfPageAdapter.PageViewHolder>() {

    /** Told when a page view starts or stops showing a rendered page. */
    interface PageViewListener {
        fun onPageViewShown(view: ImageView, pageIndex: Int)
        fun onPageViewRecycled(view: ImageView)
    }

    private var colorFilter: ColorFilter? = null

    class PageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val imageView: ImageView = itemView.findViewById(R.id.ivPdfPage)
        val progressBar: ProgressBar = itemView.findViewById(R.id.pbPdfPageLoading)
        var renderJob: Job? = null
        var shownPage: Int = RecyclerView.NO_POSITION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_pdf_page, parent, false)
        return PageViewHolder(view)
    }

    override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
        // Cancel any previous render job for this ViewHolder
        holder.renderJob?.cancel()

        val cached = bitmapCache.get(position)
        if (cached != null) {
            holder.imageView.setImageBitmap(cached)
            holder.imageView.colorFilter = colorFilter
            holder.progressBar.visibility = View.GONE
            holder.imageView.visibility = View.VISIBLE
            holder.shownPage = position
            pageViewListener?.onPageViewShown(holder.imageView, position)
            return
        }

        // A zoom re-render rebinds the same holder: keep the softer page on screen until the
        // sharper one arrives instead of blanking every visible page.
        if (holder.shownPage != position || holder.imageView.drawable == null) {
            holder.progressBar.visibility = View.VISIBLE
            holder.imageView.visibility = View.INVISIBLE
        }

        val width = renderWidth
        holder.renderJob = coroutineScope.launch(Dispatchers.IO) {
            val bitmap = rendererWrapper.renderPage(position, width)
            withContext(Dispatchers.Main) {
                // A bitmap rendered for a superseded width must not land in the cache.
                val fresh = bitmap?.takeIf { width == renderWidth }
                if (fresh != null && holder.bindingAdapterPosition == position) {
                    bitmapCache.put(position, fresh)
                    holder.imageView.setImageBitmap(bitmap)
                    holder.imageView.colorFilter = colorFilter
                    holder.progressBar.visibility = View.GONE
                    holder.imageView.visibility = View.VISIBLE
                    holder.shownPage = position
                    pageViewListener?.onPageViewShown(holder.imageView, position)
                } else if (fresh != null) {
                    // ViewHolder was recycled, cache bitmap for later
                    bitmapCache.put(position, fresh)
                }
            }
        }
    }

    // A view the recycler kept aside comes back without being bound again.
    override fun onViewAttachedToWindow(holder: PageViewHolder) {
        super.onViewAttachedToWindow(holder)
        val position = holder.bindingAdapterPosition
        if (position != RecyclerView.NO_POSITION && holder.imageView.drawable != null) {
            pageViewListener?.onPageViewShown(holder.imageView, position)
        }
    }

    override fun onViewRecycled(holder: PageViewHolder) {
        super.onViewRecycled(holder)
        holder.renderJob?.cancel()
        holder.renderJob = null
        pageViewListener?.onPageViewRecycled(holder.imageView)
        holder.imageView.setImageBitmap(null)
        holder.shownPage = RecyclerView.NO_POSITION
    }

    override fun getItemCount(): Int = rendererWrapper.pageCount

    /**
     * Apply a color filter to all page ImageViews (for night mode, sepia).
     */
    fun setColorFilter(filter: ColorFilter?) {
        this.colorFilter = filter
        notifyItemRangeChanged(0, itemCount)
    }

    /**
     * Invalidate all cached bitmaps and force re-render.
     */
    fun invalidateCache() {
        bitmapCache.clear()
        notifyItemRangeChanged(0, itemCount)
    }

    /**
     * Re-render every page at [width] pixels. The payload keeps the change on the bound holders,
     * so the default item animator does not swap in blank holders for a cross-fade.
     */
    fun setRenderWidth(width: Int) {
        if (width == renderWidth) return
        renderWidth = width
        bitmapCache.clear()
        notifyItemRangeChanged(0, itemCount, PAYLOAD_RERENDER)
    }

    private companion object {
        const val PAYLOAD_RERENDER = "rerender"
    }
}
