package com.sza.fastmediasorter.ui.tourist.hikes.helpers

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemTouristHikeBinding
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter

/**
 * FMSAND-5666: one saved walk per row - title, date and the distance, climb, descent and time line.
 * The row speaks as one sentence so a screen reader does not stop on each of its three lines.
 */
class TouristHikeLogAdapter(
    private val renderer: TouristHikeTextRenderer,
    private val valueFormatter: TouristTileValueFormatter,
    private val onOpen: (TouristHike) -> Unit,
) : ListAdapter<TouristHike, TouristHikeLogAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemTouristHikeBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val hike = getItem(position)
        val context = holder.binding.root.context
        val date = renderer.moment(hike.endedAtMillis)
        val distance = valueFormatter.tripDistance(hike.distanceMeters).joined()
        val gain = valueFormatter.elevation(hike.gainMeters).joined()
        val loss = valueFormatter.elevation(hike.lossMeters).joined()
        val duration = valueFormatter.duration(hike.elapsedMillis)
        holder.binding.tvHikeTitle.text = hike.title
        holder.binding.tvHikeDate.text = date
        holder.binding.tvHikeDetail.text =
            context.getString(R.string.tourist_hike_row_detail, distance, gain, loss, duration)
        holder.binding.root.contentDescription = context.getString(
            R.string.tourist_hike_row_description,
            hike.title,
            date,
            distance,
            gain,
            loss,
            duration,
        )
        holder.binding.root.setOnClickListener { onOpen(hike) }
    }

    class Holder(val binding: ItemTouristHikeBinding) : RecyclerView.ViewHolder(binding.root)

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<TouristHike>() {
            override fun areItemsTheSame(old: TouristHike, new: TouristHike): Boolean = old.id == new.id

            override fun areContentsTheSame(old: TouristHike, new: TouristHike): Boolean = old == new
        }
    }
}
