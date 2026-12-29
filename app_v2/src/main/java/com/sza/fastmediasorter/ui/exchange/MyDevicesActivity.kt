package com.sza.fastmediasorter.ui.exchange

import android.content.Context
import android.content.Intent
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Menu
import android.view.View
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.MenuCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityMyDevicesBinding
import com.sza.fastmediasorter.domain.exchange.PendingSasApproval
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.LinkedDeviceRowUi
import com.sza.fastmediasorter.domain.model.MyDevicesPersonalUiState
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.common.support.MediaExchangePortalLinks
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeAccountDialogManager
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeFailureDialogManager
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeIntakeLaunchers
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeServerCardAdapter
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeStandardSettingsDialogManager
import com.sza.fastmediasorter.ui.exchange.helpers.LinkedDeviceAdapter
import com.sza.fastmediasorter.ui.exchange.helpers.MyDevicesDialogManager
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setContractElementId
import com.sza.fastmediasorter.ui.remotecontrol.helpers.setTitleElementId
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText
import com.sza.fastmediasorter.ui.settings.ticket.TicketComposerActivity
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * "My devices" (S4116 phase 04): one card per exchange server entry, the entry menu of S4156 strategic 6.3 and
 * "Add server". Every decision lives in [MyDevicesViewModel]; the dialogs live in [MyDevicesDialogManager].
 */
@AndroidEntryPoint
class MyDevicesActivity : BaseActivity<ActivityMyDevicesBinding>() {

    @Inject lateinit var mediaCapabilities: MediaCapabilities

    @Inject lateinit var capabilityAvailability: CapabilityAvailability

    @Suppress("unused")
    private val multimodalInputSurface: UiSurface = UiSurface.SETTINGS

    private val viewModel: MyDevicesViewModel by viewModels()

