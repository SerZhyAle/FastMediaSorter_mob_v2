package com.sza.fastmediasorter.ui.delivery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.domain.delivery.DeliverableInventory
import com.sza.fastmediasorter.domain.delivery.ExtensionItem
import com.sza.fastmediasorter.domain.delivery.ExtensionStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * ViewModel driving the Extensions Manager screen (S0386 Phase 08).
 */
@HiltViewModel
class ExtensionsManagerViewModel @Inject constructor(
    private val inventory: DeliverableInventory
) : ViewModel() {

    // Starts on the fixed rows so the screen never opens empty; provider-known rows join when they answer.
    val extensions: StateFlow<List<ExtensionItem>> = inventory.extensionsFlow()
        .stateIn(viewModelScope, SharingStarted.Eagerly, inventory.getExtensions())

    // The download flow never completes, so a retry tap must replace the previous collector, not add one.
    private val downloadJobs = mutableMapOf<String, Job>()

    fun download(item: ExtensionItem) {
        val previous = downloadJobs[item.id]
        downloadJobs[item.id] = viewModelScope.launch {
            // Joined, so the old collector's cleanup of a mid-download status lands before the new one writes.
            previous?.cancelAndJoin()
            inventory.download(item).collect {
                // Progress is reactively piped via statusFlow of each item
            }
        }
    }

    fun cancelDownload(item: ExtensionItem) {
        val previous = downloadJobs[item.id]
        previous?.cancel()
        // NonCancellable keeps transport abort and join intact so a quick retry never races cleanup.
        downloadJobs[item.id] = viewModelScope.launch {
            withContext(NonCancellable) {
                inventory.cancelDownload(item)
                previous?.join()
            }
        }
    }

    fun uninstall(item: ExtensionItem) {
        viewModelScope.launch {
            inventory.uninstall(item)
        }
    }

    // Bulk download every extension that is not already installed or in flight; each download runs in
    // its own child coroutine so the rows progress concurrently, mirroring per-row download().
    fun installAll() {
        viewModelScope.launch {
            extensions.value.forEach { item ->
                val status = item.statusFlow.first()
                // S1200: a stale row is worth (re)downloading in a bulk install - it is the case where
                // the user has an old copy and asked for everything to be brought up to date.
                if (status is ExtensionStatus.NotInstalled ||
                    status is ExtensionStatus.Failed ||
                    status is ExtensionStatus.UpdateAvailable
                ) {
                    download(item)
                }
            }
        }
    }

    // Bulk uninstall every currently installed extension; sequential since uninstall is cheap and
    // avoids racing the shared capability repository.
    fun uninstallAll() {
        viewModelScope.launch {
            extensions.value.forEach { item ->
                // S1200: a stale payload is still on disk, so "uninstall everything" must free it too.
                val status = item.statusFlow.first()
                if (status is ExtensionStatus.Installed || status is ExtensionStatus.UpdateAvailable) {
                    inventory.uninstall(item)
                }
            }
        }
    }
}
