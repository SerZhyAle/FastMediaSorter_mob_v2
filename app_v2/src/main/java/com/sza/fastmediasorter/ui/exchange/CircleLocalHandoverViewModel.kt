package com.sza.fastmediasorter.ui.exchange

import androidx.lifecycle.ViewModel
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.exchange.CircleLocalHandoverUseCase
import com.sza.fastmediasorter.domain.exchange.CircleLocalSealResult
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverRequest
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Thin ViewModel keeping domain handover dependencies out of [CircleLocalHandoverActivity] (CLAUDE.md Rule 3). */
@HiltViewModel
class CircleLocalHandoverViewModel @Inject constructor(
    private val handoverUseCase: CircleLocalHandoverUseCase,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    suspend fun findInviterEntry(requestedServerScope: String?): DeviceExchangeAccountEntry? =
        withContext(ioDispatcher) { handoverUseCase.findInviterEntry(requestedServerScope) }

    suspend fun sealForCaller(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
        callerAppLabel: String,
    ): CircleLocalSealResult = withContext(ioDispatcher) {
        handoverUseCase.sealForCaller(entry, request, callerAppLabel)
    }
}
