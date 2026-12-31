package com.sza.fastmediasorter.ui.exchange.helpers

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemExchangeServerCardBinding
import com.sza.fastmediasorter.databinding.ItemExchangeStaleServersHeaderBinding
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.ui.exchange.ExchangeServerCard
import com.sza.fastmediasorter.ui.exchange.ExchangeServerStatus

/** One card per exchange account entry on the "My devices" screen (S4156 strategic 6.3). */
class ExchangeServerCardAdapter(
    private val onOpen: (DeviceExchangeAccountEntry) -> Unit,
    private val onSignInAgain: (DeviceExchangeAccountEntry) -> Unit,
    private val onWhatToTry: (DeviceExchangeAccountEntry) -> Unit,
    private val onMenu: (View, DeviceExchangeAccountEntry) -> Unit,
    private val onRemove: (DeviceExchangeAccountEntry) -> Unit = {},
    private val onLinkAgain: (DeviceExchangeAccountEntry) -> Unit = onSignInAgain,
    private val onForget: (DeviceExchangeAccountEntry) -> Unit = onRemove,
) : ListAdapter<ExchangeServerCardAdapter.ListItem, RecyclerView.ViewHolder>(Diff) {

    sealed interface ListItem {
        val itemKey: String

        data class Server(val card: ExchangeServerCard) : ListItem {
            override val itemKey: String get() = "server:${card.entry.identity}"
        }

        data class StaleHeader(
            val count: Int,
            val expanded: Boolean,
            val singleEntry: DeviceExchangeAccountEntry?,
        ) : ListItem {
            override val itemKey: String get() = "stale-servers-header"
        }
    }

    private var staleExpanded = false
    private var lastCards: List<ExchangeServerCard> = emptyList()

    fun submitCards(cards: List<ExchangeServerCard>) {
        lastCards = cards
        rebuildList()
    }

    private fun toggleStaleExpanded() {
        staleExpanded = !staleExpanded
        rebuildList()
    }

    private fun rebuildList() {
        val (stale, active) = lastCards.partition { it.isStale }
        val items = mutableListOf<ListItem>()
        active.forEach { items += ListItem.Server(it) }
        if (stale.isNotEmpty()) {
            val singleEntry = stale.singleOrNull()?.entry
            items += ListItem.StaleHeader(
                count = stale.size,
                expanded = staleExpanded,
                singleEntry = singleEntry,
            )
            if (staleExpanded) {
                stale.forEach { items += ListItem.Server(it) }
            }
        }
        submitList(items)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is ListItem.Server -> VIEW_TYPE_SERVER
        is ListItem.StaleHeader -> VIEW_TYPE_STALE_HEADER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_STALE_HEADER -> StaleHeaderHolder(
                ItemExchangeStaleServersHeaderBinding.inflate(inflater, parent, false),
            )
            else -> Holder(ItemExchangeServerCardBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ListItem.Server -> (holder as Holder).bind(item.card)
            is ListItem.StaleHeader -> (holder as StaleHeaderHolder).bind(item)
        }
    }

    inner class StaleHeaderHolder(
        private val binding: ItemExchangeStaleServersHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ListItem.StaleHeader) {
            val context = binding.root.context
            val single = item.singleEntry
            binding.textStaleServersTitle.text = if (single != null) {
                context.getString(R.string.exchange_devices_stale_server_single, entryLabel(single))
            } else {
                context.getString(R.string.exchange_devices_stale_servers, item.count)
            }
            binding.iconStaleServersChevron.setImageResource(
                if (item.expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more,
            )
            binding.layoutStaleServersToggle.setOnClickListener { toggleStaleExpanded() }
            binding.btnStaleServerRemove.isVisible = single != null
            if (single != null) {
                binding.btnStaleServerRemove.setOnClickListener { onRemove(single) }
            } else {
                binding.btnStaleServerRemove.setOnClickListener(null)
            }
        }
    }

    inner class Holder(private val binding: ItemExchangeServerCardBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(card: ExchangeServerCard) {
            val context = binding.root.context
            val entry = card.entry
            binding.textExchangeServerAddress.text = address(entry)
            binding.textExchangeServerLogin.text = context.getString(R.string.exchange_devices_card_login, entry.login)
            binding.textExchangeServerStatus.text = when (val status = card.status) {
                ExchangeServerStatus.Checking -> context.getString(R.string.exchange_devices_status_checking)
                is ExchangeServerStatus.Online ->
                    context.getString(R.string.exchange_devices_status_online, status.deviceCount)
                is ExchangeServerStatus.Failed -> context.getString(ExchangeMessageText.what(status.message))
                ExchangeServerStatus.Offline ->
                    context.getString(ExchangeMessageText.what(ExchangeMessage.SERVER_OFFLINE))
            }
            val revoked = card.isRevoked
            val signInAgain = !revoked && card.needsSignInAgain
            val offline = !revoked && card.isOffline
            val stale = !revoked && card.isStale
            binding.textExchangeServerOutgoing.isVisible = entry.outgoing && !revoked
            if (revoked) {
                binding.textExchangeServerStatus.text =
                    context.getString(ExchangeMessageText.what(ExchangeMessage.DEVICE_REVOKED))
            }
            binding.layoutExchangeServerRevokedActions.isVisible = revoked
            binding.btnExchangeServerDevices.isVisible = !revoked && !signInAgain && !offline
            binding.btnExchangeServerSignInAgain.isVisible = signInAgain
            binding.btnExchangeServerWhatToTry.isVisible = offline && !stale
            binding.btnExchangeServerRemove.isVisible = stale
            binding.btnExchangeServerMenu.nextFocusLeftId = when {
                revoked -> R.id.btnExchangeServerForget
                signInAgain -> R.id.btnExchangeServerSignInAgain
                stale -> R.id.btnExchangeServerRemove
                offline -> R.id.btnExchangeServerWhatToTry
                else -> R.id.btnExchangeServerDevices
            }
            binding.root.setOnClickListener { if (revoked) onLinkAgain(entry) else onOpen(entry) }
            binding.btnExchangeServerDevices.setOnClickListener { onOpen(entry) }
            binding.btnExchangeServerSignInAgain.setOnClickListener { onSignInAgain(entry) }
            binding.btnExchangeServerWhatToTry.setOnClickListener { onWhatToTry(entry) }
            binding.btnExchangeServerRemove.setOnClickListener { onRemove(entry) }
            binding.btnExchangeServerLinkAgain.setOnClickListener { onLinkAgain(entry) }
            binding.btnExchangeServerForget.setOnClickListener { onForget(entry) }
            binding.btnExchangeServerMenu.setOnClickListener { onMenu(it, entry) }
        }
    }

    private object Diff : DiffUtil.ItemCallback<ListItem>() {
        override fun areItemsTheSame(old: ListItem, new: ListItem) = old.itemKey == new.itemKey

        override fun areContentsTheSame(old: ListItem, new: ListItem) = old == new
    }

    companion object {
        private const val VIEW_TYPE_SERVER = 0
        private const val VIEW_TYPE_STALE_HEADER = 1

        /** The address as the user typed it: IPv6 in brackets, so the port stays readable. */
        fun address(entry: DeviceExchangeAccountEntry): String = entry.serverAddress()

        /** Distinguishes two accounts on the same server by naming the login alongside the server address. */
        fun entryLabel(entry: DeviceExchangeAccountEntry): String = entry.serverLabel()
    }
}
