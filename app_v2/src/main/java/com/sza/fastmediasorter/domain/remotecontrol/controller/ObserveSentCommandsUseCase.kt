package com.sza.fastmediasorter.domain.remotecontrol.controller

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import javax.inject.Inject

/** The sent record, oldest first, read from disk when somebody first looks at it. */
class ObserveSentCommandsUseCase @Inject constructor(
    private val sent: RemoteSentCommandRepository,
) {
    operator fun invoke(): Flow<List<RemoteSentCommand>> = flow {
        sent.refresh()
        emitAll(sent.entries)
    }
}