    // Eager on purpose: BaseActivity runs setupViews() after the first frame, when the activity is already
    // RESUMED, and registerForActivityResult throws once the lifecycle has reached STARTED. The lambdas below
    // read `dialogs` and `viewModel` only when a result arrives, so construction order does not matter.
    private val launchers: ExchangeIntakeLaunchers = ExchangeIntakeLaunchers(
        this,
        onText = { text -> dialogs.applyIntakeText(text) },
        onFile = { result -> dialogs.applyIntakeFile(result) },
        readUri = { uri -> viewModel.readConnectionFile(contentResolver, uri) },
    )
    private val addServerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK &&
                result.data?.getBooleanExtra(ExchangeSignInActivity.EXTRA_ASK_REMOTE_CONTROL, false) == true
            ) {
                viewModel.showRemoteControlPrompt()
            }
        }
    private val dialogs: MyDevicesDialogManager by lazy { MyDevicesDialogManager(this, viewModel, launchers) }
    private val accountDialogs: ExchangeAccountDialogManager by lazy { ExchangeAccountDialogManager(this, viewModel) }
    private val failureDialogs: ExchangeFailureDialogManager by lazy { ExchangeFailureDialogManager(this) }
    private val standardSettingsDialogs: ExchangeStandardSettingsDialogManager by lazy {
        ExchangeStandardSettingsDialogManager(this, viewModel, lifecycleScope)
    }
    private val adapter: ExchangeServerCardAdapter by lazy {
        ExchangeServerCardAdapter(
            dialogs::showDevices,
            dialogs::showSignInAgain,
            viewModel::showUnreachableChecks,
            ::showMenu,
        )
    }
    private val linkedAdapter: LinkedDeviceAdapter by lazy {
        LinkedDeviceAdapter(
            onOpenFiles = ::openLinkedDeviceFiles,
            onControl = ::openLinkedDeviceControl,
            onRemove = ::confirmRemoveLinkedDevice,
        )
    }

    override fun getViewBinding(): ActivityMyDevicesBinding = ActivityMyDevicesBinding.inflate(layoutInflater)

    override fun getMouseScrollTargetView(): View = binding.scrollExchangeServers

    // S4328: the "?" help action rides the support action bar; BaseActivity routes its click.
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_help_action, menu)
        HelpToolbarEntryManager.tintHelpAction(binding.toolbar, menu)
        return true
    }

    override fun setupViews() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.setUpNavigation(this)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
        bindPersonalElementIds()
        binding.rvLinkedDevices.layoutManager = LinearLayoutManager(this)
        binding.rvLinkedDevices.adapter = linkedAdapter
        binding.rvExchangeServers.layoutManager = LinearLayoutManager(this)
        binding.rvExchangeServers.adapter = adapter
        binding.btnMyDevicesAdd.setOnClickListener {
            startActivity(LinkDeviceActivity.createIntent(this))
        }
        binding.btnMyDevicesOffered.setOnClickListener {
            startActivity(OfferedStoragesActivity.createIntent(this))
        }
        binding.btnMyDevicesUpgradeAccept.setOnClickListener {
            startActivity(LinkDeviceActivity.createIntent(this))
        }
        binding.btnMyDevicesSasConfirm.setOnClickListener {
            viewModel.confirmIncomingSas()
        }
        binding.btnMyDevicesSasDecline.setOnClickListener {
            viewModel.declineIncomingSas()
        }
        intent.getStringExtra(EXTRA_SIGNED_IN_ENDPOINT)?.takeIf { it.isNotBlank() }?.let { endpoint ->
            viewModel.initPostSignIn(
                endpoint = endpoint,
                identity = intent.getStringExtra(EXTRA_SIGNED_IN_IDENTITY).orEmpty(),
                registered = intent.getBooleanExtra(EXTRA_SIGNED_IN_REGISTERED, false),
                askRemoteControl = intent.getBooleanExtra(EXTRA_ASK_REMOTE_CONTROL, false),
            )
        }
        binding.btnExchangeRemoteControlYes.setOnClickListener {
            viewModel.acceptFirstSignInRemoteControl()
        }
        binding.btnExchangeRemoteControlNotNow.setOnClickListener {
            viewModel.declineFirstSignInRemoteControl()
        }
        binding.btnExchangeAddServer.setOnClickListener {
            addServerLauncher.launch(ExchangeSignInActivity.createIntent(this, openMyDevicesOnSuccess = false))
        }
        binding.btnExchangeExternalControl.setOnClickListener {
            startActivity(ExternalControlActivity.intent(this))
        }
        binding.btnExchangeTicketComposer.isVisible = capabilityAvailability.isCloudAvailable()
        binding.btnExchangeTicketComposer.setOnClickListener {
            startActivity(TicketComposerActivity.createIntent(this))
        }
        binding.btnExchangePortalAddServer.setOnClickListener {
            MediaExchangePortalLinks.open(this, MediaExchangePortalLinks.Page.MY_DEVICES)
        }
        binding.btnExchangePortalServer.setOnClickListener {
            MediaExchangePortalLinks.open(this, MediaExchangePortalLinks.Page.EXCHANGE_SERVER)
        }
        // The same condition as the Connect watch menu item: the page is about that action.
        binding.btnExchangePortalWatch.isVisible = mediaCapabilities.supportsWearCompanion
        binding.btnExchangePortalWatch.setOnClickListener {
            MediaExchangePortalLinks.open(this, MediaExchangePortalLinks.Page.WATCH_EXCHANGE)
        }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.liveStatusSync) {}
        collectOnLifecycle(viewModel.personalState) { state ->
            renderPersonalState(state)
        }
        collectOnLifecycle(viewModel.pendingSasApproval) { approval ->
            renderIncomingSasPrompt(approval)
        }
        collectOnLifecycle(viewModel.cards) { cards ->
            adapter.submitList(cards)
            binding.textExchangeServersEmpty.isVisible = cards.isEmpty()
            renderPostSignInBanner(viewModel.postSignInBanner.value, cards)
        }
        collectOnLifecycle(viewModel.postSignInBanner) { banner ->
            renderPostSignInBanner(banner, viewModel.cards.value)
        }
        collectOnLifecycle(viewModel.pendingRemoteControlPrompt) { show ->
            binding.cardExchangeRemoteControlPrompt.isVisible = show
        }
        collectOnLifecycle(viewModel.messages) { message ->
            dialogs.showMessage(message)
        }
        collectOnLifecycle(viewModel.failures) { diagnosis ->
            val onSignInAgain = viewModel.lastFailureEntry?.let { entry -> { dialogs.showSignInAgain(entry) } }
            failureDialogs.show(diagnosis, onSignInAgain)
        }
        collectOnLifecycle(viewModel.signIn) { state ->
            dialogs.renderSignIn(state)
            if (state is ExchangeSignInState.Done && state.askRemoteControl) {
                viewModel.showRemoteControlPrompt()
            }
        }
        collectOnLifecycle(viewModel.devices) { dialogs.renderDevices(it) }
        collectOnLifecycle(viewModel.pairingCode) { dialogs.renderPairingCode(it) }
        collectOnLifecycle(viewModel.accountAction) { accountDialogs.render(it) }
    }

    override fun getInitialFocusView(): View? =
        binding.btnMyDevicesSasConfirm.takeIf { it.isVisible }
            ?: binding.btnExchangeSignInReadyAction.takeIf { it.isVisible }
            ?: binding.btnMyDevicesAdd.takeIf { it.isVisible }
            ?: binding.rvExchangeServers.findViewHolderForAdapterPosition(0)?.itemView
            ?: binding.btnExchangeAddServer

    private fun bindPersonalElementIds() {
        binding.toolbar.setTitleElementId(MyDevicesElementIds.MY_DEVICES)
        binding.btnMyDevicesAdd.setContractElementId(MyDevicesElementIds.ADD)
        binding.btnMyDevicesOffered.setContractElementId(MyDevicesElementIds.OFFERED_SCREEN)
        binding.textMyDevicesEmpty.setContractElementId(MyDevicesElementIds.EMPTY)
        binding.cardMyDevicesUpgradeOffer.setContractElementId(MyDevicesElementIds.UPGRADE_OFFER)
        binding.textMyDevicesServerUpdate.setContractElementId(MyDevicesElementIds.SERVER_UPDATE)
        binding.cardMyDevicesLog.setContractElementId(MyDevicesElementIds.LOG)
        binding.textMyDevicesSasPrompt.setContractElementId(LinkDeviceElementIds.SAS_PROMPT)
        binding.textMyDevicesSasCode.setContractElementId(LinkDeviceElementIds.SAS_CODE)
        binding.btnMyDevicesSasConfirm.setContractElementId(LinkDeviceElementIds.CONFIRM)
    }

    private fun renderPersonalState(state: MyDevicesPersonalUiState) {
        val rows = state.linkedDevices + state.legacyDevices
        linkedAdapter.submitList(rows)
        binding.rvLinkedDevices.isVisible = rows.isNotEmpty()
        binding.textMyDevicesEmpty.isVisible = state.showEmptyState && state.legacyDevices.isEmpty()
        binding.cardMyDevicesUpgradeOffer.isVisible = state.showUpgradeOffer
        binding.textMyDevicesServerUpdate.isVisible = state.showServerUpdateNotice
        renderRecentRequestsLog(state.recentRequests, state.deviceNamesById)
    }

    private fun renderIncomingSasPrompt(approval: PendingSasApproval?) {
        binding.cardMyDevicesSasPrompt.isVisible = approval != null
        if (approval == null) return
        binding.textMyDevicesSasPrompt.text = getString(R.string.link_sas_prompt, approval.joinerDeviceName)
        binding.textMyDevicesSasCode.text = getString(R.string.link_sas_code, approval.code)
    }

    private fun renderRecentRequestsLog(
        entries: List<RemoteCommandLogEntry>,
        deviceNames: Map<String, String>,
    ) {
        val container = binding.containerMyDevicesLogRows
        container.removeAllViews()
        if (entries.isEmpty()) {
            container.addView(
                TextView(this).apply {
                    setText(R.string.external_control_t5_empty)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                    setTextColor(
                        MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant),
                    )
                },
            )
            return
        }
        val padV = resources.getDimensionPixelSize(R.dimen.margin_tiny)
        entries.forEach { entry ->
            container.addView(
                TextView(this).apply {
                    text = RemoteCommandLogText.line(this@MyDevicesActivity, entry, deviceNames)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                    setPadding(0, padV, 0, padV)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun openLinkedDeviceFiles(row: LinkedDeviceRowUi) {
        startActivity(
            MainActivity.createOpenLinkedDeviceFilesIntent(
                context = this,
                sourceKey = row.entryIdentity,
                deviceId = row.deviceId,
                deviceName = row.deviceName,
            ),
        )
    }

    private fun openLinkedDeviceControl(row: LinkedDeviceRowUi) {
        startActivity(ExternalControlActivity.intent(this, targetDeviceId = row.deviceId))
    }

    private fun confirmRemoveLinkedDevice(row: LinkedDeviceRowUi) {
        MaterialAlertDialogBuilder(
            this,
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(getString(R.string.my_devices_remove_confirm_title, row.deviceName))
            .setMessage(R.string.my_devices_remove_confirm_body)
            .setPositiveButton(R.string.my_devices_remove) { _, _ ->
                viewModel.removeLinkedDevice(row)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this)
    }

    private fun renderPostSignInBanner(banner: ExchangePostSignInBanner?, cards: List<ExchangeServerCard>) {
        binding.cardExchangeSignInReady.isVisible = banner != null
        if (banner == null) return
        val titleRes = if (banner.registered) {
            R.string.exchange_signin_register_done
        } else {
            R.string.exchange_devices_signin_done
        }
        binding.textExchangeSignInReadyTitle.text = getString(titleRes, banner.endpoint)
        val entry = cards.firstOrNull { it.entry.identity == banner.identity }?.entry
        binding.btnExchangeSignInReadyAction.isVisible = entry != null
        if (entry == null) return
        if (viewModel.connectionString(entry) != null) {
            binding.btnExchangeSignInReadyAction.setText(R.string.exchange_devices_menu_share)
            binding.btnExchangeSignInReadyAction.setOnClickListener { dialogs.showShare(entry) }
        } else {
            binding.btnExchangeSignInReadyAction.setText(R.string.exchange_devices_pairing_issue)
            binding.btnExchangeSignInReadyAction.setOnClickListener {
                dialogs.showDevices(entry)
                viewModel.issuePairingCode(entry)
            }
        }
    }

    private var hasResumedOnce = false

    override fun onResume() {
        super.onResume()
        viewModel.clearPendingJoinNotice()
        if (hasResumedOnce) {
            viewModel.refreshStatuses()
        } else {
            hasResumedOnce = true
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun showMenu(anchor: View, entry: DeviceExchangeAccountEntry) {
        val popup = PopupMenu(this, anchor)
        popup.inflate(R.menu.menu_exchange_server_card)
        popup.menu.findItem(R.id.action_exchange_make_outgoing).isVisible = !entry.outgoing
        popup.menu.findItem(R.id.action_exchange_connect_watch).isVisible = mediaCapabilities.supportsWearCompanion
        popup.menu.findItem(R.id.action_exchange_auto_attach).isChecked = entry.autoAttach
        popup.menu.findItem(R.id.action_exchange_standard_settings).isVisible = entry.offersSettings
        popup.menu.findItem(R.id.action_exchange_sync_notes).apply {
            isVisible = mediaCapabilities.supportsDocuments && entry.mayProduce
            isChecked = entry.syncNotes
        }
        markDeleteAccountDestructive(popup.menu)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_exchange_devices -> dialogs.showDevices(entry)
                R.id.action_exchange_edit_address -> dialogs.showEditAddress(entry)
                R.id.action_exchange_make_outgoing -> viewModel.makeOutgoing(entry)
                R.id.action_exchange_connect_watch -> viewModel.connectWatch(entry)
                R.id.action_exchange_share -> dialogs.showShare(entry)
                R.id.action_exchange_administer -> startActivity(ExchangeServerAdminActivity.createIntent(this, entry))
                R.id.action_exchange_standard_settings -> standardSettingsDialogs.show(entry)
                R.id.action_exchange_auto_attach -> viewModel.setAutoAttach(entry, !entry.autoAttach)
                R.id.action_exchange_sync_notes -> dialogs.toggleSyncNotes(entry)
                R.id.action_exchange_sign_in_again -> dialogs.showSignInAgain(entry)
                R.id.action_exchange_change_password -> accountDialogs.showChangePassword(entry)
                R.id.action_exchange_remove -> dialogs.confirmRemove(entry)
                R.id.action_exchange_delete_account -> accountDialogs.showDeleteAccount(entry)
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        popup.show()
    }

    private fun markDeleteAccountDestructive(menu: Menu) {
        MenuCompat.setGroupDividerEnabled(menu, true)
        val item = menu.findItem(R.id.action_exchange_delete_account)
        val color = MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorError)
        item.title = SpannableString(item.title).apply {
            setSpan(ForegroundColorSpan(color), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    companion object {
        private const val EXTRA_SIGNED_IN_ENDPOINT = "extra_signed_in_endpoint"
        private const val EXTRA_SIGNED_IN_IDENTITY = "extra_signed_in_identity"
        private const val EXTRA_SIGNED_IN_REGISTERED = "extra_signed_in_registered"
        private const val EXTRA_ASK_REMOTE_CONTROL = "extra_ask_remote_control"

        fun start(context: Context) {
            context.startActivity(Intent(context, MyDevicesActivity::class.java))
        }

        fun createPostSignInIntent(
            context: Context,
            endpoint: String,
            identity: String,
            registered: Boolean,
            askRemoteControl: Boolean,
        ): Intent = Intent(context, MyDevicesActivity::class.java).apply {
            putExtra(EXTRA_SIGNED_IN_ENDPOINT, endpoint)
            putExtra(EXTRA_SIGNED_IN_IDENTITY, identity)
            putExtra(EXTRA_SIGNED_IN_REGISTERED, registered)
            putExtra(EXTRA_ASK_REMOTE_CONTROL, askRemoteControl)
        }
    }
}
