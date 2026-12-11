package com.sza.fastmediasorter.ui.networkmonitor.history

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.databinding.ItemNetworkMeasurementBinding
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.model.networkmonitor.NetworkMeasurement
import com.sza.fastmediasorter.domain.model.networkmonitor.NetworkMeasurementKind
import java.util.Locale

/**
 * S1433: the stored measurements, newest first.
 *
 * A `ListAdapter` rather than a joined text block, unlike the Bluetooth section's short device list: the
 * history is capped in the hundreds, and inflating that many rows into a `ScrollView` would build the whole
 * list on every store write.
 *
 * S3101: the row's stamp is a user-facing clock reading, so it comes from [QuantityFormatter] and the
 * app's own unit system - `DateUtils` would hand the 12/24-hour choice back to the device setting.
 */
class NetworkHistoryAdapter(
    private val quantityFormatter: QuantityFormatter,
    private val unitSystem: () -> UnitSystem,
) : ListAdapter<NetworkMeasurement, NetworkHistoryAdapter.MeasurementViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MeasurementViewHolder {
        val binding = ItemNetworkMeasurementBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return MeasurementViewHolder(binding)
    }

    override fun onBindViewHolder(holder: MeasurementViewHolder, position: Int) {
        holder.bind(getItem(position), quantityFormatter, unitSystem())
    }

    class MeasurementViewHolder(
        private val binding: ItemNetworkMeasurementBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(
            measurement: NetworkMeasurement,
            quantityFormatter: QuantityFormatter,
            unitSystem: UnitSystem,
        ) {
            binding.measurementTime.text = quantityFormatter.format(
                Quantity.DateTime(measurement.takenAtMillis),
                unitSystem,
            )
            binding.measurementKind.setText(measurement.kind.toLabelRes())
            binding.measurementNetwork.text = measurement.networkLabel
            binding.measurementResult.text = measurement.resultWithNumbers(binding.root.context)
            binding.measurementOutcome.setText(
                if (measurement.succeeded) {
                    R.string.network_monitor_history_outcome_ok
                } else {
                    R.string.network_monitor_history_outcome_failed
                }
            )
        }
    }

    private companion object {

        /**
         * Identity is the store's own id, and content is the whole row.
         *
         * A stored measurement is never edited, so equality by value is exact here rather than an
         * approximation - a row that differs at all is a different measurement.
         */
        val DIFF = object : DiffUtil.ItemCallback<NetworkMeasurement>() {

            override fun areItemsTheSame(oldItem: NetworkMeasurement, newItem: NetworkMeasurement): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(
                oldItem: NetworkMeasurement,
                newItem: NetworkMeasurement,
            ): Boolean = oldItem == newItem
        }
    }
}

/** The numbers come from the stored fields, so rows written before they were shown carry them too. */
private fun NetworkMeasurement.resultWithNumbers(context: Context): String {
    val down = downMbps
    val latency = latencyMs
    val numbers = when {
        down != null -> context.getString(
            R.string.network_monitor_result_speed_test,
            context.megabits(down),
            upMbps?.let { context.megabits(it) } ?: context.getString(R.string.network_monitor_value_unknown),
        )
        latency != null -> context.getString(R.string.network_monitor_history_latency, latency)
        else -> null
    }
    return listOfNotNull(resultText, numbers).joinToString(separator = "\n")
}

private fun Context.megabits(value: Double): String = getString(
    R.string.network_monitor_value_mbps_decimal,
    String.format(Locale.getDefault(), "%.2f", value),
)

@StringRes
private fun NetworkMeasurementKind.toLabelRes(): Int = when (this) {
    NetworkMeasurementKind.SPEED_TEST -> R.string.network_monitor_history_kind_speed_test
    NetworkMeasurementKind.RESOURCE_CHECK -> R.string.network_monitor_history_kind_resource_check
    NetworkMeasurementKind.EXTERNAL_IP -> R.string.network_monitor_history_kind_external_ip
    NetworkMeasurementKind.SUBNET_SCAN -> R.string.network_monitor_history_kind_subnet_scan
    NetworkMeasurementKind.PING -> R.string.network_monitor_history_kind_ping
    NetworkMeasurementKind.TRACEROUTE -> R.string.network_monitor_history_kind_traceroute
}
